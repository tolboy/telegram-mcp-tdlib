package dev.telegrammcp.server.auth

import dev.telegrammcp.server.client.DelegatingTelegramClientService
import dev.telegrammcp.server.client.ExpectedAccountCheck
import dev.telegrammcp.server.client.SensitiveChatDiscovery
import dev.telegrammcp.server.client.TelegramAuthGate
import dev.telegrammcp.server.client.MessageSendTracker
import dev.telegrammcp.server.client.TdLibFactoryLifecycle
import dev.telegrammcp.server.client.TdLibClientService
import dev.telegrammcp.server.client.TdLibClientServiceFactory
import dev.telegrammcp.server.client.TextStyleState
import dev.telegrammcp.server.client.TelegramConnectionStates
import dev.telegrammcp.server.config.TdLibProperties
import dev.telegrammcp.server.config.TelegramProperties
import dev.telegrammcp.server.exception.TdLibAuthException
import dev.telegrammcp.server.security.LocalAccessChecks
import dev.telegrammcp.server.service.AccountArtifactOwnership
import dev.telegrammcp.server.service.PlatformPaths
import dev.telegrammcp.server.util.StructuredLogger
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.ratelimiter.RateLimiter
import io.micrometer.core.instrument.MeterRegistry
import it.tdlight.Init
import it.tdlight.Log
import it.tdlight.client.APIToken
import it.tdlight.client.AuthenticationSupplier
import it.tdlight.client.ClientInteraction
import it.tdlight.client.SimpleTelegramClient
import it.tdlight.client.SimpleTelegramClientBuilder
import it.tdlight.client.SimpleTelegramClientFactory
import it.tdlight.client.TDLibSettings
import it.tdlight.client.TelegramError
import it.tdlight.jni.TdApi
import jakarta.annotation.PreDestroy
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Orchestrates the interactive TDLib authentication lifecycle.
 *
 * Responsible for:
 * - Creating / re-creating [SimpleTelegramClient] with runtime credentials.
 * - Registering the resulting [TelegramClientService] bean dynamically.
 * - QR-code auth via [AuthenticationSupplier.qrCode()] (avoids "Phone number must be non-empty" error).
 * - Thread-safe client lifecycle management via [ReentrantLock] + activeBuilds tracking.
 *
 * If a persisted TDLib session already exists in `TDLIB_DATA_DIR`, TDLib itself will
 * transition straight to `AuthorizationStateReady` — no phone/code/QR prompt needed.
 */
@Service
class TelegramAuthOrchestrator(
    private val props: TdLibProperties,
    private val authStateHolder: TelegramAuthStateHolder,
    private val runtimeCredentials: RuntimeCredentialsHolder,
    private val rateLimiter: RateLimiter,
    private val circuitBreaker: CircuitBreaker,
    private val meterRegistry: MeterRegistry,
    private val delegatingClient: DelegatingTelegramClientService,
    private val platformPaths: PlatformPaths,
    private val buildProperties: org.springframework.boot.info.BuildProperties? = null,
    private val authWizard: AuthWizardProperties = AuthWizardProperties(),
    private val telegramProperties: TelegramProperties = TelegramProperties(),
    private val changeJournal: dev.telegrammcp.server.service.ChangeJournal? = null,
    /** Shared with the configured accounts, so the hot-swapped service gets the same breaker health. */
    private val clientServices: TdLibClientServiceFactory =
        TdLibClientServiceFactory(TelegramConnectionStates(), meterRegistry),
    private val artifactOwnership: AccountArtifactOwnership = AccountArtifactOwnership(platformPaths),
) {

    companion object {
        /**
         * Bounded wait for Telegram `LogOut` + `AuthorizationStateClosed` before
         * closing the factory and reporting an unconfirmed logout. Kept below
         * typical 10s HTTP client timeouts so callers receive a clear result.
         */
        internal val DEFAULT_LOGOUT_TIMEOUT: Duration = Duration.ofSeconds(7)
    }

    /** Outcome of a [logout] call, carrying the auth state snapshot for that call. */
    sealed class LogoutOutcome {
        abstract val state: AuthState

        /**
         * TDLib completed logout (`TdApi.LogOut` returned `TdApi.Ok` and TDLib emitted
         * `AuthorizationStateClosed`). Note that TDLib does not expose a stronger remote
         * acknowledgement signal via `TdApi`; callers revoking access can still verify
         * active sessions in Telegram > Settings > Devices.
         */
        data class Completed(override val state: AuthState.LoggedOut) : LogoutOutcome()

        /** No authenticated session existed; any local client or in-progress login was cancelled. */
        data class CancelledLocally(override val state: AuthState.Idle) : LogoutOutcome()

        /** Logout did not finish cleanly (error, timeout, or interrupted wait); live Telegram access stopped, but the remote session may still be active. */
        data class Failed(override val state: AuthState.LogoutFailed) : LogoutOutcome()
    }

    private sealed class LogoutSignal {
        data object Completed : LogoutSignal()
        data class Failed(val reason: String) : LogoutSignal()
    }

    private class PendingLogout(
        val clientGeneration: Int,
        val logoutGeneration: Int,
        val client: SimpleTelegramClient,
        val factory: SimpleTelegramClientFactory?,
    ) {
        private val stateLock = Any()
        private var logOutAccepted = false
        private var clientClosed = false
        private val completionSignal = CompletableFuture<LogoutSignal>()
        val resultFuture = CompletableFuture<LogoutOutcome>()

        fun isLogOutAccepted(): Boolean = synchronized(stateLock) { logOutAccepted }

        fun isSignalDone(): Boolean = completionSignal.isDone

        fun onLogOutAccepted() {
            synchronized(stateLock) {
                logOutAccepted = true
                if (clientClosed) {
                    completionSignal.complete(LogoutSignal.Completed)
                }
            }
        }

        fun onClientClosed() {
            synchronized(stateLock) {
                clientClosed = true
                if (logOutAccepted) {
                    completionSignal.complete(LogoutSignal.Completed)
                }
            }
        }

        fun onLogOutFailed(reason: String) {
            synchronized(stateLock) {
                completionSignal.complete(LogoutSignal.Failed(reason))
            }
        }

        fun abortForShutdown() {
            onLogOutFailed("server shutting down before TDLib finished logout")
        }

        fun awaitSignal(timeout: Duration): LogoutSignal? =
            try {
                completionSignal.get(timeout.toNanos(), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                null
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                LogoutSignal.Failed("logout wait interrupted")
            } catch (e: ExecutionException) {
                LogoutSignal.Failed(e.cause?.message ?: e.message ?: "unexpected logout error")
            }
    }

    private val log = StructuredLogger.forClass<TelegramAuthOrchestrator>()

    /** The account this wizard signs in (its TDLib database and breaker health are keyed by it). */
    private val accountLabel: String get() = if (authWizard.enabled) authWizard.accountLabel else "default"
    private val lock = ReentrantLock()

    /** How long an auth-phase request may take before we stop waiting on it. */
    private val AUTH_REQUEST_TIMEOUT_SECONDS = 10L

    /** Configurable in unit tests so timeout tests stay fast and deterministic. */
    @Volatile
    internal var logoutTimeout: Duration = DEFAULT_LOGOUT_TIMEOUT

    /** Overridable in unit tests so lifecycle serialization tests never touch native TDLib. */
    @Volatile
    internal var clientBuilder: (Int, String, String, Int) -> BuiltClient = ::buildTdlibClient

    /**
     * Every factory creation and teardown runs here, one at a time.
     *
     * TDLib permits a single receive loop per process. Build a new factory
     * while the previous one is still closing and TDLib aborts with "Receive
     * must not be called simultaneously from two different threads"; tdlight
     * then loses the client id ("Unknown client id N! events have been
     * dropped") and the JVM dies with SIGSEGV. A shared pool cannot prevent
     * that — mutual exclusion is not enough, the close must also *precede* the
     * next build — so lifecycle work gets its own single thread. It is still
     * off the HTTP threads, which is why this work was made asynchronous in
     * the first place: factory.close() can block for seconds while a caller's
     * HTTP timeout runs down.
     */
    private val clientLifecycleExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "tdlib-client-lifecycle").apply { isDaemon = true }
        }

    /** Incremented on every initAuth call; lets the background thread detect if it was superseded. */
    private val generation = AtomicInteger(0)
    @Volatile
    private var accountVerificationGate: TelegramAuthGate? = null

    /**
     * Number of buildTdlibClient() tasks currently in flight. Used together
     * with [currentClient] to make [initAuth] idempotent even during the
     * window where the background thread hasn't yet returned a usable client
     * (TDLib cold-start can be 5–15s). Without this, a user clicking
     * "Start authentication" twice tears down the in-progress client and blocks
     * the HTTP thread on factory.close() long enough to trip reqwest's 10s
     * timeout → "telegram-mcp unreachable".
     */
    private val activeBuilds = AtomicInteger(0)

    @Volatile
    private var currentClient: SimpleTelegramClient? = null

    @Volatile
    private var clientFactory: SimpleTelegramClientFactory? = null

    /** Generation of [currentClient] (guarded by [lock]). */
    private var currentClientGeneration: Int? = null

    /**
     * True once TDLib has delivered `AuthorizationStateReady` for the active generation
     * (including while expected-account verification is still running or after a mismatch).
     * Guarded by [lock].
     */
    private var tdlibAuthenticated: Boolean = false

    /**
     * Active remote logout awaiting confirmation on [clientLifecycleExecutor].
     * Guarded by [lock]. At most one exists at a time because subsequent builds
     * are queued behind it on the same single-thread executor.
     */
    private var pendingLogout: PendingLogout? = null

    @Volatile
    private var shuttingDown: Boolean = false

    @Volatile
    private var messageSendTracker: MessageSendTracker? = null
    private var textStyles = TextStyleState()

    /** Lazy thread-safe native TDLib init — safe to call from any thread. */
    private val nativeInitOnce: Unit by lazy {
        Init.init()
        @Suppress("DEPRECATION")
        Log.setVerbosityLevel(props.logVerbosityLevel)
    }

    /**
     * Initiates authentication with the given credentials.
     *
     * If the client is already in READY state, this is a no-op.
     * If a previous attempt failed or is idle, a new client is created.
     */
    fun initAuth(apiId: Int, apiHash: String, phoneNumber: String?) {
        lock.withLock {
            if (shuttingDown) {
                log.info("initAuth called while server is shutting down — ignoring")
                return
            }
            val currentState = authStateHolder.getState()
            val normalizedPhoneNumber = phoneNumber.orEmpty()

            // Already authenticated — nothing to do
            if (currentState is AuthState.Ready && currentClient != null) {
                log.info("initAuth called but client is already READY — ignoring")
                return
            }

            // A live client with matching credentials already exists. This
            // typically means the wizard re-fired submitCredentials (e.g. a
            // retry after a spurious error banner). Tearing down the
            // in-progress TDLib client here would kill a valid auth flow
            // AND block the HTTP thread on factory.close() long enough to
            // trip a host application's 10s timeout → "telegram-mcp unreachable".
            val prev = runtimeCredentials.get()
            val matchesPrev = prev != null &&
                prev.apiId == apiId &&
                prev.apiHash == apiHash &&
                prev.phoneNumber == phoneNumber
            // Idempotent when (a) a live client already exists, or (b) a build
            // is still running. Case (b) is critical — without it, a second
            // click during TDLib cold-start (5–15s) supersedes the first build
            // and synchronously closes its factory, blocking this HTTP thread
            // past reqwest's 10s timeout → "telegram-mcp unreachable".
            if (matchesPrev && (currentClient != null || activeBuilds.get() > 0)) {
                log.info(
                    "initAuth: ignoring duplicate call ({}; state={})",
                    if (currentClient != null) "client already live" else "build in progress",
                    currentState.name,
                )
                return
            }

            // Store runtime credentials
            runtimeCredentials.set(
                RuntimeCredentialsHolder.Credentials(
                    apiId = apiId,
                    apiHash = apiHash,
                    phoneNumber = phoneNumber,
                ),
            )

            // Clean up previous client if any
            destroyCurrentClient()
            authStateHolder.reset()
            // Capture generation before releasing the lock so the background thread
            // can detect if it has been superseded by a subsequent initAuth call.
            val myGeneration = generation.get()
            activeBuilds.incrementAndGet()

            // Queued behind any teardown enqueued above, so the previous
            // factory is fully closed before this one is built.
            clientLifecycleExecutor.execute {
                try {
                    if (generation.get() != myGeneration) {
                        log.info("Skipping superseded TDLib client build for generation {}", myGeneration)
                        return@execute
                    }
                    val built = clientBuilder(apiId, apiHash, normalizedPhoneNumber, myGeneration)
                    if (!acceptBuiltClient(myGeneration, built)) {
                        // Already on the lifecycle thread: close before the next queued build.
                        built.sendTracker.close()
                        closeFactory(built.factory, "superseded generation $myGeneration")
                    }
                } catch (e: Exception) {
                    log.error("Failed to initialize TDLib client: {}", e.message, e)
                    lock.withLock {
                        if (generation.get() == myGeneration) {
                            authStateHolder.setState(AuthState.Error(errorMessage = e.message ?: "Unknown error"))
                        }
                    }
                } finally {
                    activeBuilds.decrementAndGet()
                }
            }
        }
    }

    /**
     * Initiates QR-code authentication on the already-created client.
     *
     * Tolerant of in-progress builds (cold-start window of 5–15s). If no client yet
     * but activeBuilds > 0, logs and returns early. The post-build remediation +
     * update handlers will drive the state to WaitingQr automatically. Prevents
     * spurious "client not initialized" errors / 409 conflicts when the wizard
     * calls /auth/request-qr immediately after /auth/credentials (empty phone).
     */
    fun requestQr() {
        val client = lock.withLock {
            val c = currentClient
            if (c == null) {
                val builds = activeBuilds.get()
                if (builds > 0) {
                    log.info(
                        "requestQr: build still in progress (activeBuilds={}, gen={}); " +
                            "QR will be auto-triggered by remediation handler — skipping",
                        builds, generation.get()
                    )
                    return@withLock null
                }
                throw IllegalStateException("TDLib client is not initialized. Call /auth/credentials first.")
            }
            c
        } ?: return

        // Read currentClient under the lock to prevent a TOCTOU race with initAuth/logout.
        // The send() call itself is intentionally outside the lock to avoid holding it
        // during async I/O; the local `client` reference remains valid regardless.
        // sendUnsafe for the same reason as in resendCode: the authorization
        // gate in `send` would hold an authorization request forever.
        client.sendUnsafe(TdApi.RequestQrCodeAuthentication(), { result ->
            if (result.isError) {
                // Don't overwrite the real auth state (WaitingCode / WaitingPassword /
                // Ready) with an Error — an out-of-phase QR request is often spurious
                // (UI race) and the underlying flow is still progressing. The controller
                // already guards the happy path; log here and let polling show truth.
                log.warn("RequestQrCodeAuthentication rejected by TDLib: {}", result.error)
            } else {
                log.info("QR code authentication requested — waiting for TDLib state update")
            }
        }, { error -> log.warn("RequestQrCodeAuthentication failed to dispatch: {}", error.message) })
    }

    /**
     * Asks Telegram to send the login code again.
     *
     * This is the supported way out of the commonest dead end in interactive
     * login: Telegram delivered the code to a channel the user cannot reach —
     * an app they are not signed into, or an SMS lost to roaming — and
     * re-submitting the phone number only ever gets the same suppressed code
     * back. Telegram picks the next channel itself; `nextCodeChannel` in the
     * published state says which one it will be.
     */
    fun resendCode(): String? {
        val client = lock.withLock { currentClient }
            ?: throw IllegalStateException("TDLib client is not initialized. Call /auth/credentials first.")

        // `send` holds a request back until the client is authorized, which for
        // a request that is itself part of authorization means forever: the
        // call returns, nothing is dispatched, and the handler never fires.
        // Auth-phase requests have to go out through sendUnsafe.
        return try {
            client.sendUnsafe(TdApi.ResendAuthenticationCode()).get(AUTH_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            log.info("Login code resend accepted by Telegram")
            null
        } catch (e: java.util.concurrent.ExecutionException) {
            // Telegram refuses a resend that comes too early, and says how long
            // to wait. Returning it beats a 200 that quietly did nothing.
            val reason = e.cause?.message ?: e.message ?: "resend rejected"
            log.warn("ResendAuthenticationCode rejected by TDLib: {}", reason)
            reason
        } catch (e: java.util.concurrent.TimeoutException) {
            log.warn("ResendAuthenticationCode timed out after {}s", AUTH_REQUEST_TIMEOUT_SECONDS)
            "Telegram did not answer the resend request in time"
        }
    }

    /**
     * Logs out from the current interactive TDLib session.
     *
     * For an authenticated client:
     * 1. Stops live Telegram access immediately (delegate reset, verification gate failed,
     *    credentials cleared, generation incremented) before any network wait.
     * 2. Sends `TdApi.LogOut()` outside [lock] on [clientLifecycleExecutor] and waits
     *    up to [logoutTimeout] for both `TdApi.LogOut` returning `TdApi.Ok` and TDLib's
     *    `AuthorizationStateClosed`.
     * 3. Runs factory teardown asynchronously on [clientLifecycleExecutor] strictly after
     *    the logout outcome (and serialized before any subsequent [initAuth] build) so
     *    `factory.close()`'s emergency `TdApi.Close()` does not abort an in-flight logout.
     * 4. Reports [AuthState.LoggedOut] only when TDLib completes logout (`Ok` + `Closed`);
     *    errors, timeouts, or interrupted waits report [AuthState.LogoutFailed] warning
     *    that the Telegram session may still be active and instructing revocation in
     *    Telegram > Settings > Devices. Note that TDLib itself does not expose a stronger
     *    remote acknowledgement signal through `TdApi`, and TDLib wipes its own local
     *    session databases as part of a completed `TdApi.LogOut` (this server does not
     *    directly delete files on disk).
     *
     * With no authenticated session (no client, in-flight build before READY, or login
     * still in progress), cancels locally and promptly into [AuthState.Idle] without
     * sending `TdApi.LogOut` or claiming logout completed.
     */
    fun logout(): LogoutOutcome {
        val (pendingToAwait, immediateOutcome) = lock.withLock {
            val currentState = authStateHolder.getState()
            val existingPending = pendingLogout

            // Concurrent logout for the same logout generation: join the in-flight logout
            // instead of issuing a second LogOut or closing the factory prematurely.
            if (existingPending != null && generation.get() == existingPending.logoutGeneration) {
                return@withLock existingPending to null
            }

            val isAuthenticated = tdlibAuthenticated ||
                currentState is AuthState.Ready ||
                currentState is AuthState.VerifyingAccount

            // Sequential repeated logout with no active client: preserve the terminal
            // logout outcome (LoggedOut or LogoutFailed) even if an obsolete build from
            // an earlier generation is still draining, until a new initAuth() resets state.
            if (currentClient == null && !isAuthenticated) {
                if (currentState is AuthState.LoggedOut) {
                    return@withLock null to LogoutOutcome.Completed(currentState)
                }
                if (currentState is AuthState.LogoutFailed) {
                    return@withLock null to LogoutOutcome.Failed(currentState)
                }
            }

            // Stop live Telegram access and invalidate the current generation immediately,
            // before waiting on TDLib or closing any factory.
            val detached = detachCurrentClient("TDLib session for account '$accountLabel' is logging out")
            runtimeCredentials.clear()

            // No authenticated session: cancel locally and promptly without claiming logout completed.
            if (!isAuthenticated) {
                authStateHolder.cancel()
                val idleState = authStateHolder.getState() as? AuthState.Idle ?: AuthState.Idle()
                detached.factory?.let { closeFactoryAsync(it, "local auth cancellation") }
                return@withLock null to LogoutOutcome.CancelledLocally(idleState)
            }

            // TDLib reported AuthorizationStateReady, so a Telegram session exists,
            // but we cannot dispatch LogOut (build did not publish client yet or server is shutting down).
            val client = detached.client
            if (client == null || shuttingDown) {
                val reason = if (shuttingDown) {
                    "server is shutting down"
                } else {
                    "client build had not finished when logout was requested"
                }
                val failed = AuthState.LogoutFailed(
                    errorMessage = logoutFailureMessage(reason),
                    timedOut = false,
                )
                authStateHolder.setState(failed)
                detached.factory?.let { closeFactoryAsync(it, "unconfirmed logout cleanup") }
                return@withLock null to LogoutOutcome.Failed(failed)
            }

            val clientGen = detached.clientGeneration ?: (detached.newGeneration - 1)
            val pending = PendingLogout(
                clientGeneration = clientGen,
                logoutGeneration = detached.newGeneration,
                client = client,
                factory = detached.factory,
            )
            pendingLogout = pending
            authStateHolder.setState(AuthState.LoggingOut())

            try {
                clientLifecycleExecutor.execute { awaitAndFinalizeLogout(pending) }
                pending to null
            } catch (_: RejectedExecutionException) {
                pendingLogout = null
                val failed = AuthState.LogoutFailed(
                    errorMessage = logoutFailureMessage("server is shutting down"),
                    timedOut = false,
                )
                authStateHolder.setState(failed)
                null to LogoutOutcome.Failed(failed)
            }
        }

        if (immediateOutcome != null) return immediateOutcome

        val pending = pendingToAwait!!
        val waitBudget = logoutTimeout.plusSeconds(1)
        return try {
            pending.resultFuture.get(waitBudget.toNanos(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            LogoutOutcome.Failed(
                AuthState.LogoutFailed(
                    errorMessage = logoutTimeoutMessage(pending.isLogOutAccepted(), waitBudget),
                    timedOut = true,
                ),
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            LogoutOutcome.Failed(
                AuthState.LogoutFailed(
                    errorMessage = logoutFailureMessage("logout request wait was interrupted"),
                    timedOut = false,
                ),
            )
        } catch (e: ExecutionException) {
            val failed = AuthState.LogoutFailed(
                errorMessage = logoutFailureMessage(describeTdError(e.cause ?: e)),
                timedOut = false,
            )
            LogoutOutcome.Failed(failed)
        }
    }

    /** Returns the currently active client (if any). Used by tools via dynamic bean lookup. */
    fun getClient(): SimpleTelegramClient? = currentClient

    /**
     * Unblocks any in-flight HTTP logout as soon as Spring starts closing the
     * context — before `WebServerGracefulShutdownLifecycle` blocks draining active
     * HTTP requests and before `@PreDestroy` runs — so shutdown completes well
     * inside `ServerShutdown`'s grace window.
     */
    @EventListener
    fun onContextClosed(@Suppress("UNUSED_PARAMETER") event: ContextClosedEvent) {
        val activeLogout = lock.withLock {
            shuttingDown = true
            pendingLogout
        }
        activeLogout?.abortForShutdown()
    }

    /**
     * Let a queued teardown finish on shutdown: killing the thread mid-close
     * leaves TDLib's native state half-torn-down, which the next process start
     * inherits as a corrupt session. Any in-flight logout wait is aborted
     * immediately so factory teardown stays within the bounded shutdown budget.
     */
    @PreDestroy
    fun shutdownLifecycleExecutor() {
        val activeLogout = lock.withLock {
            shuttingDown = true
            val pending = pendingLogout
            // When no newer login superseded the pending logout, keep its generation
            // intact so awaitAndFinalizeLogout publishes the terminal LoggedOut or
            // LogoutFailed state to authStateHolder instead of leaving loggingOut stuck.
            val ownsGeneration = pending != null && generation.get() == pending.logoutGeneration
            if (!ownsGeneration) {
                destroyCurrentClient()
            }
            pending
        }
        activeLogout?.abortForShutdown()
        clientLifecycleExecutor.shutdown()
        if (!clientLifecycleExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
            log.warn("TDLib lifecycle executor did not drain in 10s — forcing shutdown")
            clientLifecycleExecutor.shutdownNow()
        }
    }

    // ── Private ─────────────────────────────────────────────────────────────

    /**
     * Builds a TDLib factory + client without touching shared state.
     * Uses [AuthenticationSupplier.qrCode()] when no phone is provided to properly
     * initialize the QR flow and avoid the "Phone number must be non-empty" error
     * that occurred with user("").
     * Shared-state assignment is done by caller under lock.
     */
    private fun buildTdlibClient(
        apiId: Int,
        apiHash: String,
        phoneNumber: String,
        myGeneration: Int,
    ): BuiltClient {
        ensureNativeInit()

        val settings = buildSettings(apiId, apiHash)
        val factory = TdLibFactoryLifecycle.create()
        val sendTracker = MessageSendTracker()
        try {
            val builder: SimpleTelegramClientBuilder = factory.builder(settings)

            val styles = configureBuilder(builder, sendTracker, phoneNumber, myGeneration)

            val authSupplier = if (phoneNumber.isNotBlank()) {
                log.info("Starting user-account auth with phone number")
                AuthenticationSupplier.user(phoneNumber)
            } else {
                log.info("Starting QR-code auth (no phone provided) — using AuthenticationSupplier.qrCode()")
                AuthenticationSupplier.qrCode()
            }

            return BuiltClient(factory, builder.build(authSupplier), sendTracker, styles)
        } catch (error: Exception) {
            sendTracker.close()
            closeFactory(factory, "failed client build")
            throw error
        }
    }

    internal data class BuiltClient(
        val factory: SimpleTelegramClientFactory,
        val client: SimpleTelegramClient,
        val sendTracker: MessageSendTracker,
        val styles: TextStyleState = TextStyleState(),
    )

    /** Publishes a build atomically; READY may arrive before builder.build returns. */
    internal fun acceptBuiltClient(myGeneration: Int, built: BuiltClient): Boolean = lock.withLock {
        if (generation.get() != myGeneration) {
            built.sendTracker.close()
            return@withLock false
        }
        clientFactory = built.factory
        currentClient = built.client
        currentClientGeneration = myGeneration
        messageSendTracker = built.sendTracker
        textStyles = built.styles
        if (authStateHolder.getState() is AuthState.VerifyingAccount) registerClientServiceBean()
        log.info("TDLib interactive client created — waiting for auth state updates")
        true
    }

    /** Registers the update handlers of the wizard's client on [builder]. */
    internal fun configureBuilder(
        builder: SimpleTelegramClientBuilder,
        sendTracker: MessageSendTracker,
        phoneNumber: String,
        myGeneration: Int = generation.get(),
    ): TextStyleState {
        // With an expected account, hotSwap activates this only after the check accepts the session.
        val expected = accountAuth().expectedAccount()
        if (!expected.configured) artifactOwnership.requireUnbound(accountLabel)
        journalAttachment = changeJournal?.attach(builder, accountLabel, recording = !expected.configured)
        // The circuit breaker of the hot-swapped service reads this state.
        val styles = clientServices.attach(builder, accountLabel)
        builder.addUpdateHandler(TdApi.UpdateAuthorizationState::class.java) { update ->
            // Each builder owns its tracker, even after a newer generation
            // replaced the shared auth state. Never close the new tracker here.
            if (update.authorizationState is TdApi.AuthorizationStateClosed) sendTracker.close()
            var closedLogout: PendingLogout? = null
            lock.withLock {
                if (generation.get() == myGeneration) {
                    handleAuthState(update, phoneNumber)
                } else {
                    val activeLogout = pendingLogout?.takeIf { it.clientGeneration == myGeneration }
                    if (activeLogout != null) {
                        when (update.authorizationState) {
                            is TdApi.AuthorizationStateLoggingOut ->
                                log.info("TDLib auth: LOGGING_OUT (logout in progress)")
                            is TdApi.AuthorizationStateClosing ->
                                log.info("TDLib auth: CLOSING (during logout)")
                            is TdApi.AuthorizationStateClosed -> {
                                log.info("TDLib auth: CLOSED (during logout)")
                                closedLogout = activeLogout
                            }
                            else ->
                                log.debug(
                                    "Ignoring late auth update {} for logging-out generation {}",
                                    update.authorizationState.javaClass.simpleName,
                                    myGeneration,
                                )
                        }
                    }
                }
            }
            closedLogout?.onClientClosed()
        }
        builder.addUpdateHandler(TdApi.UpdateMessageSendSucceeded::class.java, sendTracker::onSucceeded)
        builder.addUpdateHandler(TdApi.UpdateMessageSendFailed::class.java, sendTracker::onFailed)
        val interaction = InteractiveClientInteraction(authStateHolder, phoneNumber)
        builder.setClientInteraction(ClientInteraction { parameter, info ->
            lock.withLock {
                if (generation.get() == myGeneration) interaction.onParameterRequest(parameter, info)
                else CompletableFuture.failedFuture(CancellationException("Authentication attempt superseded"))
            }
        })
        return styles
    }

    private fun handleAuthState(
        update: TdApi.UpdateAuthorizationState,
        phoneNumber: String,
    ) {
        when (val state = update.authorizationState) {
            is TdApi.AuthorizationStateReady -> {
                tdlibAuthenticated = true
                val current = authStateHolder.getState()
                if (current is AuthState.VerifyingAccount || current is AuthState.Ready) return
                log.info("TDLib auth: READY (interactive)")
                authStateHolder.setState(AuthState.VerifyingAccount())
                registerClientServiceBean()
            }

            is TdApi.AuthorizationStateLoggingOut -> {
                log.info("TDLib auth: LOGGING_OUT")
            }

            is TdApi.AuthorizationStateClosed -> {
                log.warn("TDLib auth: CLOSED (unexpected)")
                destroyCurrentClient()
                authStateHolder.setState(AuthState.Error(errorMessage = "TDLib session closed"))
            }

            is TdApi.AuthorizationStateClosing -> {
                log.info("TDLib auth: CLOSING")
            }

            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                log.info(
                    "TDLib auth: WAIT_PHONE_NUMBER (phoneBlank={}) — wizard should call /auth/request-qr for QR flow",
                    phoneNumber.isBlank(),
                )
                authStateHolder.setState(AuthState.WaitingPhoneNumber())
            }

            is TdApi.AuthorizationStateWaitCode -> {
                val info = state.codeInfo
                log.info("TDLib auth: WAIT_CODE (channel={})", AuthCodeChannel.of(info?.type) ?: "unknown")
                // InteractiveClientInteraction publishes this state too, but it
                // is not called again after a resend — TDLib only updates
                // codeInfo here. Republishing keeps the channel honest, and
                // setState leaves the pending code future untouched.
                authStateHolder.setState(
                    AuthState.WaitingCode(
                        phoneNumber = info?.phoneNumber?.takeIf { it.isNotBlank() } ?: phoneNumber,
                        codeChannel = AuthCodeChannel.of(info?.type),
                        nextCodeChannel = AuthCodeChannel.of(info?.nextType),
                        resendTimeoutSeconds = info?.timeout?.takeIf { it > 0 },
                    ),
                )
            }

            is TdApi.AuthorizationStateWaitPassword -> {
                log.info("TDLib auth: WAIT_PASSWORD (2FA)")
                // State is set by InteractiveClientInteraction.onParameterRequest
            }

            is TdApi.AuthorizationStateWaitOtherDeviceConfirmation -> {
                log.info("TDLib auth: WAIT_OTHER_DEVICE_CONFIRMATION (QR link received)")
                authStateHolder.setState(AuthState.WaitingQr(qrLink = state.link))
            }

            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                log.debug("TDLib auth: WAIT_PARAMETERS")
            }

            else -> log.debug("TDLib auth: {}", state.javaClass.simpleName)
        }
    }

    /**
     * Hot-swaps the [DelegatingTelegramClientService] delegate to a real
     * [TdLibClientService] backed by the newly authenticated client.
     *
     * All tools that hold a reference to the proxy will immediately start
     * using the live TDLib client on their next call.
     */
    private fun registerClientServiceBean() {
        hotSwap(currentClient ?: return)
    }

    /**
     * Swaps the proxy's delegate to a live service on [client], built by the shared factory.
     *
     * With an expected account configured, the delegate is gated until the
     * check accepts the session; a different account leaves every tool call
     * failing with the check's message and the wizard in its error state.
     */
    internal fun hotSwap(client: SimpleTelegramClient): TdLibClientService {
        val service = clientServices.create(
            account = accountLabel,
            client = client,
            rateLimiter = rateLimiter,
            circuitBreaker = circuitBreaker,
            requests = props.requests,
            bulkheadName = "telegram",
            messageSendTracker = messageSendTracker,
            textStyles = textStyles,
        )
        val account = accountAuth()
        val expected = account.expectedAccount()
        if (!expected.configured) {
            delegatingClient.swap(service)
            authStateHolder.setState(AuthState.Ready())
            log.info("Hot-swapped TelegramClientService delegate to live TDLib client")
            SensitiveChatDiscovery.discover(accountLabel) { username -> client.send(TdApi.SearchPublicChat(username)) }
            return service
        }
        val gate = TelegramAuthGate(accountLabel, account.readyTimeout)
        val myGeneration = generation.get()
        val journal = journalAttachment
        accountVerificationGate = gate
        delegatingClient.swap(gate.gate(service))
        val accountCheck = ExpectedAccountCheck(
            accountLabel, expected, databaseDirectory(),
            budget = ExpectedAccountCheck.budgetFor(account.readyTimeout),
        )
        accountCheck.run(
            getMe = { client.send(TdApi.GetMe()) },
            onAccepted = { record ->
                lock.withLock {
                    if (generation.get() == myGeneration) {
                        try {
                            val useTestDc = (namedAccount()?.session ?: props.session).useTestDc
                            artifactOwnership.bind(accountLabel, requireNotNull(record.actualUserId), useTestDc, account.legacyArtifactOwnerUserId)
                        } catch (failure: TdLibAuthException) {
                            gate.markFailed(failure.message)
                            accountCheck.recordArtifactRefusal(record, failure.message)
                            authStateHolder.setState(AuthState.Error(errorMessage = failure.message))
                            return@withLock
                        }
                        journal?.activate()
                        gate.markReady()
                        authStateHolder.setState(AuthState.Ready())
                        SensitiveChatDiscovery.discover(accountLabel) { username -> client.send(TdApi.SearchPublicChat(username)) }
                    }
                }
            },
            onDeadline = gate::markVerifying,
            onRefused = { record ->
                gate.markFailed(record.message)
                lock.withLock {
                    if (generation.get() == myGeneration) {
                        authStateHolder.setState(AuthState.Error(errorMessage = record.message))
                    }
                }
            },
        )
        log.info("Hot-swapped TelegramClientService delegate to live TDLib client")
        return service
    }

    /** Journal hook of the newest wizard client; recording waits for the expected-account check. */
    @Volatile internal var journalAttachment: dev.telegrammcp.server.service.ChangeJournal.Attachment? = null

    /** The wizard account's auth settings: its `telegram.accounts` entry, else `tdlib.auth`. */
    private fun accountAuth(): TdLibProperties.Auth = namedAccount()?.auth ?: props.auth

    /** Resolve a fresh wizard gate on each call, including after logout or a replacement login. */
    internal fun expectedAccountGateProvider(): (() -> TelegramAuthGate)? {
        if (!accountAuth().expectedAccount().configured) return null
        return {
            accountVerificationGate ?: throw TdLibAuthException(
                "Telegram account '$accountLabel' must complete login and expected-account verification",
            )
        }
    }

    private fun namedAccount(): TelegramProperties.AccountProperties? = telegramProperties.accounts.entries
        .firstOrNull { (candidate, _) ->
            dev.telegrammcp.server.client.TelegramAccountRegistry.normalizeLabel(candidate) == accountLabel
        }
        ?.value

    private fun databaseDirectory(): java.nio.file.Path {
        val database = namedAccount()?.database ?: props.database
        return database.directory.takeIf { it.isNotBlank() }
            ?.let { platformPaths.resolveApplicationPath(it, "Telegram account '$accountLabel' database directory") }
            ?: platformPaths.tdLibDatabaseDirectory(accountLabel)
    }

    private data class DetachedClient(
        val client: SimpleTelegramClient?,
        val factory: SimpleTelegramClientFactory?,
        val clientGeneration: Int?,
        val newGeneration: Int,
    )

    /**
     * Must be called while holding [lock]. Stops local tool access and detaches
     * shared client references without closing the factory.
     */
    private fun detachCurrentClient(gateFailureMessage: String): DetachedClient {
        val newGeneration = generation.incrementAndGet()
        val oldClient = currentClient
        val oldFactory = clientFactory
        val oldClientGen = currentClientGeneration
        val oldTracker = messageSendTracker
        clientFactory = null
        currentClient = null
        currentClientGeneration = null
        tdlibAuthenticated = false
        messageSendTracker = null
        textStyles = TextStyleState()
        journalAttachment = null
        accountVerificationGate?.markFailed(gateFailureMessage)
        accountVerificationGate = null
        oldTracker?.close()
        delegatingClient.reset()
        // The next client starts with no connection state, not the old client's last Ready.
        clientServices.release(accountLabel)
        return DetachedClient(oldClient, oldFactory, oldClientGen, newGeneration)
    }

    /** Must be called while holding [lock]. Detaches shared references before closing. */
    internal fun destroyCurrentClient() {
        val detached = detachCurrentClient("TDLib session for account '$accountLabel' closed")

        if (detached.factory != null) {
            // Close asynchronously: factory.close() can block seconds, and we're
            // called inside lock.withLock {} on the HTTP thread — holding the lock
            // that long trips a host application's 10s HTTP timeout.
            closeFactoryAsync(detached.factory, "current client cleanup")
        }
    }

    /**
     * Runs on [clientLifecycleExecutor] (never holding [lock]): dispatches `TdApi.LogOut`,
     * awaits both `LogOut` returning `Ok` and `AuthorizationStateClosed` within [logoutTimeout],
     * publishes the outcome, wakes callers, and then closes the factory asynchronously on the
     * same single-threaded executor (strictly after the outcome and before any queued next build).
     */
    private fun awaitAndFinalizeLogout(pending: PendingLogout) {
        val timeout = logoutTimeout
        val outcome: LogoutOutcome = try {
            dispatchLogOut(pending)
            when (val signal = pending.awaitSignal(timeout)) {
                is LogoutSignal.Completed -> {
                    log.info("TDLib logout completed (LogOut Ok + AuthorizationStateClosed)")
                    LogoutOutcome.Completed(AuthState.LoggedOut())
                }
                is LogoutSignal.Failed -> {
                    val message = logoutFailureMessage(signal.reason)
                    log.warn("TDLib logout failed: {}", message)
                    LogoutOutcome.Failed(AuthState.LogoutFailed(errorMessage = message, timedOut = false))
                }
                null -> {
                    val message = logoutTimeoutMessage(pending.isLogOutAccepted(), timeout)
                    log.warn("TDLib logout timed out: {}", message)
                    LogoutOutcome.Failed(AuthState.LogoutFailed(errorMessage = message, timedOut = true))
                }
            }
        } catch (e: Throwable) {
            val message = logoutFailureMessage(describeTdError(e))
            log.error("Unexpected error while awaiting TDLib logout: {}", e.message, e)
            LogoutOutcome.Failed(AuthState.LogoutFailed(errorMessage = message, timedOut = false))
        }

        lock.withLock {
            if (pendingLogout === pending) {
                pendingLogout = null
            }
            if (generation.get() == pending.logoutGeneration) {
                authStateHolder.setState(outcome.state)
            } else {
                log.info(
                    "Skipping auth state update for completed logout generation {} (superseded by generation {})",
                    pending.logoutGeneration,
                    generation.get(),
                )
            }
        }

        // Complete caller futures before native factory.close(), while keeping
        // closeFactory() strictly after the logout outcome and serialized before any next build.
        pending.resultFuture.complete(outcome)

        pending.factory?.let { factory ->
            val context = when (outcome) {
                is LogoutOutcome.Completed -> "completed logout"
                is LogoutOutcome.Failed -> if (outcome.state.timedOut) "logout timed out" else "logout failed"
                else -> "logout cleanup"
            }
            closeFactory(factory, context)
        }
    }

    private fun dispatchLogOut(pending: PendingLogout) {
        if (pending.isSignalDone()) return
        try {
            val future = pending.client.sendUnsafe(TdApi.LogOut())
            if (future == null) {
                pending.onLogOutFailed("TDLib client did not accept logout request")
                return
            }
            future.whenComplete { ok, error ->
                if (error != null) {
                    val reason = describeTdError(unwrapCompletionError(error))
                    log.warn("TDLib LogOut failed: {}", reason)
                    pending.onLogOutFailed(reason)
                } else if (ok == null) {
                    log.warn("TDLib LogOut completed with null result")
                    pending.onLogOutFailed("empty TDLib logout response")
                } else {
                    log.info("TDLib LogOut returned Ok — waiting for AuthorizationStateClosed")
                    pending.onLogOutAccepted()
                }
            }
        } catch (e: Exception) {
            val reason = describeTdError(e)
            log.warn("Failed to dispatch TDLib LogOut: {}", reason)
            pending.onLogOutFailed(reason)
        }
    }

    private fun unwrapCompletionError(error: Throwable): Throwable = when (error) {
        is CompletionException -> error.cause ?: error
        is ExecutionException -> error.cause ?: error
        else -> error
    }

    private fun describeTdError(error: Throwable): String = when (error) {
        is TelegramError -> "TDLib error ${error.errorCode}: ${error.errorMessage}"
        else -> error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    }

    private fun logoutFailureMessage(reason: String): String =
        "TDLib did not complete logout ($reason). Live Telegram access has been stopped, " +
            "but the Telegram session may still be active on Telegram's servers; " +
            "revoke it in Telegram > Settings > Devices."

    private fun logoutTimeoutMessage(logOutAccepted: Boolean, timeout: Duration): String {
        val window = formatTimeout(timeout)
        val detail = if (logOutAccepted) {
            "TDLib returned Ok for LogOut, but did not finish closing the session within $window"
        } else {
            "TDLib did not complete logout within $window"
        }
        return "$detail. Live Telegram access has been stopped, " +
            "but the Telegram session may still be active on Telegram's servers; " +
            "revoke it in Telegram > Settings > Devices."
    }

    private fun formatTimeout(timeout: Duration): String {
        val millis = timeout.toMillis()
        return if (millis >= 1000L && millis % 1000L == 0L) "${millis / 1000L}s" else "${millis}ms"
    }

    /**
     * Close the factory on the shared executor so the calling thread (and any
     * lock it holds) is freed immediately. Safe to call from inside [lock].
     */
    private fun closeFactoryAsync(factory: SimpleTelegramClientFactory, context: String) {
        try {
            clientLifecycleExecutor.execute { closeFactory(factory, context) }
        } catch (_: RejectedExecutionException) {
            log.warn("Skipping async TDLib factory close ({}) because lifecycle executor is shut down", context)
        }
    }

    private fun closeFactory(factory: SimpleTelegramClientFactory, context: String) {
        try {
            TdLibFactoryLifecycle.close(factory)
            log.debug("TDLib factory closed ({})", context)
        } catch (e: Exception) {
            log.warn("Error closing TDLib client factory ({}): {}", context, e.message, e)
        }
    }

    private fun ensureNativeInit() {
        // Kotlin's `by lazy` is synchronized by default — safe for concurrent access.
        nativeInitOnce
    }

    private fun buildSettings(apiId: Int, apiHash: String): TDLibSettings {
        val settings = TDLibSettings.create(APIToken(apiId, apiHash))
        val label = accountLabel
        val named = telegramProperties.accounts.entries
            .firstOrNull { (candidate, _) ->
                dev.telegrammcp.server.client.TelegramAccountRegistry.normalizeLabel(candidate) == label
            }
            ?.value
        val database = named?.database ?: props.database
        val session = named?.session ?: props.session

        settings.databaseDirectoryPath = database.directory.takeIf { it.isNotBlank() }
            ?.let { platformPaths.resolveApplicationPath(it, "Telegram account '$label' database directory") }
            ?: platformPaths.tdLibDatabaseDirectory(label)
        database.downloadsDirectory.takeIf { it.isNotBlank() }?.let {
            settings.downloadedFilesDirectoryPath =
                platformPaths.resolveApplicationPath(it, "Telegram account '$label' downloads directory")
        } ?: run {
            settings.downloadedFilesDirectoryPath = platformPaths.tdLibDownloadsDirectory(label)
        }
        LocalAccessChecks.prepareOwnerDirectory(settings.databaseDirectoryPath)
        LocalAccessChecks.prepareOwnerDirectory(settings.downloadedFilesDirectoryPath)
        log.warn(
            "TDLib session directory {} is not encrypted by TDLib; protect it with volume encryption",
            settings.databaseDirectoryPath,
        )
        settings.setFileDatabaseEnabled(database.useFileDatabase)
        settings.setChatInfoDatabaseEnabled(database.useChatInfoDatabase)
        settings.setMessageDatabaseEnabled(database.useMessageDatabase)

        settings.setUseTestDatacenter(session.useTestDc)
        settings.systemLanguageCode = session.systemLanguageCode
        settings.deviceModel = session.deviceModel
        // Version reported to Telegram → Settings → Devices. Bound to
        // BuildProperties (= gradle project.version, derived from the git tag
        // at build time) so it stays honest across releases. No YAML fallback
        // — a missing build-info.properties should fail loudly, not mask
        // behind a stale placeholder.
        settings.applicationVersion = buildProperties?.version
            ?: error("build-info.properties missing — rebuild the jar with `springBoot { buildInfo() }` enabled")
        return settings
    }
}

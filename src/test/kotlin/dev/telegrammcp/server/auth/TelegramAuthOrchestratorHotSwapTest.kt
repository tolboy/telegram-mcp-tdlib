package dev.telegrammcp.server.auth

import dev.telegrammcp.server.api.TelegramAuthController
import dev.telegrammcp.server.client.DelegatingTelegramClientService
import dev.telegrammcp.server.client.MessageSendTracker
import dev.telegrammcp.server.client.TdLibClientServiceFactory
import dev.telegrammcp.server.client.TelegramAccountRegistry
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.client.TelegramConnectionStates
import dev.telegrammcp.server.client.registerAccountClients
import dev.telegrammcp.server.config.TdLibProperties
import dev.telegrammcp.server.exception.TdLibAuthException
import dev.telegrammcp.server.service.PlatformPaths
import dev.telegrammcp.server.service.AccountArtifactOwnership
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.ratelimiter.RateLimiter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import it.tdlight.client.ClientInteraction
import it.tdlight.client.GenericUpdateHandler
import it.tdlight.client.InputParameter
import it.tdlight.client.SimpleTelegramClient
import it.tdlight.client.SimpleTelegramClientBuilder
import it.tdlight.client.SimpleTelegramClientFactory
import it.tdlight.client.TelegramError
import it.tdlight.jni.TdApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.info.BuildProperties
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.http.HttpStatus
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.util.Properties
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The auth-wizard hot-swap builds its live service through the shared factory. */
class TelegramAuthOrchestratorHotSwapTest {

    @TempDir
    lateinit var tempDir: Path

    private val states = TelegramConnectionStates()
    private val meters = SimpleMeterRegistry()
    private val fallback = mockk<dev.telegrammcp.server.client.TelegramClientService>(relaxed = true)
    private val delegating = DelegatingTelegramClientService.wrapping(fallback)
    private val authState = TelegramAuthStateHolder()
    private val credentials = RuntimeCredentialsHolder()
    private val artifactOwnership by lazy {
        AccountArtifactOwnership(mockk { every { applicationDataDirectory } returns tempDir })
    }
    private lateinit var orchestrator: TelegramAuthOrchestrator

    private fun createOrchestrator(expectedUserId: Long? = null) = TelegramAuthOrchestrator(
        props = TdLibProperties(
            auth = TdLibProperties.Auth(expectedUserId = expectedUserId),
            database = TdLibProperties.Database(directory = tempDir.resolve("session").toString()),
        ),
        authStateHolder = authState,
        runtimeCredentials = credentials,
        rateLimiter = RateLimiter.ofDefaults("hot-swap-test"),
        circuitBreaker = CircuitBreaker.ofDefaults("hot-swap-test"),
        meterRegistry = meters,
        delegatingClient = delegating,
        platformPaths = PlatformPaths(),
        artifactOwnership = artifactOwnership,
        clientServices = TdLibClientServiceFactory(states, meters),
    )

    @BeforeEach
    fun setUp() {
        orchestrator = createOrchestrator()
    }

    @AfterEach
    fun shutdown() = orchestrator.shutdownLifecycleExecutor()

    @Test
    fun `ready received before build completes still installs the live service`() {
        val authorization = authorizationHandler()
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        assertTrue(authState.getState() is AuthState.VerifyingAccount)
        assertSame(fallback, delegating.current())

        assertTrue(orchestrator.acceptBuiltClient(0, builtClient()))
        assertTrue(authState.getState() is AuthState.Ready)
        assertTrue(delegating.current() is dev.telegrammcp.server.client.TdLibClientService)
    }

    @Test
    fun `wizard reports ready only after the configured account matches`() {
        orchestrator.shutdownLifecycleExecutor()
        orchestrator = createOrchestrator(expectedUserId = 42)
        val registry = AuthWizardRuntimeConfig()
            .authWizardAccountRegistry(delegating, AuthWizardProperties(), orchestrator, artifactOwnership)
        assertFailsWith<TdLibAuthException> { registry.expectedAccountGate("default") }
        val authorization = authorizationHandler()
        val built = builtClient()
        val getMe = CompletableFuture<TdApi.User>()
        every { built.client.send(any<TdApi.GetMe>()) } returns getMe
        stubConfirmedLogout(built, authorization)
        orchestrator.acceptBuiltClient(0, built)

        repeat(2) { authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady())) }
        assertTrue(authState.getState() is AuthState.VerifyingAccount)
        assertFalse(assertNotNull(registry.expectedAccountGate("default")).isReady())
        assertEquals("verifyingAccount", AuthStateDto.from(authState.getState()).state)
        verify(exactly = 1) { built.client.send(any<TdApi.GetMe>()) }

        getMe.complete(TdApi.User().apply { id = 42 })
        assertTrue(authState.getState() is AuthState.Ready)
        assertTrue(assertNotNull(registry.expectedAccountGate("default")).isReady())
        val outcome = orchestrator.logout()
        assertTrue(outcome is TelegramAuthOrchestrator.LogoutOutcome.Completed)
        assertFailsWith<TdLibAuthException> { registry.expectedAccountGate("default") }
    }

    @Test
    fun `wizard refuses local access after a mismatched account`() {
        orchestrator.shutdownLifecycleExecutor()
        orchestrator = createOrchestrator(expectedUserId = 42)
        val registry = AuthWizardRuntimeConfig()
            .authWizardAccountRegistry(delegating, AuthWizardProperties(), orchestrator, artifactOwnership)
        val authorization = authorizationHandler()
        val built = builtClient()
        every { built.client.send(any<TdApi.GetMe>()) } returns CompletableFuture.completedFuture(
            TdApi.User().apply { id = 43 },
        )
        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        assertTrue(authState.getState() is AuthState.Error)
        val gate = assertNotNull(registry.expectedAccountGate("default"))
        assertFalse(gate.isReady())
        assertFailsWith<TdLibAuthException> { gate.awaitReady() }
    }

    @Test
    fun `a late account match does not reopen a logged-out wizard`() {
        orchestrator.shutdownLifecycleExecutor()
        orchestrator = createOrchestrator(expectedUserId = 42)
        val authorization = authorizationHandler()
        val built = builtClient()
        val getMe = CompletableFuture<TdApi.User>()
        every { built.client.send(any<TdApi.GetMe>()) } returns getMe
        stubConfirmedLogout(built, authorization)
        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        val outcome = orchestrator.logout()
        assertTrue(outcome is TelegramAuthOrchestrator.LogoutOutcome.Completed)

        getMe.complete(TdApi.User().apply { id = 42 })

        assertTrue(authState.getState() is AuthState.LoggedOut)
        assertSame(fallback, delegating.current())
        verify(exactly = 0) { built.client.send(any<TdApi.SearchPublicChat>()) }
    }

    @Test
    fun `logout invalidates an in-flight build and ignores its late updates`() {
        val authorization = authorizationHandler()
        credentials.set(RuntimeCredentialsHolder.Credentials(123, "test-hash"))
        val pendingCode = authState.awaitCode()

        val outcome = orchestrator.logout()
        assertTrue(outcome is TelegramAuthOrchestrator.LogoutOutcome.CancelledLocally)
        assertTrue(authState.getState() is AuthState.Idle)
        assertTrue(pendingCode.isCancelled)
        assertFalse(credentials.hasCredentials())
        assertFalse(orchestrator.acceptBuiltClient(0, builtClient()))
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateClosed()))
        assertTrue(authState.getState() is AuthState.Idle)
        assertSame(fallback, delegating.current())
    }

    @Test
    fun `late interaction cannot replace the current authentication prompt`() {
        val builder = mockk<SimpleTelegramClientBuilder>(relaxed = true)
        val interaction = slot<ClientInteraction>()
        every { builder.setClientInteraction(capture(interaction)) } returns Unit
        orchestrator.configureBuilder(builder, MessageSendTracker(), "")
        val outcome = orchestrator.logout()
        assertTrue(outcome is TelegramAuthOrchestrator.LogoutOutcome.CancelledLocally)

        val result = interaction.captured.onParameterRequest(InputParameter.ASK_PASSWORD, mockk())
        assertTrue(result.isCompletedExceptionally)
        assertTrue(authState.getState() is AuthState.Idle)
        assertFalse(authState.submitPassword("stale"))
    }

    @Test
    fun `unexpected close detaches the live delegate and shutdown closes the factory`() {
        val authorization = authorizationHandler()
        val built = builtClient()
        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        assertTrue(delegating.current() is dev.telegrammcp.server.client.TdLibClientService)

        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateClosed()))
        assertTrue(authState.getState() is AuthState.Error)
        assertSame(fallback, delegating.current())
        verify(timeout = 2000, exactly = 1) { built.factory.close() }
    }

    private fun stubConfirmedLogout(
        built: TelegramAuthOrchestrator.BuiltClient,
        authorization: GenericUpdateHandler<TdApi.UpdateAuthorizationState>,
    ) {
        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } answers {
            authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateLoggingOut()))
            authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateClosed()))
            CompletableFuture.completedFuture(TdApi.Ok())
        }
    }

    private fun authController(target: TelegramAuthOrchestrator = orchestrator): TelegramAuthController {
        val registry = TelegramAccountRegistry(artifactOwnership).apply {
            register(TelegramAccountRegistry.AccountHandle("default", delegating.proxy))
        }
        return TelegramAuthController(target, authState, registry, AuthWizardProperties())
    }

    private fun builtClient() = TelegramAuthOrchestrator.BuiltClient(
        mockk<SimpleTelegramClientFactory>(relaxed = true),
        mockk<SimpleTelegramClient>(relaxed = true),
        MessageSendTracker(),
    )

    private fun authorizationHandler(myGeneration: Int? = null): GenericUpdateHandler<TdApi.UpdateAuthorizationState> {
        val builder = mockk<SimpleTelegramClientBuilder>(relaxed = true)
        val handler = slot<GenericUpdateHandler<TdApi.UpdateAuthorizationState>>()
        every { builder.addUpdateHandler(TdApi.UpdateAuthorizationState::class.java, capture(handler)) } returns Unit
        if (myGeneration == null) {
            orchestrator.configureBuilder(builder, MessageSendTracker(), "")
        } else {
            orchestrator.configureBuilder(builder, MessageSendTracker(), "", myGeneration)
        }
        return handler.captured
    }

    /** Builds the wizard's client handlers and returns one that calls all its connection-state handlers. */
    private fun connectionHandler(): GenericUpdateHandler<TdApi.UpdateConnectionState> {
        val builder = mockk<SimpleTelegramClientBuilder>(relaxed = true)
        val handlers = mutableListOf<GenericUpdateHandler<TdApi.UpdateConnectionState>>()
        every { builder.addUpdateHandler(TdApi.UpdateConnectionState::class.java, capture(handlers)) } returns Unit
        orchestrator.configureBuilder(builder, MessageSendTracker(), "")
        return GenericUpdateHandler { update -> handlers.forEach { it.onUpdate(update) } }
    }

    @Test
    fun `a hot-swapped service has the timeout health and the connection state of its account`() {
        val connection = connectionHandler()
        val service = orchestrator.hotSwap(mockk(relaxed = true))
        assertSame(service, delegating.current())

        val health = service.timeoutHealth
        health.onDispatch()
        connection.onUpdate(TdApi.UpdateConnectionState(TdApi.ConnectionStateReady()))
        // Not alwaysCounting(): with the client's state Ready one flooded scope does not count.
        assertFalse(health.countsTowardBreaker("send chat 1"))
        assertTrue(states.isReady("default"))

        connection.onUpdate(TdApi.UpdateConnectionState(TdApi.ConnectionStateConnecting()))
        // The same health follows the client's connection state.
        assertTrue(health.countsTowardBreaker("send chat 1"))
    }

    @Test
    fun `recreating the wizard client forgets the old client's connection state`() {
        val oldConnection = connectionHandler()
        val health = orchestrator.hotSwap(mockk(relaxed = true)).timeoutHealth
        health.onDispatch()
        oldConnection.onUpdate(TdApi.UpdateConnectionState(TdApi.ConnectionStateReady()))
        assertTrue(states.isReachable("default"))

        // logout / a new initAuth tears the client down.
        orchestrator.destroyCurrentClient()
        assertFalse(states.isReachable("default"))
        assertTrue(health.countsTowardBreaker("send chat 1"))

        // The next client starts without a state; the old client's late updates are ignored.
        val newConnection = connectionHandler()
        oldConnection.onUpdate(TdApi.UpdateConnectionState(TdApi.ConnectionStateReady()))
        assertFalse(states.isReachable("default"))
        newConnection.onUpdate(TdApi.UpdateConnectionState(TdApi.ConnectionStateReady()))
        assertTrue(states.isReachable("default"))
    }

    @Test
    fun `wizard settings prepare private database and download directories before TDLib starts`() {
        val database = tempDir.resolve("session")
        val downloads = tempDir.resolve("downloads")
        val wizard = TelegramAuthOrchestrator(
            props = TdLibProperties(database = TdLibProperties.Database(directory = database.toString(), downloadsDirectory = downloads.toString())),
            authStateHolder = TelegramAuthStateHolder(),
            runtimeCredentials = RuntimeCredentialsHolder(),
            rateLimiter = RateLimiter.ofDefaults("wizard-directory-test"),
            circuitBreaker = CircuitBreaker.ofDefaults("wizard-directory-test"),
            meterRegistry = meters,
            delegatingClient = delegating,
            platformPaths = PlatformPaths(),
            buildProperties = BuildProperties(Properties().apply { setProperty("version", "test") }),
        )
        val buildSettings = TelegramAuthOrchestrator::class.java.getDeclaredMethod("buildSettings", Int::class.javaPrimitiveType, String::class.java)
        buildSettings.isAccessible = true
        buildSettings.invoke(wizard, 123, "test-hash")
        for (directory in listOf(database, downloads)) {
            assertTrue(Files.isDirectory(directory))
            if (Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) != null) {
                assertEquals(
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
                    Files.getPosixFilePermissions(directory),
                )
            }
        }
    }

    @Test
    fun `completed logout stops live Telegram access immediately, waits for LogOut Ok and Closed, does not directly delete files, and closes factory only afterward`() {
        val sessionDir = tempDir.resolve("session")
        Files.createDirectories(sessionDir)
        val sessionFile = sessionDir.resolve("td.binlog")
        Files.writeString(sessionFile, "keep-session-files")

        orchestrator.shutdownLifecycleExecutor()
        orchestrator = createOrchestrator(expectedUserId = 42)
        val registry = AuthWizardRuntimeConfig()
            .authWizardAccountRegistry(delegating, AuthWizardProperties(), orchestrator, artifactOwnership)
        val authorization = authorizationHandler()
        val built = builtClient()
        val events = CopyOnWriteArrayList<String>()
        val logOutDispatched = CountDownLatch(1)
        val factoryClosed = CountDownLatch(1)
        val logOutFuture = CompletableFuture<TdApi.Ok>()

        every { built.client.send(any<TdApi.GetMe>()) } returns CompletableFuture.completedFuture(
            TdApi.User().apply { id = 42 },
        )
        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } answers {
            events.add("logOutDispatched")
            logOutDispatched.countDown()
            logOutFuture
        }
        every { built.factory.close() } answers {
            events.add("factoryClose")
            factoryClosed.countDown()
        }

        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        assertTrue(authState.getState() is AuthState.Ready)
        val gate = assertNotNull(registry.expectedAccountGate("default"))
        assertTrue(gate.isReady())

        val controller = authController()
        val caller = Executors.newSingleThreadExecutor()
        try {
            val responseFuture = caller.submit<org.springframework.http.ResponseEntity<AuthStateDto>> {
                controller.logout()
            }
            assertTrue(logOutDispatched.await(3, TimeUnit.SECONDS))

            // Invariant: local tool access stops immediately before Telegram answers.
            assertSame(fallback, delegating.current())
            assertFalse(gate.isReady())
            assertFailsWith<TdLibAuthException> { gate.awaitReady() }
            assertFailsWith<TdLibAuthException> { registry.expectedAccountGate("default") }
            assertTrue(authState.getState() is AuthState.LoggingOut)
            assertEquals("loggingOut", AuthStateDto.from(authState.getState()).state)
            assertEquals("pending", AuthStateDto.from(authState.getState()).logoutOutcome)

            // AuthorizationStateLoggingOut is emitted before auth.logOut hits the network: not completion.
            authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateLoggingOut()))
            assertFalse(responseFuture.isDone)
            assertTrue(authState.getState() is AuthState.LoggingOut)
            verify(exactly = 0) { built.factory.close() }

            // LogOut returning Ok starts destroy_auth_keys(); still wait for AuthorizationStateClosed.
            events.add("logOutOk")
            logOutFuture.complete(TdApi.Ok())
            Thread.sleep(50)
            assertFalse(responseFuture.isDone)
            verify(exactly = 0) { built.factory.close() }

            // Expected AuthorizationStateClosed completes logout without becoming AuthState.Error.
            events.add("closedUpdate")
            authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateClosed()))

            val response = responseFuture.get(3, TimeUnit.SECONDS)
            assertEquals(HttpStatus.OK, response.statusCode)
            assertEquals("loggedOut", response.body?.state)
            assertEquals("completed", response.body?.logoutOutcome)
            assertNull(response.body?.errorMessage)
            assertTrue(authState.getState() is AuthState.LoggedOut)
            assertTrue(factoryClosed.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("logOutDispatched", "logOutOk", "closedUpdate", "factoryClose"), events)
            assertTrue(Files.exists(sessionFile), "Orchestrator must not directly delete files on disk (TDLib manages its own database)")
        } finally {
            caller.shutdownNow()
        }
    }

    @Test
    fun `logout TDLib error reports unconfirmed logout with manual revoke guidance and closes factory only after error`() {
        val authorization = authorizationHandler()
        val built = builtClient()
        val events = CopyOnWriteArrayList<String>()
        val logOutDispatched = CountDownLatch(1)
        val factoryClosed = CountDownLatch(1)
        val logOutFuture = CompletableFuture<TdApi.Ok>()

        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } answers {
            events.add("logOutDispatched")
            logOutDispatched.countDown()
            logOutFuture
        }
        every { built.factory.close() } answers {
            events.add("factoryClose")
            factoryClosed.countDown()
        }

        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        assertTrue(authState.getState() is AuthState.Ready)

        val controller = authController()
        val caller = Executors.newSingleThreadExecutor()
        try {
            val responseFuture = caller.submit<org.springframework.http.ResponseEntity<AuthStateDto>> {
                controller.logout()
            }
            assertTrue(logOutDispatched.await(3, TimeUnit.SECONDS))
            assertSame(fallback, delegating.current())
            verify(exactly = 0) { built.factory.close() }

            events.add("logOutError")
            logOutFuture.completeExceptionally(TelegramError(TdApi.Error(500, "network down")))

            val response = responseFuture.get(3, TimeUnit.SECONDS)
            assertEquals(HttpStatus.BAD_GATEWAY, response.statusCode)
            assertEquals("logoutFailed", response.body?.state)
            assertEquals("failed", response.body?.logoutOutcome)
            val msg = assertNotNull(response.body?.errorMessage)
            assertTrue(msg.contains("network down"))
            assertTrue(msg.contains("may still be active"))
            assertTrue(msg.contains("Telegram > Settings > Devices"))
            assertFalse(authState.getState() is AuthState.LoggedOut)
            val state = assertTrueAndCast<AuthState.LogoutFailed>(authState.getState())
            assertFalse(state.timedOut)

            assertTrue(factoryClosed.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("logOutDispatched", "logOutError", "factoryClose"), events)

            // Late AuthorizationStateClosed triggered by factory.close()'s TdApi.Close must not become Error.
            authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateClosed()))
            assertTrue(authState.getState() is AuthState.LogoutFailed)
        } finally {
            caller.shutdownNow()
        }
    }

    @Test
    fun `logout with no answer hits bounded timeout, warns user to revoke manually, and closes factory only after timeout`() {
        orchestrator.logoutTimeout = Duration.ofMillis(180)
        val authorization = authorizationHandler()
        val built = builtClient()
        val logOutDispatched = CountDownLatch(1)
        val factoryClosed = CountDownLatch(1)
        val closeTimestampNanos = CompletableFuture<Long>()

        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } answers {
            logOutDispatched.countDown()
            CompletableFuture<TdApi.Ok>()
        }
        every { built.factory.close() } answers {
            closeTimestampNanos.complete(System.nanoTime())
            factoryClosed.countDown()
        }

        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))

        val startedNanos = System.nanoTime()
        val controller = authController()
        val response = controller.logout()
        val returnedNanos = System.nanoTime()

        assertTrue(logOutDispatched.await(1, TimeUnit.SECONDS))
        assertEquals(HttpStatus.GATEWAY_TIMEOUT, response.statusCode)
        assertEquals("logoutFailed", response.body?.state)
        assertEquals("timedOut", response.body?.logoutOutcome)
        val msg = assertNotNull(response.body?.errorMessage)
        assertTrue(msg.contains("may still be active"))
        assertTrue(msg.contains("Telegram > Settings > Devices"))
        assertSame(fallback, delegating.current())
        val state = assertTrueAndCast<AuthState.LogoutFailed>(authState.getState())
        assertTrue(state.timedOut)

        assertTrue(factoryClosed.await(3, TimeUnit.SECONDS))
        val closedNanos = closeTimestampNanos.get(1, TimeUnit.SECONDS)
        val elapsedToCloseMs = TimeUnit.NANOSECONDS.toMillis(closedNanos - startedNanos)
        assertTrue(elapsedToCloseMs >= 150, "Factory closed too early (${elapsedToCloseMs}ms < timeout)")
        assertTrue(TimeUnit.NANOSECONDS.toMillis(returnedNanos - startedNanos) < 2000)
    }

    @Test
    fun `logout where LogOut returns Ok without AuthorizationStateClosed times out as unconfirmed`() {
        orchestrator.logoutTimeout = Duration.ofMillis(150)
        val authorization = authorizationHandler()
        val built = builtClient()
        val factoryClosed = CountDownLatch(1)

        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } returns CompletableFuture.completedFuture(TdApi.Ok())
        every { built.factory.close() } answers { factoryClosed.countDown() }

        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))

        val outcome = orchestrator.logout()
        val failed = assertTrueAndCast<TelegramAuthOrchestrator.LogoutOutcome.Failed>(outcome)
        assertTrue(failed.state.timedOut)
        assertTrue(failed.state.errorMessage.contains("Telegram > Settings > Devices"))
        assertFalse(authState.getState() is AuthState.LoggedOut)
        assertTrue(factoryClosed.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun `logout during code and QR login cancels locally without sending LogOut or claiming remote logout`() {
        val controller = authController()

        // Code login in progress
        val authCode = authorizationHandler(0)
        val builtCode = builtClient()
        orchestrator.acceptBuiltClient(0, builtCode)
        val pendingCode = authState.awaitCode()
        authCode.onUpdate(
            TdApi.UpdateAuthorizationState(
                TdApi.AuthorizationStateWaitCode(TdApi.AuthenticationCodeInfo().apply { phoneNumber = "+15550001111" }),
            ),
        )
        assertTrue(authState.getState() is AuthState.WaitingCode)

        val codeResponse = controller.logout()
        assertEquals(HttpStatus.OK, codeResponse.statusCode)
        assertEquals("idle", codeResponse.body?.state)
        assertEquals("cancelledLocally", codeResponse.body?.logoutOutcome)
        assertNull(codeResponse.body?.errorMessage)
        assertTrue(authState.getState() is AuthState.Idle)
        assertTrue(pendingCode.isCancelled)
        verify(exactly = 0) { builtCode.client.sendUnsafe(any<TdApi.LogOut>()) }
        verify(exactly = 0) { builtCode.client.send(any<TdApi.LogOut>()) }
        verify(timeout = 2000, exactly = 1) { builtCode.factory.close() }

        // QR login in progress (generation is now 1)
        val authQr = authorizationHandler(1)
        val builtQr = builtClient()
        assertTrue(orchestrator.acceptBuiltClient(1, builtQr))
        authQr.onUpdate(
            TdApi.UpdateAuthorizationState(
                TdApi.AuthorizationStateWaitOtherDeviceConfirmation("tg://login?token=abc"),
            ),
        )
        assertTrue(authState.getState() is AuthState.WaitingQr)

        val qrResponse = controller.logout()
        assertEquals(HttpStatus.OK, qrResponse.statusCode)
        assertEquals("idle", qrResponse.body?.state)
        assertEquals("cancelledLocally", qrResponse.body?.logoutOutcome)
        assertTrue(authState.getState() is AuthState.Idle)
        verify(exactly = 0) { builtQr.client.sendUnsafe(any<TdApi.LogOut>()) }
        verify(timeout = 2000, exactly = 1) { builtQr.factory.close() }

        // No client at all
        val idleResponse = controller.logout()
        assertEquals(HttpStatus.OK, idleResponse.statusCode)
        assertEquals("idle", idleResponse.body?.state)
        assertEquals("cancelledLocally", idleResponse.body?.logoutOutcome)
        assertTrue(authState.getState() is AuthState.Idle)
    }

    @Test
    fun `logout during an in-flight initAuth build cancels promptly and closes the discarded factory`() {
        val buildStarted = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        val built = builtClient()
        val factoryClosed = CountDownLatch(1)
        every { built.factory.close() } answers { factoryClosed.countDown() }

        orchestrator.clientBuilder = { _, _, _, _ ->
            buildStarted.countDown()
            assertTrue(releaseBuild.await(5, TimeUnit.SECONDS))
            built
        }

        orchestrator.initAuth(123, "test-hash", "+15550001111")
        assertTrue(buildStarted.await(3, TimeUnit.SECONDS))

        // Must return promptly while buildTdlibClient is still blocked, without claiming LoggedOut.
        val outcome = orchestrator.logout()
        assertTrue(outcome is TelegramAuthOrchestrator.LogoutOutcome.CancelledLocally)
        assertTrue(authState.getState() is AuthState.Idle)
        assertFalse(credentials.hasCredentials())
        verify(exactly = 0) { built.client.sendUnsafe(any<TdApi.LogOut>()) }

        releaseBuild.countDown()
        assertTrue(factoryClosed.await(3, TimeUnit.SECONDS))
        assertNull(orchestrator.getClient())
        assertTrue(authState.getState() is AuthState.Idle)
    }

    @Test
    fun `new login started while an old logout is pending serializes factory close before the next build and blocks state overwrite`() {
        val events = CopyOnWriteArrayList<String>()
        val auth1 = authorizationHandler(0)
        val built1 = builtClient()
        val built2 = builtClient()
        val logOutDispatched = CountDownLatch(1)
        val logOutFuture = CompletableFuture<TdApi.Ok>()
        val build2Completed = CountDownLatch(1)
        var auth2: GenericUpdateHandler<TdApi.UpdateAuthorizationState>? = null

        every { built1.client.sendUnsafe(any<TdApi.LogOut>()) } answers {
            events.add("logOut1Dispatched")
            logOutDispatched.countDown()
            logOutFuture
        }
        every { built1.factory.close() } answers {
            events.add("factory1Close")
        }

        orchestrator.clientBuilder = { _, _, phone, gen ->
            events.add("build2Started")
            val builder = mockk<SimpleTelegramClientBuilder>(relaxed = true)
            val handlerSlot = slot<GenericUpdateHandler<TdApi.UpdateAuthorizationState>>()
            every { builder.addUpdateHandler(TdApi.UpdateAuthorizationState::class.java, capture(handlerSlot)) } returns Unit
            orchestrator.configureBuilder(builder, built2.sendTracker, phone, gen)
            auth2 = handlerSlot.captured
            build2Completed.countDown()
            built2
        }

        orchestrator.acceptBuiltClient(0, built1)
        auth1.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        assertTrue(authState.getState() is AuthState.Ready)

        val caller = Executors.newSingleThreadExecutor()
        try {
            val oldLogoutFuture = caller.submit<TelegramAuthOrchestrator.LogoutOutcome> {
                orchestrator.logout()
            }
            assertTrue(logOutDispatched.await(3, TimeUnit.SECONDS))
            assertTrue(authState.getState() is AuthState.LoggingOut)

            // Start a new login while the old logout is still awaiting Telegram!
            orchestrator.initAuth(456, "new-hash", null)
            assertTrue(authState.getState() is AuthState.Idle)
            Thread.sleep(50)
            assertFalse("build2Started" in events, "Next build must wait for old logout and factory1.close()")
            assertFalse("factory1Close" in events, "factory1 must not close before old logout completes")

            // Complete the old logout now.
            events.add("logOut1Confirmed")
            logOutFuture.complete(TdApi.Ok())
            auth1.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateClosed()))

            // Old logout caller still receives its own Confirmed outcome.
            val oldOutcome = oldLogoutFuture.get(3, TimeUnit.SECONDS)
            assertTrue(oldOutcome is TelegramAuthOrchestrator.LogoutOutcome.Completed)

            // New login builds strictly AFTER factory1.close().
            assertTrue(build2Completed.await(3, TimeUnit.SECONDS))
            assertEquals(
                listOf("logOut1Dispatched", "logOut1Confirmed", "factory1Close", "build2Started"),
                events,
            )

            // Old logout did not overwrite the new login's state; wait briefly for acceptBuiltClient.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (orchestrator.getClient() !== built2.client && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertSame(built2.client, orchestrator.getClient())
            assertFalse(authState.getState() is AuthState.LoggedOut)

            // New login progresses cleanly; stale updates from client1 cannot disrupt it.
            assertNotNull(auth2).onUpdate(
                TdApi.UpdateAuthorizationState(
                    TdApi.AuthorizationStateWaitOtherDeviceConfirmation("tg://login?token=fresh"),
                ),
            )
            assertTrue(authState.getState() is AuthState.WaitingQr)
            auth1.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
            auth1.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateClosed()))
            assertTrue(authState.getState() is AuthState.WaitingQr)
        } finally {
            caller.shutdownNow()
        }
    }

    @Test
    fun `concurrent double logout shares the single in-flight LogOut and sequential double logout preserves terminal outcome`() {
        val authorization = authorizationHandler()
        val built = builtClient()
        val logOutDispatched = CountDownLatch(1)
        val factoryClosed = CountDownLatch(1)
        val logOutFuture = CompletableFuture<TdApi.Ok>()

        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } answers {
            logOutDispatched.countDown()
            logOutFuture
        }
        every { built.factory.close() } answers { factoryClosed.countDown() }

        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))

        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<TelegramAuthOrchestrator.LogoutOutcome> { orchestrator.logout() }
            assertTrue(logOutDispatched.await(3, TimeUnit.SECONDS))
            val second = pool.submit<TelegramAuthOrchestrator.LogoutOutcome> { orchestrator.logout() }
            Thread.sleep(50)

            // Second concurrent logout joined the first: only one LogOut sent, factory still open.
            assertFalse(second.isDone)
            verify(exactly = 1) { built.client.sendUnsafe(any<TdApi.LogOut>()) }
            verify(exactly = 0) { built.factory.close() }

            logOutFuture.complete(TdApi.Ok())
            authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateClosed()))

            assertTrue(first.get(3, TimeUnit.SECONDS) is TelegramAuthOrchestrator.LogoutOutcome.Completed)
            assertTrue(second.get(3, TimeUnit.SECONDS) is TelegramAuthOrchestrator.LogoutOutcome.Completed)
            assertTrue(factoryClosed.await(3, TimeUnit.SECONDS))
            verify(exactly = 1) { built.factory.close() }

            // Sequential double logout after confirmed logout stays Confirmed (idempotent).
            val third = orchestrator.logout()
            assertTrue(third is TelegramAuthOrchestrator.LogoutOutcome.Completed)
            assertTrue(authState.getState() is AuthState.LoggedOut)
            verify(exactly = 1) { built.client.sendUnsafe(any<TdApi.LogOut>()) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `sequential double logout after a failed logout preserves LogoutFailed warning instead of claiming LoggedOut`() {
        val authorization = authorizationHandler()
        val built = builtClient()
        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } returns CompletableFuture.failedFuture(
            TelegramError(TdApi.Error(500, "offline")),
        )
        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))

        val controller = authController()
        val first = controller.logout()
        assertEquals(HttpStatus.BAD_GATEWAY, first.statusCode)
        assertEquals("logoutFailed", first.body?.state)

        val second = controller.logout()
        assertEquals(HttpStatus.BAD_GATEWAY, second.statusCode)
        assertEquals("logoutFailed", second.body?.state)
        assertTrue(assertNotNull(second.body?.errorMessage).contains("Telegram > Settings > Devices"))
        assertTrue(authState.getState() is AuthState.LogoutFailed)
    }

    @Test
    fun `logout after expected-account mismatch still revokes the authenticated TDLib session`() {
        orchestrator.shutdownLifecycleExecutor()
        orchestrator = createOrchestrator(expectedUserId = 42)
        val authorization = authorizationHandler()
        val built = builtClient()
        every { built.client.send(any<TdApi.GetMe>()) } returns CompletableFuture.completedFuture(
            TdApi.User().apply { id = 43 },
        )
        stubConfirmedLogout(built, authorization)

        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        assertTrue(authState.getState() is AuthState.Error)

        val outcome = orchestrator.logout()
        assertTrue(outcome is TelegramAuthOrchestrator.LogoutOutcome.Completed)
        assertTrue(authState.getState() is AuthState.LoggedOut)
        verify(exactly = 1) { built.client.sendUnsafe(any<TdApi.LogOut>()) }
    }

    @Test
    fun `application shutdown stays bounded when a remote logout is pending without an answer`() {
        orchestrator.logoutTimeout = Duration.ofSeconds(30)
        val authorization = authorizationHandler()
        val built = builtClient()
        val logOutDispatched = CountDownLatch(1)
        val factoryClosed = CountDownLatch(1)

        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } answers {
            logOutDispatched.countDown()
            CompletableFuture<TdApi.Ok>()
        }
        every { built.factory.close() } answers { factoryClosed.countDown() }

        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))

        val caller = Executors.newSingleThreadExecutor()
        try {
            val logoutFuture = caller.submit<TelegramAuthOrchestrator.LogoutOutcome> { orchestrator.logout() }
            assertTrue(logOutDispatched.await(3, TimeUnit.SECONDS))

            val startNanos = System.nanoTime()
            orchestrator.shutdownLifecycleExecutor()
            val shutdownMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

            assertTrue(shutdownMs < 3000, "Shutdown blocked for ${shutdownMs}ms on pending logout")
            assertTrue(factoryClosed.await(2, TimeUnit.SECONDS))
            val outcome = logoutFuture.get(2, TimeUnit.SECONDS)
            assertTrue(outcome is TelegramAuthOrchestrator.LogoutOutcome.Failed)
            val finalState = assertTrueAndCast<AuthState.LogoutFailed>(authState.getState())
            assertTrue(finalState.errorMessage.contains("Telegram > Settings > Devices"))
        } finally {
            caller.shutdownNow()
        }
    }

    @Test
    fun `application shutdown does not leave auth state stuck in loggingOut when logout already confirmed`() {
        val authorization = authorizationHandler()
        val built = builtClient()
        val logOutHandlerAttached = CountDownLatch(1)
        val factoryClosed = CountDownLatch(1)
        val logOutFuture = object : CompletableFuture<TdApi.Ok>() {
            override fun whenComplete(
                action: java.util.function.BiConsumer<in TdApi.Ok, in Throwable>,
            ): CompletableFuture<TdApi.Ok> {
                val chained = super.whenComplete(action)
                logOutHandlerAttached.countDown()
                return chained
            }
        }

        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } returns logOutFuture
        every { built.factory.close() } answers { factoryClosed.countDown() }

        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))

        val caller = Executors.newSingleThreadExecutor()
        try {
            val logoutFuture = caller.submit<TelegramAuthOrchestrator.LogoutOutcome> { orchestrator.logout() }
            assertTrue(logOutHandlerAttached.await(3, TimeUnit.SECONDS))

            // Confirm logout right as shutdown runs: neither the HTTP caller nor authStateHolder
            // should remain stuck in LoggingOut.
            logOutFuture.complete(TdApi.Ok())
            authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateClosed()))
            orchestrator.shutdownLifecycleExecutor()

            assertTrue(factoryClosed.await(2, TimeUnit.SECONDS))
            val outcome = logoutFuture.get(2, TimeUnit.SECONDS)
            assertTrue(outcome is TelegramAuthOrchestrator.LogoutOutcome.Completed)
            assertTrue(authState.getState() is AuthState.LoggedOut)
        } finally {
            caller.shutdownNow()
        }
    }

    @Test
    fun `application shutdown while a newer login superseded a pending logout still preserves the newer state`() {
        orchestrator.logoutTimeout = Duration.ofSeconds(30)
        val authorization = authorizationHandler()
        val built1 = builtClient()
        val logOutDispatched = CountDownLatch(1)
        val factory1Closed = CountDownLatch(1)
        val build2Invoked = CountDownLatch(1)

        every { built1.client.sendUnsafe(any<TdApi.LogOut>()) } answers {
            logOutDispatched.countDown()
            CompletableFuture<TdApi.Ok>()
        }
        every { built1.factory.close() } answers { factory1Closed.countDown() }
        orchestrator.clientBuilder = { _, _, _, _ ->
            build2Invoked.countDown()
            builtClient()
        }

        orchestrator.acceptBuiltClient(0, built1)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))

        val caller = Executors.newSingleThreadExecutor()
        try {
            val oldLogoutFuture = caller.submit<TelegramAuthOrchestrator.LogoutOutcome> { orchestrator.logout() }
            assertTrue(logOutDispatched.await(3, TimeUnit.SECONDS))

            // Start a newer login (superseding the pending logout generation), then shut down.
            orchestrator.initAuth(456, "new-hash", null)
            assertTrue(authState.getState() is AuthState.Idle)

            val startNanos = System.nanoTime()
            orchestrator.shutdownLifecycleExecutor()
            val shutdownMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

            assertTrue(shutdownMs < 3000, "Shutdown blocked for ${shutdownMs}ms")
            assertTrue(factory1Closed.await(2, TimeUnit.SECONDS))
            assertTrue(oldLogoutFuture.get(2, TimeUnit.SECONDS) is TelegramAuthOrchestrator.LogoutOutcome.Failed)
            // Old logout must NOT overwrite the newer login's Idle state with LogoutFailed.
            assertTrue(authState.getState() is AuthState.Idle)
            assertFalse(build2Invoked.await(50, TimeUnit.MILLISECONDS))
        } finally {
            caller.shutdownNow()
        }
    }

    @Test
    fun `logout rejects a startup-configured default account without resetting its delegate`() {
        val registry = TelegramAccountRegistry(artifactOwnership)
        val startupService = mockk<TelegramClientService>(relaxed = true)
        registerAccountClients(
            registry,
            delegating,
            listOf {
                TelegramAccountRegistry.AccountHandle("default", startupService) { /* startup close */ }
            },
        )
        assertSame(startupService, delegating.current())
        val controller = TelegramAuthController(orchestrator, authState, registry, AuthWizardProperties())

        val response = controller.logout()

        assertEquals(HttpStatus.CONFLICT, response.statusCode)
        assertEquals("configured_account_active", response.body?.state)
        val msg = assertNotNull(response.body?.errorMessage)
        assertTrue(msg.contains("Telegram > Settings > Devices"))
        assertSame(startupService, delegating.current(), "Startup-configured delegate must not be reset")
    }

    @Test
    fun `login endpoints reject a startup-configured default account without touching its client`() {
        val registry = TelegramAccountRegistry(artifactOwnership)
        val startupService = mockk<TelegramClientService>(relaxed = true)
        val startupClosed = AtomicBoolean()
        registerAccountClients(
            registry,
            delegating,
            listOf {
                TelegramAccountRegistry.AccountHandle("default", startupService) { startupClosed.set(true) }
            },
        )
        orchestrator.clientBuilder = { _, _, _, _ -> builtClient() }
        val controller = TelegramAuthController(orchestrator, authState, registry, AuthWizardProperties())

        val refusals = listOf(
            controller.submitCredentials(CredentialsRequest(123, "test-hash")),
            controller.requestQr(),
        )

        assertSame(startupService, delegating.current(), "Startup-configured delegate must not be reset")
        assertFalse(startupClosed.get())
        assertFalse(credentials.hasCredentials())
        refusals.forEach { response ->
            assertEquals(HttpStatus.CONFLICT, response.statusCode)
            assertEquals("configured_account_active", response.body?.state)
            val message = assertNotNull(response.body?.errorMessage)
            assertTrue(message.contains("telegram-mcp auth --account default"))
            assertFalse(message.contains("log out"), "Login refusal must not reuse the logout wording")
        }

        // Nothing is ever pending here for a startup-configured account, so these already refuse on their own.
        listOf(
            controller.submitCode(SubmitCodeRequest("12345")),
            controller.submitPassword(SubmitPasswordRequest("test-password")),
            controller.resendCode(),
        ).forEach { assertEquals(HttpStatus.CONFLICT, it.statusCode) }
        assertSame(startupService, delegating.current())
        assertTrue(authState.getState() is AuthState.Idle)
    }

    @Test
    fun `credentials still start a login for an interactive default account and for the wizard`() {
        orchestrator.clientBuilder = { _, _, _, _ -> builtClient() }
        val wizard = AuthWizardProperties(enabled = true, accountLabel = "work")
        val wizardRegistry = AuthWizardRuntimeConfig()
            .authWizardAccountRegistry(delegating, wizard, orchestrator, artifactOwnership)

        listOf(
            authController(),
            TelegramAuthController(orchestrator, authState, wizardRegistry, wizard),
        ).forEachIndexed { index, controller ->
            val request = CredentialsRequest(123 + index, "test-hash")
            assertEquals(HttpStatus.ACCEPTED, controller.submitCredentials(request).statusCode)
            assertEquals(request.apiId, credentials.get()?.apiId)
            assertEquals(HttpStatus.OK, controller.requestQr().statusCode)
        }
    }

    @Test
    fun `Spring context close aborts a pending HTTP logout before graceful HTTP draining blocks shutdown`() {
        orchestrator.logoutTimeout = Duration.ofSeconds(30)
        val authorization = authorizationHandler()
        val built = builtClient()
        val logOutDispatched = CountDownLatch(1)
        val factoryClosed = CountDownLatch(1)
        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } answers {
            logOutDispatched.countDown()
            CompletableFuture<TdApi.Ok>()
        }
        every { built.factory.close() } answers { factoryClosed.countDown() }

        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        val controller = authController()

        val httpFinished = CountDownLatch(1)
        val httpCaller = Executors.newSingleThreadExecutor()
        val context = AnnotationConfigApplicationContext()
        try {
            // Register the real orchestrator and a SmartLifecycle mirroring Spring Boot's
            // WebServerGracefulShutdownLifecycle (which drains active HTTP requests before @PreDestroy).
            context.registerBean(
                "telegramAuthOrchestrator",
                TelegramAuthOrchestrator::class.java,
                java.util.function.Supplier { orchestrator },
            )
            context.registerBean(
                "gracefulHttpDrain",
                SmartLifecycle::class.java,
                java.util.function.Supplier {
                    object : SmartLifecycle {
                        @Volatile private var running = false
                        override fun start() { running = true }
                        override fun stop() {
                            httpFinished.await(6, TimeUnit.SECONDS)
                            running = false
                        }
                        override fun isRunning(): Boolean = running
                    }
                },
            )
            context.refresh()

            val responseFuture = httpCaller.submit<org.springframework.http.ResponseEntity<AuthStateDto>> {
                try {
                    controller.logout()
                } finally {
                    httpFinished.countDown()
                }
            }
            assertTrue(logOutDispatched.await(3, TimeUnit.SECONDS))

            val startNanos = System.nanoTime()
            context.close()
            val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

            assertTrue(closeMs < 3000, "Spring context close blocked for ${closeMs}ms during pending HTTP logout")
            val response = responseFuture.get(2, TimeUnit.SECONDS)
            assertEquals(HttpStatus.BAD_GATEWAY, response.statusCode)
            assertEquals("logoutFailed", response.body?.state)
            assertTrue(authState.getState() is AuthState.LogoutFailed)
            assertTrue(factoryClosed.await(2, TimeUnit.SECONDS))
        } finally {
            httpFinished.countDown()
            httpCaller.shutdownNow()
            runCatching { if (context.isActive) context.close() }
        }
    }

    @Test
    fun `retried logout while an obsolete build is still running preserves LogoutFailed instead of resetting to idle`() {
        val buildStarted = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        val built = builtClient()
        val factoryClosed = CountDownLatch(1)
        every { built.factory.close() } answers { factoryClosed.countDown() }

        orchestrator.clientBuilder = { _, _, phone, gen ->
            val builder = mockk<SimpleTelegramClientBuilder>(relaxed = true)
            val handlerSlot = slot<GenericUpdateHandler<TdApi.UpdateAuthorizationState>>()
            every { builder.addUpdateHandler(TdApi.UpdateAuthorizationState::class.java, capture(handlerSlot)) } returns Unit
            orchestrator.configureBuilder(builder, built.sendTracker, phone, gen)
            // TDLib delivers Ready before builder.build() returns (before acceptBuiltClient publishes currentClient).
            handlerSlot.captured.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
            buildStarted.countDown()
            assertTrue(releaseBuild.await(5, TimeUnit.SECONDS))
            built
        }

        val controller = authController()
        orchestrator.initAuth(123, "test-hash", null)
        assertTrue(buildStarted.await(3, TimeUnit.SECONDS))
        assertTrue(authState.getState() is AuthState.VerifyingAccount)

        val first = controller.logout()
        assertEquals(HttpStatus.BAD_GATEWAY, first.statusCode)
        assertEquals("logoutFailed", first.body?.state)
        assertTrue(authState.getState() is AuthState.LogoutFailed)

        // Retry logout while the superseded build is still blocked (activeBuilds == 1).
        val retry = controller.logout()
        assertEquals(HttpStatus.BAD_GATEWAY, retry.statusCode)
        assertEquals("logoutFailed", retry.body?.state)
        assertTrue(assertNotNull(retry.body?.errorMessage).contains("Telegram > Settings > Devices"))
        assertTrue(authState.getState() is AuthState.LogoutFailed)

        releaseBuild.countDown()
        assertTrue(factoryClosed.await(3, TimeUnit.SECONDS))
        assertTrue(authState.getState() is AuthState.LogoutFailed)
    }

    @Test
    fun `interrupted logout caller gets an explicit unconfirmed 502 response with Devices warning`() {
        orchestrator.logoutTimeout = Duration.ofSeconds(10)
        val authorization = authorizationHandler()
        val built = builtClient()
        val logOutDispatched = CountDownLatch(1)
        val logOutFuture = CompletableFuture<TdApi.Ok>()
        every { built.client.sendUnsafe(any<TdApi.LogOut>()) } answers {
            logOutDispatched.countDown()
            logOutFuture
        }
        orchestrator.acceptBuiltClient(0, built)
        authorization.onUpdate(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))

        val controller = authController()
        val responseRef = CompletableFuture<org.springframework.http.ResponseEntity<AuthStateDto>>()
        val callerThread = Thread {
            responseRef.complete(controller.logout())
        }
        callerThread.start()
        assertTrue(logOutDispatched.await(3, TimeUnit.SECONDS))
        callerThread.interrupt()

        val response = responseRef.get(2, TimeUnit.SECONDS)
        assertEquals(HttpStatus.BAD_GATEWAY, response.statusCode)
        assertEquals("logoutFailed", response.body?.state)
        assertEquals("failed", response.body?.logoutOutcome)
        val msg = assertNotNull(response.body?.errorMessage)
        assertTrue(msg.contains("Telegram > Settings > Devices"))
    }

    private inline fun <reified T> assertTrueAndCast(value: Any?): T {
        assertTrue(value is T, "Expected ${T::class.simpleName} but got ${value?.javaClass?.simpleName}: $value")
        return value
    }
}

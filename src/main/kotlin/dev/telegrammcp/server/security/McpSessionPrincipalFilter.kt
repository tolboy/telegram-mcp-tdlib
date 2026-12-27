package dev.telegrammcp.server.security

import jakarta.servlet.AsyncContext
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletOutputStream
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.ServletResponseWrapper
import jakarta.servlet.WriteListener
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpServletResponseWrapper
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import java.io.IOException
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Tracks HTTP MCP session ownership, global and per-principal capacity (including
 * in-flight initialization reservations), active async/SSE streams, and coordinated
 * idle eviction. Ownership is assigned when the server issues an id, before it
 * reaches the client.
 */
class McpSessionPrincipalBinder(
    private val maxSessions: Int = MAX_SESSIONS,
    private val maxSessionsPerPrincipal: Int = minOf(MAX_SESSIONS_PER_PRINCIPAL, maxSessions),
    private val idleTimeout: Duration = IDLE_TIMEOUT,
    private val nanoTime: () -> Long = System::nanoTime,
    private val onSessionExpired: (String) -> Boolean = { true },
    private val onSessionActive: (String) -> Unit = {},
    val probeTimeout: Duration = DEFAULT_PROBE_TIMEOUT,
    private val maxInFlightProbes: Int = MAX_IN_FLIGHT_PROBES,
    private val maxInFlightProbesPerPrincipal: Int = minOf(MAX_IN_FLIGHT_PROBES_PER_PRINCIPAL, maxInFlightProbes),
    private val defaultProbeDispatcher: ((Runnable) -> Unit)? = null,
) {
    /** Outcome of a single SSE liveness probe. */
    enum class ProbeResult { ALIVE, DEAD, BUSY }

    private data class Owner(
        val principal: String,
        var touched: Long,
        var activeRequests: Int = 0,
        val streams: LinkedHashSet<StreamHandle> = LinkedHashSet(),
        var expiring: Boolean = false,
        var hadStalledStream: Boolean = false,
    )

    class StreamHandle internal constructor(
        internal val sessionId: String,
        internal val probe: (() -> ProbeResult)? = null,
        internal val onStalled: (() -> Unit)? = null,
        internal val onDead: (() -> Unit)? = null,
    ) {
        internal var lastProbeTime: Long? = null
        internal var lastProbeAttempt: Long = Long.MIN_VALUE
        internal var probing: Boolean = false
        internal var probeStartedAt: Long = 0L
        internal var timedOut: Boolean = false
    }

    class Reservation internal constructor(
        private val binder: McpSessionPrincipalBinder,
        val principal: String,
    ) : AutoCloseable {
        internal var active = true
        internal var boundSessionId: String? = null

        fun bind(sessionId: String) {
            binder.bindFromReservation(this, sessionId)
        }

        override fun close() {
            binder.closeReservation(this)
        }
    }

    private val owners = HashMap<String, Owner>()
    private val principalSessions = HashMap<String, Int>()
    private val principalReservations = HashMap<String, Int>()
    private val principalInFlightProbes = HashMap<String, Int>()
    private var totalReservations = 0
    private var inFlightProbes = 0
    private var inFlightEvictions = 0
    private var probePrincipalCursor = 0
    private val idleTimeoutNanos: Long
    internal val probeTimeoutNanos: Long

    init {
        require(maxSessions > 0) { "maxSessions must be positive" }
        require(maxSessionsPerPrincipal in 1..maxSessions) {
            "maxSessionsPerPrincipal must be in 1..maxSessions"
        }
        require(!idleTimeout.isNegative && !idleTimeout.isZero) { "idleTimeout must be positive" }
        require(!probeTimeout.isNegative && !probeTimeout.isZero) { "probeTimeout must be positive" }
        require(maxInFlightProbes > 0) { "maxInFlightProbes must be positive" }
        require(maxInFlightProbesPerPrincipal in 1..maxInFlightProbes) {
            "maxInFlightProbesPerPrincipal must be in 1..maxInFlightProbes"
        }
        idleTimeoutNanos = idleTimeout.toNanos()
        probeTimeoutNanos = probeTimeout.toNanos()
    }

    fun reserve(principal: String): Reservation? {
        require(principal.isNotBlank()) { "principal must not be blank" }
        synchronized(this) {
            tryReserveLocked(principal)?.let { return it }
        }
        val needGlobal = synchronized(this) { owners.size + totalReservations >= maxSessions }
        // Never perform SSE socket probes on an HTTP request thread during reserve().
        reclaimIdleSessions(
            principalFilter = if (needGlobal) null else principal,
            probeStreams = false,
            probeDispatcher = null,
        )
        return synchronized(this) { tryReserveLocked(principal) }
    }

    private fun tryReserveLocked(principal: String): Reservation? {
        val owned = principalSessions[principal] ?: 0
        val reserved = principalReservations[principal] ?: 0
        if (owned + reserved >= maxSessionsPerPrincipal) return null
        if (owners.size + totalReservations >= maxSessions) return null
        principalReservations[principal] = reserved + 1
        totalReservations++
        return Reservation(this, principal)
    }

    @Synchronized
    internal fun bindFromReservation(reservation: Reservation, sessionId: String) {
        check(sessionId.isNotBlank() && sessionId.length <= MAX_ID_LENGTH) { "Invalid MCP session id" }
        val principal = reservation.principal
        if (reservation.boundSessionId != null) {
            check(reservation.boundSessionId == sessionId) { "Multiple MCP session ids issued in one request" }
            return
        }
        check(reservation.active) { "MCP session reservation is no longer active" }
        val existing = owners[sessionId]
        check(existing == null || existing.principal == principal) { "MCP session is bound to another client" }
        reservation.active = false
        decrementCount(principalReservations, principal)
        totalReservations--
        if (existing == null) {
            owners[sessionId] = Owner(principal, nanoTime(), activeRequests = 1)
            incrementCount(principalSessions, principal)
        } else {
            existing.touched = nanoTime()
            existing.activeRequests++
        }
        reservation.boundSessionId = sessionId
    }

    @Synchronized
    internal fun closeReservation(reservation: Reservation) {
        if (reservation.active) {
            reservation.active = false
            decrementCount(principalReservations, reservation.principal)
            totalReservations--
        }
        reservation.boundSessionId?.let { sessionId ->
            reservation.boundSessionId = null
            endRequestLocked(sessionId)
        }
    }

    fun decide(sessionId: String, principal: String?): String? =
        evaluateSession(sessionId, principal, trackRequest = false)

    fun beginRequest(sessionId: String, principal: String?): String? =
        evaluateSession(sessionId, principal, trackRequest = true)

    private fun evaluateSession(sessionId: String, principal: String?, trackRequest: Boolean): String? {
        if (sessionId.isBlank() || sessionId.length > MAX_ID_LENGTH) return "Invalid MCP session id"
        val needsEviction = synchronized(this) {
            val owner = owners[sessionId] ?: return "Unknown MCP session"
            if (!owner.expiring && owner.activeRequests == 0 && owner.streams.isEmpty() &&
                nanoTime() - owner.touched >= idleTimeoutNanos
            ) {
                owner.expiring = true
                true
            } else {
                if (owner.principal != principal) return "MCP session is bound to another client"
                if (owner.expiring) return "Unknown MCP session"
                owner.touched = nanoTime()
                if (trackRequest) owner.activeRequests++
                return null
            }
        }
        if (needsEviction) completeEviction(sessionId)
        return synchronized(this) {
            val owner = owners[sessionId] ?: return "Unknown MCP session"
            if (owner.principal != principal) return "MCP session is bound to another client"
            if (owner.expiring) return "Unknown MCP session"
            owner.touched = nanoTime()
            if (trackRequest) owner.activeRequests++
            null
        }
    }

    @Synchronized
    fun endRequest(sessionId: String) = endRequestLocked(sessionId)

    private fun endRequestLocked(sessionId: String) {
        val owner = owners[sessionId] ?: return
        if (owner.activeRequests > 0) owner.activeRequests--
        owner.touched = nanoTime()
    }

    @Synchronized
    fun streamOpened(sessionId: String, probe: (() -> Boolean)? = null): StreamHandle? =
        streamOpenedWithResult(
            sessionId = sessionId,
            probe = probe?.let { p -> { if (p()) ProbeResult.ALIVE else ProbeResult.DEAD } },
        )

    @Synchronized
    internal fun streamOpenedWithResult(
        sessionId: String,
        probe: (() -> ProbeResult)? = null,
        onStalled: (() -> Unit)? = null,
        onDead: (() -> Unit)? = null,
    ): StreamHandle? {
        val owner = owners[sessionId] ?: return null
        val handle = StreamHandle(sessionId, probe, onStalled, onDead)
        owner.streams += handle
        owner.touched = nanoTime()
        return handle
    }

    @Synchronized
    fun streamClosed(handle: StreamHandle?, refreshTouch: Boolean = true) {
        if (handle == null) return
        val owner = owners[handle.sessionId] ?: return
        if (owner.streams.remove(handle) && refreshTouch) {
            owner.touched = nanoTime()
        }
    }

    @Synchronized
    fun forget(sessionId: String, principal: String) {
        val owner = owners[sessionId] ?: return
        if (owner.principal == principal) removeOwnerLocked(sessionId, owner)
    }

    @Synchronized
    fun hasSession(sessionId: String): Boolean = sessionId in owners

    /**
     * Evicts an SDK session that was never bound to any owner (for example after a
     * failed initialize or response-write abort before the session header was sent).
     */
    fun evictOrphanSession(sessionId: String): Boolean {
        val owned = synchronized(this) { sessionId in owners }
        if (owned) return false
        return try {
            onSessionExpired(sessionId)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Reclaims streamless sessions that have exceeded [idleTimeout], invoking
     * [onSessionExpired] outside the lock so ownership and SDK state stay consistent
     * without blocking unrelated requests or risking stream-close deadlocks.
     *
     * When [probeStreams] is true, probes open SSE streams outside the lock using
     * their heartbeat probe so dead or stalled client sockets are detected even when
     * the servlet container does not poll async sockets for read readiness. When a
     * [probeDispatcher] is provided, probes are dispatched asynchronously under strict
     * global and per-principal concurrency caps with fair round-robin scheduling across
     * principals, so a stalled client can never delay idle eviction or probing for
     * other sessions (for the same or another principal).
     */
    fun reclaimIdleSessions(
        principalFilter: String? = null,
        probeStreams: Boolean = true,
        probeDispatcher: ((Runnable) -> Unit)? = defaultProbeDispatcher,
    ): Int {
        val now = nanoTime()
        val stalledCallbacks = ArrayList<() -> Unit>()
        val confirmedActiveSessionIds = LinkedHashSet<String>()
        val syncProbeBatch = ArrayList<StreamHandle>()
        val asyncProbeBatch = ArrayList<Pair<String, StreamHandle>>()

        synchronized(this) {
            // 1. Watchdog: time out any probe stuck past probeTimeout without refreshing `touched`.
            //    Keep its inFlightProbes slot held until the probe worker exits its finally block
            //    so actual live threads/tasks stay strictly bounded.
            for ((sessionId, owner) in owners) {
                if (owner.expiring) continue
                if (principalFilter != null && owner.principal != principalFilter) continue
                val iter = owner.streams.iterator()
                while (iter.hasNext()) {
                    val handle = iter.next()
                    if (handle.probing && !handle.timedOut && (now - handle.probeStartedAt) >= probeTimeoutNanos) {
                        handle.timedOut = true
                        iter.remove()
                        owner.hadStalledStream = true
                        handle.onStalled?.let(stalledCallbacks::add)
                    } else if ((!probeStreams || handle.probe == null) && principalFilter == null && owner.activeRequests == 0) {
                        confirmedActiveSessionIds.add(sessionId)
                    }
                }
            }

            // 2. Select streams to probe.
            if (probeStreams) {
                if (probeDispatcher == null) {
                    for ((_, owner) in owners) {
                        if (owner.expiring || owner.activeRequests > 0) continue
                        if (principalFilter != null && owner.principal != principalFilter) continue
                        for (handle in owner.streams) {
                            if (handle.probe != null && !handle.probing && !handle.timedOut) {
                                handle.probing = true
                                handle.probeStartedAt = now
                                handle.lastProbeAttempt = now
                                syncProbeBatch.add(handle)
                            }
                        }
                    }
                } else {
                    selectFairAsyncProbesLocked(now, principalFilter, asyncProbeBatch)
                }
            }
        }

        // Notify stalled streams outside the lock (lock-free markClosed + disable refreshTouch).
        for (callback in stalledCallbacks) {
            runCatching(callback)
        }

        // Synchronous probe path (used in deterministic unit tests when no dispatcher is configured).
        for (handle in syncProbeBatch) {
            val probeTime = nanoTime()
            val result = try {
                handle.probe!!.invoke()
            } catch (_: Exception) {
                ProbeResult.DEAD
            }
            var callOnDead = false
            synchronized(this) {
                handle.probing = false
                if (!handle.timedOut) {
                    val owner = owners[handle.sessionId]
                    if (owner != null && handle in owner.streams) {
                        when (result) {
                            ProbeResult.ALIVE -> {
                                val previous = handle.lastProbeTime
                                if (previous != null && (previous - owner.touched) > 0L) {
                                    owner.touched = previous
                                }
                                handle.lastProbeTime = probeTime
                                if (principalFilter == null) confirmedActiveSessionIds.add(handle.sessionId)
                            }
                            ProbeResult.DEAD -> {
                                owner.streams.remove(handle)
                                owner.hadStalledStream = true
                                callOnDead = true
                            }
                            ProbeResult.BUSY -> {
                                // Brief app write in progress; retry on next sweep.
                            }
                        }
                    }
                } else {
                    callOnDead = true
                }
            }
            if (callOnDead) handle.onDead?.let { runCatching(it) }
        }

        // Bounded asynchronous probe dispatch: never blocks the reaper thread.
        if (probeDispatcher != null) {
            val notifyActive = principalFilter == null
            for ((principal, handle) in asyncProbeBatch) {
                try {
                    probeDispatcher.invoke(Runnable { runAsyncProbe(principal, handle, notifyActive) })
                } catch (_: Exception) {
                    synchronized(this) {
                        handle.probing = false
                        inFlightProbes--
                        decrementCount(principalInFlightProbes, principal)
                    }
                }
            }
        }

        for (sessionId in confirmedActiveSessionIds) {
            runCatching { onSessionActive(sessionId) }
        }

        // 3. Collect streamless expired sessions. Sessions that previously had a stalled stream
        //    are evicted asynchronously when a dispatcher is available so a stalled Spring transport
        //    lock can never delay eviction of unrelated sessions on the reaper thread.
        val syncCandidates = ArrayList<String>()
        val asyncCandidates = ArrayList<String>()
        synchronized(this) {
            val evictNow = nanoTime()
            for ((sessionId, owner) in owners) {
                if (owner.expiring || owner.activeRequests > 0 || owner.streams.isNotEmpty()) continue
                if (principalFilter != null && owner.principal != principalFilter) continue
                if (evictNow - owner.touched >= idleTimeoutNanos) {
                    if (owner.hadStalledStream && probeDispatcher != null) {
                        if (inFlightEvictions < MAX_IN_FLIGHT_EVICTIONS) {
                            owner.expiring = true
                            inFlightEvictions++
                            asyncCandidates.add(sessionId)
                        }
                    } else {
                        owner.expiring = true
                        syncCandidates.add(sessionId)
                    }
                }
            }
        }

        var evicted = 0
        for (sessionId in syncCandidates) {
            if (completeEviction(sessionId)) evicted++
        }
        if (probeDispatcher != null) {
            for (sessionId in asyncCandidates) {
                try {
                    probeDispatcher.invoke(Runnable {
                        try {
                            completeEviction(sessionId)
                        } finally {
                            synchronized(this) { inFlightEvictions-- }
                        }
                    })
                } catch (_: Exception) {
                    synchronized(this) {
                        inFlightEvictions--
                        owners[sessionId]?.expiring = false
                    }
                }
            }
        }
        return evicted
    }

    private fun selectFairAsyncProbesLocked(
        now: Long,
        principalFilter: String?,
        out: MutableList<Pair<String, StreamHandle>>,
    ) {
        if (inFlightProbes >= maxInFlightProbes) return
        val byPrincipal = LinkedHashMap<String, ArrayDeque<StreamHandle>>()
        for ((_, owner) in owners) {
            if (owner.expiring || owner.activeRequests > 0) continue
            if (principalFilter != null && owner.principal != principalFilter) continue
            if ((principalInFlightProbes[owner.principal] ?: 0) >= maxInFlightProbesPerPrincipal) continue
            for (handle in owner.streams) {
                if (handle.probe != null && !handle.probing && !handle.timedOut) {
                    byPrincipal.getOrPut(owner.principal) { ArrayDeque() }.addLast(handle)
                }
            }
        }
        if (byPrincipal.isEmpty()) return
        val principals = ArrayList(byPrincipal.keys)
        for (queue in byPrincipal.values) {
            if (queue.size > 1) {
                val sorted = queue.sortedBy { it.lastProbeAttempt }
                queue.clear()
                sorted.forEach(queue::addLast)
            }
        }
        val startOffset = Math.floorMod(probePrincipalCursor, principals.size)
        var progressed = true
        while (progressed && inFlightProbes < maxInFlightProbes) {
            progressed = false
            for (i in principals.indices) {
                if (inFlightProbes >= maxInFlightProbes) break
                val principal = principals[(startOffset + i) % principals.size]
                if ((principalInFlightProbes[principal] ?: 0) >= maxInFlightProbesPerPrincipal) continue
                val queue = byPrincipal[principal] ?: continue
                if (queue.isEmpty()) continue
                val handle = queue.removeFirst()
                handle.probing = true
                handle.probeStartedAt = now
                handle.lastProbeAttempt = now
                inFlightProbes++
                incrementCount(principalInFlightProbes, principal)
                out.add(principal to handle)
                progressed = true
            }
        }
        probePrincipalCursor = (startOffset + 1) % principals.size
    }

    private fun runAsyncProbe(principal: String, handle: StreamHandle, notifyActive: Boolean) {
        val probeTime = nanoTime()
        val result = try {
            handle.probe!!.invoke()
        } catch (_: Exception) {
            ProbeResult.DEAD
        }
        var callOnDead = false
        var callOnActive = false
        try {
            synchronized(this) {
                handle.probing = false
                if (!handle.timedOut) {
                    val owner = owners[handle.sessionId]
                    if (owner != null && handle in owner.streams) {
                        when (result) {
                            ProbeResult.ALIVE -> {
                                // The first write after a client TCP FIN can succeed locally
                                // while eliciting RST; only advance `touched` to the prior
                                // probe time once this subsequent probe also succeeds.
                                val previous = handle.lastProbeTime
                                if (previous != null && (previous - owner.touched) > 0L) {
                                    owner.touched = previous
                                }
                                handle.lastProbeTime = probeTime
                                if (notifyActive) callOnActive = true
                            }
                            ProbeResult.DEAD -> {
                                // Dead or stalled stream detected: drop without refreshing the idle clock.
                                owner.streams.remove(handle)
                                owner.hadStalledStream = true
                                callOnDead = true
                            }
                            ProbeResult.BUSY -> {
                                // Brief app SSE write in progress; retry on next sweep.
                            }
                        }
                    }
                } else {
                    // Watchdog already removed the handle; complete the async stream now that
                    // the blocked probe write has returned.
                    callOnDead = true
                }
            }
        } finally {
            synchronized(this) {
                inFlightProbes--
                decrementCount(principalInFlightProbes, principal)
            }
        }
        if (callOnDead) handle.onDead?.let { runCatching(it) }
        if (callOnActive) runCatching { onSessionActive(handle.sessionId) }
    }

    @Synchronized
    fun sessionCount(): Int = owners.size

    @Synchronized
    fun sessionCount(principal: String): Int = principalSessions[principal] ?: 0

    @Synchronized
    fun reservationCount(): Int = totalReservations

    @Synchronized
    internal fun inFlightProbeCount(): Int = inFlightProbes

    @Synchronized
    internal fun inFlightProbeCount(principal: String): Int = principalInFlightProbes[principal] ?: 0

    private fun completeEviction(sessionId: String): Boolean {
        val released = try {
            onSessionExpired(sessionId)
        } catch (_: Exception) {
            false
        }
        return synchronized(this) {
            val current = owners[sessionId]
            if (released) {
                if (current != null) {
                    removeOwnerLocked(sessionId, current)
                    true
                } else {
                    false
                }
            } else {
                if (current != null) current.expiring = false
                false
            }
        }
    }

    private fun removeOwnerLocked(sessionId: String, owner: Owner) {
        if (owners.remove(sessionId, owner)) {
            decrementCount(principalSessions, owner.principal)
        }
    }

    private fun incrementCount(counts: MutableMap<String, Int>, key: String) {
        counts[key] = (counts[key] ?: 0) + 1
    }

    private fun decrementCount(counts: MutableMap<String, Int>, key: String) {
        val next = (counts[key] ?: 0) - 1
        if (next <= 0) counts.remove(key) else counts[key] = next
    }

    companion object {
        private const val MAX_ID_LENGTH = 128
        const val MAX_SESSIONS = 4_096
        const val MAX_SESSIONS_PER_PRINCIPAL = 256
        val IDLE_TIMEOUT: Duration = Duration.ofMinutes(30)
        val DEFAULT_PROBE_TIMEOUT: Duration = Duration.ofSeconds(5)
        const val MAX_IN_FLIGHT_PROBES = 64
        const val MAX_IN_FLIGHT_PROBES_PER_PRINCIPAL = 8
        const val MAX_IN_FLIGHT_EVICTIONS = 32
        const val HEADER = "Mcp-Session-Id"
    }
}

class McpSessionPrincipalFilter(
    private val binder: McpSessionPrincipalBinder = McpSessionPrincipalBinder(),
) : OncePerRequestFilter() {
    override fun shouldNotFilter(request: HttpServletRequest): Boolean {
        val path = request.requestURI.removePrefix(request.contextPath.orEmpty())
        return path != "/mcp" && !path.startsWith("/mcp/")
    }

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        val authentication = SecurityContextHolder.getContext().authentication
        val principal = authentication?.name?.takeIf {
            authentication.isAuthenticated && authentication !is AnonymousAuthenticationToken && it.isNotBlank()
        }
        if (principal == null) {
            response.status = HttpServletResponse.SC_UNAUTHORIZED
            return
        }
        val session = request.getHeader(McpSessionPrincipalBinder.HEADER)
        if (session != null) {
            val rejection = binder.beginRequest(session, principal)
            if (rejection != null) {
                // sendError would dispatch to /error, whose deny-all policy
                // would mask the required unknown-session 404 with a 403.
                response.status = if (rejection == "Unknown MCP session") {
                    HttpServletResponse.SC_NOT_FOUND
                } else {
                    HttpServletResponse.SC_FORBIDDEN
                }
                return
            }
            try {
                val sseResponse = if (request.method.equals("GET", ignoreCase = true)) {
                    LockingSseResponse(response, binder.probeTimeoutNanos)
                } else {
                    null
                }
                val trackedRequest = AsyncTrackingRequest(request, binder, session, sseResponse)
                filterChain.doFilter(trackedRequest, sseResponse ?: response)
                // A rejected or failed DELETE must leave the live session protected.
                if ((request.method.equals("DELETE", true) && response.status in 200..299) || response.status == 404) {
                    binder.forget(session, principal)
                }
            } finally {
                binder.endRequest(session)
            }
            return
        }
        val reservation = binder.reserve(principal)
        if (reservation == null) {
            response.status = HttpServletResponse.SC_SERVICE_UNAVAILABLE
            return
        }
        reservation.use {
            try {
                filterChain.doFilter(request, object : HttpServletResponseWrapper(response) {
                    override fun setHeader(name: String, value: String?) {
                        if (name.equals(McpSessionPrincipalBinder.HEADER, true) && value != null) {
                            reservation.bind(value)
                        }
                        super.setHeader(name, value)
                    }
                    override fun addHeader(name: String, value: String?) {
                        if (name.equals(McpSessionPrincipalBinder.HEADER, true) && value != null) {
                            reservation.bind(value)
                        }
                        super.addHeader(name, value)
                    }
                })
            } finally {
                if (reservation.boundSessionId == null) {
                    val orphanId = request.getAttribute(STARTED_SESSION_ATTR) as? String
                    if (orphanId != null) {
                        binder.evictOrphanSession(orphanId)
                    }
                }
            }
        }
    }

    /** Tracks async/SSE stream lifetime from the moment the container enters async mode. */
    private class AsyncTrackingRequest(
        request: HttpServletRequest,
        private val binder: McpSessionPrincipalBinder,
        private val sessionId: String,
        private val sseResponse: LockingSseResponse?,
    ) : HttpServletRequestWrapper(request) {
        private val tracked = AtomicBoolean(false)

        override fun startAsync(): AsyncContext = trackAsync(super.startAsync())

        override fun startAsync(servletRequest: ServletRequest, servletResponse: ServletResponse): AsyncContext =
            trackAsync(super.startAsync(servletRequest, servletResponse))

        private fun trackAsync(context: AsyncContext): AsyncContext {
            if (tracked.compareAndSet(false, true)) {
                val closed = AtomicBoolean(false)
                val asyncEnded = AtomicBoolean(false)
                val contextRef = AtomicReference<AsyncContext?>(context)
                val handleRef = AtomicReference<McpSessionPrincipalBinder.StreamHandle?>()
                val restoreWriteTimeout = sseResponse?.let {
                    tryConfigureTomcatWriteTimeout(it, binder.probeTimeout.toMillis().coerceAtLeast(1L))
                }
                val probe: (() -> McpSessionPrincipalBinder.ProbeResult)? = sseResponse?.let { sse ->
                    { sse.sendHeartbeat() }
                }
                val onStalled: (() -> Unit)? = sseResponse?.let { sse ->
                    {
                        // Mark broken without locking and prevent AsyncListener from
                        // refreshing `touched`. Do not call context.complete() concurrently
                        // while a blocking container write is still running; onDead completes
                        // the context once the write exits.
                        sse.markClosed()
                        closed.set(true)
                    }
                }
                val onDead: (() -> Unit)? = sseResponse?.let { sse ->
                    {
                        sse.markClosed()
                        closed.set(true)
                        if (asyncEnded.compareAndSet(false, true)) {
                            contextRef.getAndSet(null)?.let { ctx -> runCatching { ctx.complete() } }
                        }
                    }
                }
                val listener = object : AsyncListener {
                    private fun release(refreshTouch: Boolean) {
                        asyncEnded.set(true)
                        contextRef.set(null)
                        val wasBroken = sseResponse?.isBroken() == true
                        sseResponse?.markClosed()
                        if (refreshTouch && !wasBroken) {
                            restoreWriteTimeout?.invoke()
                        }
                        if (closed.compareAndSet(false, true)) {
                            binder.streamClosed(handleRef.get(), refreshTouch = refreshTouch && !wasBroken)
                        }
                    }
                    override fun onComplete(event: AsyncEvent) = release(refreshTouch = true)
                    override fun onTimeout(event: AsyncEvent) = release(refreshTouch = false)
                    override fun onError(event: AsyncEvent) = release(refreshTouch = false)
                    override fun onStartAsync(event: AsyncEvent) {
                        event.asyncContext?.addListener(this)
                    }
                }
                val handle = binder.streamOpenedWithResult(
                    sessionId = sessionId,
                    probe = probe,
                    onStalled = onStalled,
                    onDead = onDead,
                )
                handleRef.set(handle)
                try {
                    context.addListener(listener)
                } catch (failure: Throwable) {
                    asyncEnded.set(true)
                    contextRef.set(null)
                    sseResponse?.markClosed()
                    restoreWriteTimeout?.invoke()
                    if (closed.compareAndSet(false, true)) {
                        binder.streamClosed(handle, refreshTouch = false)
                    }
                    throw failure
                }
            }
            return context
        }
    }

    /**
     * Serializes SSE writes from the MCP transport with server-side SSE comment
     * heartbeats (`: keep-alive\n\n`) so heartbeat probes never interleave with
     * JSON-RPC event frames, and bounds lock waits so request threads (`DELETE`)
     * and Spring SSE writes never hang on a stalled heartbeat.
     */
    internal class LockingSseResponse(
        response: HttpServletResponse,
        private val probeTimeoutNanos: Long = McpSessionPrincipalBinder.DEFAULT_PROBE_TIMEOUT.toNanos(),
        private val nanoTime: () -> Long = System::nanoTime,
    ) : HttpServletResponseWrapper(response) {
        private val lock = ReentrantLock()
        private var wrappedStream: LockingSseOutputStream? = null
        @Volatile private var broken = false
        @Volatile private var activeWriteStartedNanos = 0L
        @Volatile private var hasUnflushedWrite = false

        override fun getOutputStream(): ServletOutputStream {
            wrappedStream?.let { return it }
            return lock.withLock {
                wrappedStream ?: LockingSseOutputStream(
                    delegate = super.getOutputStream(),
                    lock = lock,
                    isBroken = { broken },
                    markBroken = { broken = true },
                    onWriteStart = { activeWriteStartedNanos = nanoTime() },
                    onWriteEnd = { activeWriteStartedNanos = 0L },
                    onBytesWritten = { hasUnflushedWrite = true },
                    onFlushed = { hasUnflushedWrite = false },
                ).also { wrappedStream = it }
            }
        }

        override fun flushBuffer() {
            if (broken) {
                if (hasUnflushedWrite) throw IOException("SSE stream closed")
                return
            }
            val acquired = try {
                lock.tryLock(FLUSH_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                broken = true
                if (hasUnflushedWrite) throw IOException("Interrupted while waiting for SSE stream lock", interrupted)
                return
            }
            if (!acquired) {
                broken = true
                if (hasUnflushedWrite) throw IOException("SSE stream flush stalled")
                return
            }
            try {
                if (broken) {
                    if (hasUnflushedWrite) throw IOException("SSE stream closed")
                    return
                }
                activeWriteStartedNanos = nanoTime()
                try {
                    super.flushBuffer()
                    hasUnflushedWrite = false
                } finally {
                    activeWriteStartedNanos = 0L
                }
            } catch (failure: IOException) {
                broken = true
                throw failure
            } finally {
                lock.unlock()
            }
        }

        fun isBroken(): Boolean = broken

        fun sendHeartbeat(): McpSessionPrincipalBinder.ProbeResult {
            if (broken) return McpSessionPrincipalBinder.ProbeResult.DEAD
            if (!lock.tryLock()) {
                val started = activeWriteStartedNanos
                if (started != 0L && (nanoTime() - started) >= probeTimeoutNanos) {
                    broken = true
                    return McpSessionPrincipalBinder.ProbeResult.DEAD
                }
                return McpSessionPrincipalBinder.ProbeResult.BUSY
            }
            try {
                if (broken) return McpSessionPrincipalBinder.ProbeResult.DEAD
                if (status !in 200..299) return McpSessionPrincipalBinder.ProbeResult.BUSY
                val type = contentType ?: getHeader("Content-Type")
                if (type == null || !type.startsWith("text/event-stream", ignoreCase = true)) {
                    return McpSessionPrincipalBinder.ProbeResult.BUSY
                }
                val stream = wrappedStream ?: LockingSseOutputStream(
                    delegate = super.getOutputStream(),
                    lock = lock,
                    isBroken = { broken },
                    markBroken = { broken = true },
                    onWriteStart = { activeWriteStartedNanos = nanoTime() },
                    onWriteEnd = { activeWriteStartedNanos = 0L },
                    onBytesWritten = { hasUnflushedWrite = true },
                    onFlushed = { hasUnflushedWrite = false },
                ).also { wrappedStream = it }
                if (!stream.isAtFrameBoundaryLocked()) {
                    return McpSessionPrincipalBinder.ProbeResult.BUSY
                }
                activeWriteStartedNanos = nanoTime()
                try {
                    stream.writeRawLocked(HEARTBEAT_BYTES)
                    hasUnflushedWrite = false
                } finally {
                    activeWriteStartedNanos = 0L
                }
                return McpSessionPrincipalBinder.ProbeResult.ALIVE
            } catch (_: IOException) {
                broken = true
                return McpSessionPrincipalBinder.ProbeResult.DEAD
            } catch (_: IllegalStateException) {
                broken = true
                return McpSessionPrincipalBinder.ProbeResult.DEAD
            } finally {
                lock.unlock()
            }
        }

        fun markClosed() {
            broken = true
        }
    }

    internal class LockingSseOutputStream(
        private val delegate: ServletOutputStream,
        private val lock: ReentrantLock,
        private val isBroken: () -> Boolean,
        private val markBroken: () -> Unit,
        private val onWriteStart: () -> Unit = {},
        private val onWriteEnd: () -> Unit = {},
        private val onBytesWritten: () -> Unit = {},
        private val onFlushed: () -> Unit = {},
    ) : ServletOutputStream() {
        // Track the last two bytes written under `lock` so heartbeats are only injected
        // at an SSE frame boundary (`\n\n` or `\r\n\r\n`), even if an app splits a frame
        // across multiple write() calls.
        private var prev2: Int = '\n'.code
        private var prev1: Int = '\n'.code

        override fun write(b: Int) {
            withWriteLock {
                delegate.write(b)
                recordByteLocked(b and 0xFF)
                onBytesWritten()
            }
        }

        override fun write(b: ByteArray) {
            write(b, 0, b.size)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            withWriteLock {
                delegate.write(b, off, len)
                recordBytesLocked(b, off, len)
                onBytesWritten()
            }
        }

        override fun flush() {
            if (isBroken()) return
            val acquired = try {
                lock.tryLock(FLUSH_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                markBroken()
                return
            }
            if (!acquired) {
                markBroken()
                return
            }
            try {
                if (isBroken()) return
                onWriteStart()
                try {
                    delegate.flush()
                    onFlushed()
                } finally {
                    onWriteEnd()
                }
            } catch (failure: IOException) {
                markBroken()
                throw failure
            } finally {
                lock.unlock()
            }
        }

        override fun close() {
            markBroken()
            val acquired = try {
                lock.tryLock(FLUSH_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            if (!acquired) return
            try {
                delegate.close()
            } finally {
                lock.unlock()
            }
        }

        override fun isReady(): Boolean = !isBroken() && delegate.isReady

        override fun setWriteListener(writeListener: WriteListener?) {
            delegate.setWriteListener(writeListener)
        }

        internal fun isAtFrameBoundaryLocked(): Boolean =
            prev1 == '\n'.code && (prev2 == '\n'.code || prev2 == '\r'.code)

        internal fun writeRawLocked(bytes: ByteArray) {
            delegate.write(bytes)
            delegate.flush()
            recordBytesLocked(bytes, 0, bytes.size)
        }

        private inline fun withWriteLock(block: () -> Unit) {
            if (isBroken()) throw IOException("SSE stream closed")
            val acquired = try {
                lock.tryLock(WRITE_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                markBroken()
                throw IOException("Interrupted while waiting for SSE stream lock", interrupted)
            }
            if (!acquired) {
                markBroken()
                throw IOException("SSE stream write stalled")
            }
            try {
                if (isBroken()) throw IOException("SSE stream closed")
                onWriteStart()
                try {
                    block()
                } finally {
                    onWriteEnd()
                }
            } catch (failure: IOException) {
                markBroken()
                throw failure
            } finally {
                lock.unlock()
            }
        }

        private fun recordByteLocked(byteValue: Int) {
            prev2 = prev1
            prev1 = byteValue
        }

        private fun recordBytesLocked(bytes: ByteArray, off: Int, len: Int) {
            if (len == 1) {
                recordByteLocked(bytes[off].toInt() and 0xFF)
            } else if (len >= 2) {
                prev2 = bytes[off + len - 2].toInt() and 0xFF
                prev1 = bytes[off + len - 1].toInt() and 0xFF
            }
        }
    }

    companion object {
        internal const val STARTED_SESSION_ATTR = "dev.telegrammcp.mcp.startedSessionId"
        internal const val WRITE_LOCK_TIMEOUT_MS = 250L
        internal const val FLUSH_LOCK_TIMEOUT_MS = 50L
        private val HEARTBEAT_BYTES = ": keep-alive\n\n".toByteArray(Charsets.US_ASCII)

        /**
         * Best-effort Tomcat optimization: bounds the socket's blocking write timeout
         * for this GET SSE stream only (restored on clean async completion) so a peer
         * that stops reading times out cleanly inside Tomcat's NIO write loop instead
         * of holding a blocking write and transport lock for Tomcat's 20s connector
         * default. Safe no-op on non-Tomcat containers or mocks.
         */
        private fun tryConfigureTomcatWriteTimeout(response: ServletResponse, timeoutMs: Long): (() -> Unit)? =
            runCatching {
                var current: ServletResponse = response
                var depth = 0
                while (current is ServletResponseWrapper && depth++ < 32) {
                    current = current.response
                }
                val catalinaResponse: Any = if (current.javaClass.name == "org.apache.catalina.connector.ResponseFacade") {
                    current.javaClass.getDeclaredField("response").apply { isAccessible = true }.get(current)
                        ?: return null
                } else if (current.javaClass.name == "org.apache.catalina.connector.Response") {
                    current
                } else {
                    return null
                }

                val coyoteResponse = catalinaResponse.javaClass.getMethod("getCoyoteResponse").invoke(catalinaResponse)
                    ?: return null
                val hook = coyoteResponse.javaClass.getDeclaredField("hook").apply { isAccessible = true }
                    .get(coyoteResponse) ?: return null

                var processorClass: Class<*>? = hook.javaClass
                var socketWrapperField: java.lang.reflect.Field? = null
                while (processorClass != null && socketWrapperField == null) {
                    socketWrapperField = runCatching { processorClass.getDeclaredField("socketWrapper") }.getOrNull()
                    processorClass = processorClass.superclass
                }
                val socketWrapper = socketWrapperField?.apply { isAccessible = true }?.get(hook) ?: return null
                val getWriteTimeout = socketWrapper.javaClass.getMethod("getWriteTimeout")
                val setWriteTimeout = socketWrapper.javaClass.getMethod("setWriteTimeout", Long::class.javaPrimitiveType)
                val previous = (getWriteTimeout.invoke(socketWrapper) as? Number)?.toLong() ?: return null
                if (previous > 0L && previous <= timeoutMs) return null
                setWriteTimeout.invoke(socketWrapper, timeoutMs)
                val restore: () -> Unit = { runCatching { setWriteTimeout.invoke(socketWrapper, previous) } }
                restore
            }.getOrNull()
    }
}

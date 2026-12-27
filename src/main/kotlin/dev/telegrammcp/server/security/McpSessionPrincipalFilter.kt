package dev.telegrammcp.server.security

import jakarta.servlet.AsyncContext
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletOutputStream
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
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
) {
    private data class Owner(
        val principal: String,
        var touched: Long,
        var activeRequests: Int = 0,
        val streams: LinkedHashSet<StreamHandle> = LinkedHashSet(),
        var expiring: Boolean = false,
    )

    class StreamHandle internal constructor(
        internal val sessionId: String,
        internal val probe: (() -> Boolean)? = null,
    ) {
        internal var lastProbeTime: Long? = null
        internal var probing: Boolean = false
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
    private var totalReservations = 0
    private val idleTimeoutNanos: Long

    init {
        require(maxSessions > 0) { "maxSessions must be positive" }
        require(maxSessionsPerPrincipal in 1..maxSessions) {
            "maxSessionsPerPrincipal must be in 1..maxSessions"
        }
        require(!idleTimeout.isNegative && !idleTimeout.isZero) { "idleTimeout must be positive" }
        idleTimeoutNanos = idleTimeout.toNanos()
    }

    fun reserve(principal: String): Reservation? {
        require(principal.isNotBlank()) { "principal must not be blank" }
        synchronized(this) {
            tryReserveLocked(principal)?.let { return it }
        }
        val needGlobal = synchronized(this) { owners.size + totalReservations >= maxSessions }
        // Never perform SSE socket probes on an HTTP request thread during reserve().
        reclaimIdleSessions(principalFilter = if (needGlobal) null else principal, probeStreams = false)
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
    fun streamOpened(sessionId: String, probe: (() -> Boolean)? = null): StreamHandle? {
        val owner = owners[sessionId] ?: return null
        val handle = StreamHandle(sessionId, probe)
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

    /**
     * Reclaims streamless sessions that have exceeded [idleTimeout], invoking
     * [onSessionExpired] outside the lock so ownership and SDK state stay consistent
     * without blocking unrelated requests or risking stream-close deadlocks.
     *
     * When [probeStreams] is true, probes open SSE streams outside the lock using
     * their heartbeat probe so dead client sockets (FIN or RST) are detected even
     * when the servlet container does not poll async sockets for read readiness.
     * On a full sweep ([principalFilter] == null), also invokes [onSessionActive]
     * for live streams so auxiliary state such as resource subscriptions stays fresh.
     */
    fun reclaimIdleSessions(principalFilter: String? = null, probeStreams: Boolean = true): Int {
        val probeBatch = ArrayList<StreamHandle>()
        val confirmedActiveSessionIds = LinkedHashSet<String>()
        synchronized(this) {
            for ((sessionId, owner) in owners) {
                if (owner.expiring || owner.activeRequests > 0) continue
                if (principalFilter != null && owner.principal != principalFilter) continue
                for (handle in owner.streams) {
                    if (probeStreams && handle.probe != null) {
                        if (!handle.probing) {
                            handle.probing = true
                            probeBatch.add(handle)
                        }
                    } else if (principalFilter == null) {
                        confirmedActiveSessionIds.add(sessionId)
                    }
                }
            }
        }

        for (handle in probeBatch) {
            val probeTime = nanoTime()
            val alive = try {
                handle.probe!!.invoke()
            } catch (_: Exception) {
                false
            }
            synchronized(this) {
                handle.probing = false
                val owner = owners[handle.sessionId]
                if (owner != null && handle in owner.streams) {
                    if (alive) {
                        // The first write after a client TCP FIN can succeed locally
                        // while eliciting RST; only advance `touched` to the prior
                        // probe time once this subsequent probe also succeeds.
                        val previous = handle.lastProbeTime
                        if (previous != null && (previous - owner.touched) > 0L) {
                            owner.touched = previous
                        }
                        handle.lastProbeTime = probeTime
                        if (principalFilter == null) confirmedActiveSessionIds.add(handle.sessionId)
                    } else {
                        // Dead stream detected: drop without refreshing the idle clock.
                        owner.streams.remove(handle)
                    }
                }
            }
        }

        for (sessionId in confirmedActiveSessionIds) {
            runCatching { onSessionActive(sessionId) }
        }

        val candidates = ArrayList<String>()
        synchronized(this) {
            val now = nanoTime()
            for ((sessionId, owner) in owners) {
                if (owner.expiring || owner.activeRequests > 0 || owner.streams.isNotEmpty()) continue
                if (principalFilter != null && owner.principal != principalFilter) continue
                if (now - owner.touched >= idleTimeoutNanos) {
                    owner.expiring = true
                    candidates.add(sessionId)
                }
            }
        }

        var evicted = 0
        for (sessionId in candidates) {
            if (completeEviction(sessionId)) evicted++
        }
        return evicted
    }

    @Synchronized
    fun sessionCount(): Int = owners.size

    @Synchronized
    fun sessionCount(principal: String): Int = principalSessions[principal] ?: 0

    @Synchronized
    fun reservationCount(): Int = totalReservations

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
                    LockingSseResponse(response)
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
                val handleRef = AtomicReference<McpSessionPrincipalBinder.StreamHandle?>()
                val probe: (() -> Boolean)? = sseResponse?.let { sse ->
                    {
                        val alive = sse.sendHeartbeat()
                        if (!alive) {
                            // Prevent AsyncListener.onComplete from refreshing the idle clock
                            // for a peer that already disconnected.
                            closed.set(true)
                            runCatching { context.complete() }
                        }
                        alive
                    }
                }
                val listener = object : AsyncListener {
                    private fun release(refreshTouch: Boolean) {
                        sseResponse?.markClosed()
                        if (closed.compareAndSet(false, true)) {
                            binder.streamClosed(handleRef.get(), refreshTouch = refreshTouch)
                        }
                    }
                    override fun onComplete(event: AsyncEvent) = release(refreshTouch = true)
                    override fun onTimeout(event: AsyncEvent) = release(refreshTouch = false)
                    override fun onError(event: AsyncEvent) = release(refreshTouch = false)
                    override fun onStartAsync(event: AsyncEvent) {
                        event.asyncContext?.addListener(this)
                    }
                }
                val handle = binder.streamOpened(sessionId, probe)
                handleRef.set(handle)
                try {
                    context.addListener(listener)
                } catch (failure: Throwable) {
                    sseResponse?.markClosed()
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
     * JSON-RPC event frames.
     */
    private class LockingSseResponse(
        response: HttpServletResponse,
    ) : HttpServletResponseWrapper(response) {
        private val lock = ReentrantLock()
        private var wrappedStream: LockingSseOutputStream? = null
        @Volatile private var broken = false

        override fun getOutputStream(): ServletOutputStream = lock.withLock {
            wrappedStream ?: LockingSseOutputStream(super.getOutputStream(), lock) { broken }.also {
                wrappedStream = it
            }
        }

        fun sendHeartbeat(): Boolean {
            if (broken) return false
            if (status !in 200..299) return true
            val type = contentType ?: getHeader("Content-Type")
            if (type == null || !type.startsWith("text/event-stream", ignoreCase = true)) return true
            return lock.withLock {
                if (broken) return@withLock false
                try {
                    val stream = wrappedStream ?: LockingSseOutputStream(super.getOutputStream(), lock) { broken }.also {
                        wrappedStream = it
                    }
                    stream.writeRawLocked(HEARTBEAT_BYTES)
                    true
                } catch (_: IOException) {
                    broken = true
                    false
                } catch (_: IllegalStateException) {
                    broken = true
                    false
                }
            }
        }

        fun markClosed() {
            lock.withLock { broken = true }
        }
    }

    private class LockingSseOutputStream(
        private val delegate: ServletOutputStream,
        private val lock: ReentrantLock,
        private val isBroken: () -> Boolean,
    ) : ServletOutputStream() {
        override fun write(b: Int) = lock.withLock {
            if (isBroken()) throw IOException("SSE stream closed")
            delegate.write(b)
        }

        override fun write(b: ByteArray) = lock.withLock {
            if (isBroken()) throw IOException("SSE stream closed")
            delegate.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) = lock.withLock {
            if (isBroken()) throw IOException("SSE stream closed")
            delegate.write(b, off, len)
        }

        override fun flush() {
            lock.withLock {
                if (isBroken()) return
                delegate.flush()
            }
        }

        override fun close() = lock.withLock {
            delegate.close()
        }

        override fun isReady(): Boolean = !isBroken() && delegate.isReady

        override fun setWriteListener(writeListener: WriteListener?) {
            delegate.setWriteListener(writeListener)
        }

        internal fun writeRawLocked(bytes: ByteArray) {
            delegate.write(bytes)
            delegate.flush()
        }
    }

    companion object {
        private val HEARTBEAT_BYTES = ": keep-alive\n\n".toByteArray(Charsets.US_ASCII)
    }
}

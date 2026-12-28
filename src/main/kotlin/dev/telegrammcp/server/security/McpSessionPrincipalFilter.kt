package dev.telegrammcp.server.security

import jakarta.servlet.AsyncContext
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpServletResponseWrapper
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
    private val onSessionClosed: (String) -> Unit = {},
) {
    private data class Owner(
        val principal: String,
        var touched: Long,
        var activeRequests: Int = 0,
        val streams: LinkedHashSet<StreamHandle> = LinkedHashSet(),
        var expiring: Boolean = false,
        var closed: Boolean = false,
    )

    class StreamHandle internal constructor(
        internal val sessionId: String,
        internal val onRemoved: (() -> Unit)? = null,
    )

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
    private val idleTimeoutNanos: Long = idleTimeout.toNanos()

    init {
        require(maxSessions > 0) { "maxSessions must be positive" }
        require(maxSessionsPerPrincipal in 1..maxSessions) {
            "maxSessionsPerPrincipal must be in 1..maxSessions"
        }
        require(!idleTimeout.isNegative && !idleTimeout.isZero) { "idleTimeout must be positive" }
    }

    fun reserve(principal: String): Reservation? {
        require(principal.isNotBlank()) { "principal must not be blank" }
        synchronized(this) {
            tryReserveLocked(principal)?.let { return it }
        }
        val needGlobal = synchronized(this) { owners.size + totalReservations >= maxSessions }
        reclaimIdleSessions(principalFilter = if (needGlobal) null else principal)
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

    internal fun closeReservation(reservation: Reservation) {
        val closedSession = synchronized(this) {
            if (reservation.active) {
                reservation.active = false
                decrementCount(principalReservations, reservation.principal)
                totalReservations--
            }
            val sessionId = reservation.boundSessionId
            reservation.boundSessionId = null
            if (sessionId != null && endRequestLocked(sessionId)) sessionId else null
        }
        if (closedSession != null) runCatching { onSessionClosed(closedSession) }
    }

    fun decide(sessionId: String, principal: String?): String? =
        evaluateSession(sessionId, principal, trackRequest = false)

    fun beginRequest(sessionId: String, principal: String?): String? =
        evaluateSession(sessionId, principal, trackRequest = true)

    private fun evaluateSession(sessionId: String, principal: String?, trackRequest: Boolean): String? {
        if (sessionId.isBlank() || sessionId.length > MAX_ID_LENGTH) return "Invalid MCP session id"
        val needsEviction = synchronized(this) {
            val owner = owners[sessionId] ?: return "Unknown MCP session"
            if (owner.closed) return "Unknown MCP session"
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

    fun endRequest(sessionId: String) {
        val forgetAgain = synchronized(this) { endRequestLocked(sessionId) }
        if (forgetAgain) runCatching { onSessionClosed(sessionId) }
    }

    /** @return true when this was the last in-flight request on a session already closed */
    private fun endRequestLocked(sessionId: String): Boolean {
        val owner = owners[sessionId] ?: return false
        if (owner.activeRequests > 0) owner.activeRequests--
        if (!owner.closed) {
            owner.touched = nanoTime()
            return false
        }
        if (owner.activeRequests == 0 && owner.streams.isEmpty()) {
            removeOwnerLocked(sessionId, owner)
            return true
        }
        return false
    }

    @Synchronized
    fun streamOpened(sessionId: String, onRemoved: (() -> Unit)? = null): StreamHandle? {
        val owner = owners[sessionId] ?: return null
        if (owner.closed || owner.expiring) return null
        val handle = StreamHandle(sessionId, onRemoved)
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

    /**
     * Drops ownership after the transport has confirmed the session is gone.
     * Outstanding async GETs are completed outside the lock. An in-flight request
     * (a subscribe that has not recorded yet) keeps the owner marked closed until
     * it finishes, and [onSessionClosed] runs again so a late add does not stick.
     */
    fun forget(sessionId: String, principal: String) {
        val removed = synchronized(this) {
            val owner = owners[sessionId] ?: return
            if (owner.principal != principal || owner.closed) return
            owner.closed = true
            val callbacks = owner.streams.mapNotNull { it.onRemoved }
            owner.streams.clear()
            if (owner.activeRequests == 0) removeOwnerLocked(sessionId, owner)
            callbacks
        }
        removed.forEach { callback -> runCatching { callback() } }
        runCatching { onSessionClosed(sessionId) }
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
     * Reclaims streamless sessions that have exceeded [idleTimeout]. The SDK DELETE
     * runs outside the lock. Sessions with an open GET are not idle; their resource
     * subscriptions are refreshed here because an SDK keep-alive ping does not touch
     * this server's subscription registry. This sweep never writes to a socket.
     */
    fun reclaimIdleSessions(principalFilter: String? = null): Int {
        val active = ArrayList<String>()
        val expired = ArrayList<String>()
        synchronized(this) {
            val now = nanoTime()
            for ((sessionId, owner) in owners) {
                if (owner.closed || owner.expiring) continue
                if (principalFilter != null && owner.principal != principalFilter) continue
                if (owner.streams.isNotEmpty()) {
                    if (principalFilter == null) active += sessionId
                    continue
                }
                if (owner.activeRequests > 0) continue
                if (now - owner.touched >= idleTimeoutNanos) {
                    owner.expiring = true
                    expired += sessionId
                }
            }
        }
        for (sessionId in active) {
            runCatching { onSessionActive(sessionId) }
        }
        var evicted = 0
        for (sessionId in expired) {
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
    private val mcpEndpoint: String = "/mcp",
) : OncePerRequestFilter() {
    private fun normalizedPath(request: HttpServletRequest): String =
        request.requestURI.removePrefix(request.contextPath.orEmpty())

    override fun shouldNotFilter(request: HttpServletRequest): Boolean {
        val path = normalizedPath(request)
        val underDefault = path == "/mcp" || path.startsWith("/mcp/")
        val underConfigured = path == mcpEndpoint || path.startsWith("$mcpEndpoint/")
        return !underDefault && !underConfigured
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
                val trackedRequest = AsyncTrackingRequest(request, binder, session)
                filterChain.doFilter(trackedRequest, response)
                // Only a transport result that confirms the session is gone drops
                // ownership. A routing 404 (for example GET /mcp/) never sets
                // SESSION_MISSING_ATTR, so the SDK session stays protected.
                val transportMissing = request.getAttribute(SESSION_MISSING_ATTR) == true
                val ownerDelete = request.method.equals("DELETE", ignoreCase = true) &&
                    response.status in 200..299
                if (ownerDelete || (response.status == HttpServletResponse.SC_NOT_FOUND && transportMissing)) {
                    binder.forget(session, principal)
                }
            } finally {
                binder.endRequest(session)
            }
            return
        }
        // Only a sessionless POST to the MCP endpoint can initialize a session.
        // Daemon control routes (/mcp/daemon/...) and non-initializing requests
        // stay authenticated above without consuming session capacity.
        if (!request.method.equals("POST", ignoreCase = true) || normalizedPath(request) != mcpEndpoint) {
            filterChain.doFilter(request, response)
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

    /**
     * Tracks an async stream until the container completes it. If the session is
     * deleted before the transport closes the stream, the removal callback also
     * completes the async context.
     */
    private class AsyncTrackingRequest(
        request: HttpServletRequest,
        private val binder: McpSessionPrincipalBinder,
        private val sessionId: String,
    ) : HttpServletRequestWrapper(request) {
        private val tracked = AtomicBoolean(false)

        override fun startAsync(): AsyncContext = trackAsync(super.startAsync())

        override fun startAsync(servletRequest: ServletRequest, servletResponse: ServletResponse): AsyncContext =
            trackAsync(super.startAsync(servletRequest, servletResponse))

        private fun trackAsync(context: AsyncContext): AsyncContext {
            if (!tracked.compareAndSet(false, true)) return context
            val finished = AtomicBoolean(false)
            val handleRef = AtomicReference<McpSessionPrincipalBinder.StreamHandle?>()
            fun finish(refreshTouch: Boolean) {
                if (!finished.compareAndSet(false, true)) return
                binder.streamClosed(handleRef.get(), refreshTouch = refreshTouch)
            }
            val listener = object : AsyncListener {
                override fun onComplete(event: AsyncEvent) = finish(refreshTouch = true)
                override fun onTimeout(event: AsyncEvent) = finish(refreshTouch = false)
                override fun onError(event: AsyncEvent) = finish(refreshTouch = false)
                override fun onStartAsync(event: AsyncEvent) {
                    event.asyncContext?.addListener(this)
                }
            }
            try {
                context.addListener(listener)
            } catch (failure: Throwable) {
                finish(refreshTouch = false)
                throw failure
            }
            val handle = binder.streamOpened(sessionId) {
                runCatching { context.complete() }
            }
            handleRef.set(handle)
            if (handle == null) {
                finished.set(true)
                runCatching { context.complete() }
            }
            return context
        }
    }

    companion object {
        internal const val STARTED_SESSION_ATTR = "dev.telegrammcp.mcp.startedSessionId"

        /** Set only when the MCP transport itself answers 404 for this session. */
        internal const val SESSION_MISSING_ATTR = "dev.telegrammcp.mcp.sessionMissing"
    }
}

package dev.telegrammcp.server.security

import dev.telegrammcp.server.resource.ResourceSubscriptionRegistry
import dev.telegrammcp.server.resource.TelegramResourceAccess
import io.mockk.every
import io.mockk.mockk
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.web.MockAsyncContext
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpSessionPrincipalBinderTest {
    @AfterEach fun clearIdentity() = SecurityContextHolder.clearContext()

    @Test fun `only server issued sessions are bound and unknown ids do not consume capacity`() {
        val binder = McpSessionPrincipalBinder(maxSessions = 1)
        repeat(5_000) { assertEquals("Unknown MCP session", binder.decide("unknown-$it", "a")) }
        val reservation = assertNotNull(binder.reserve("a"))
        reservation.use { it.bind("issued") }
        assertNull(binder.decide("issued", "a"))
        assertEquals("MCP session is bound to another client", binder.decide("issued", "b"))
        assertNull(binder.reserve("a"))
        assertNull(binder.reserve("b"))
        binder.forget("issued", "b")
        assertNull(binder.reserve("a"))
        binder.forget("issued", "a")
        val reused = assertNotNull(binder.reserve("a"))
        reused.close()
    }

    @Test fun `per-principal limit isolates principals and counts in-flight reservations`() {
        val binder = McpSessionPrincipalBinder(maxSessions = 10, maxSessionsPerPrincipal = 2)
        val r1 = assertNotNull(binder.reserve("alice"))
        val r2 = assertNotNull(binder.reserve("alice"))
        // In-flight reservations count toward alice's limit.
        assertNull(binder.reserve("alice"))
        // Bob still has capacity.
        val bob1 = assertNotNull(binder.reserve("bob"))
        bob1.use { it.bind("bob-1") }

        // Binding r1 transfers its reservation atomically to an owned session without double-counting.
        r1.use { it.bind("alice-1") }
        assertNull(binder.reserve("alice"))

        // Releasing r2 on initialize failure immediately frees alice's second slot.
        r2.close()
        val r3 = assertNotNull(binder.reserve("alice"))
        r3.use { it.bind("alice-2") }
        assertNull(binder.reserve("alice"))
        assertEquals(2, binder.sessionCount("alice"))
        assertEquals(1, binder.sessionCount("bob"))
        assertEquals(0, binder.reservationCount())

        // Deleting one of alice's sessions frees her slot again.
        binder.forget("alice-1", "alice")
        assertNotNull(binder.reserve("alice")).close()
    }

    @Test fun `concurrent reservations never exceed per-principal or global limits`() {
        val binder = McpSessionPrincipalBinder(maxSessions = 5, maxSessionsPerPrincipal = 3)
        val pool = Executors.newFixedThreadPool(12)
        try {
            val start = CountDownLatch(1)
            val aliceTasks = (1..8).map {
                pool.submit(Callable {
                    start.await(5, TimeUnit.SECONDS)
                    binder.reserve("alice")
                })
            }
            val bobTasks = (1..4).map {
                pool.submit(Callable {
                    start.await(5, TimeUnit.SECONDS)
                    binder.reserve("bob")
                })
            }
            start.countDown()
            val aliceGranted = aliceTasks.mapNotNull { it.get(5, TimeUnit.SECONDS) }
            val bobGranted = bobTasks.mapNotNull { it.get(5, TimeUnit.SECONDS) }
            // Either principal may win the race. The global cap is 5 and each cap is 3,
            // so the only legal splits are (3, 2) and (2, 3).
            assertEquals(5, aliceGranted.size + bobGranted.size)
            assertTrue(aliceGranted.size in 2..3)
            assertTrue(bobGranted.size in 2..3)
            assertEquals(5, binder.reservationCount())
            aliceGranted.forEach { it.close() }
            bobGranted.forEach { it.close() }
            assertEquals(0, binder.reservationCount())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun `idle sessions release capacity while activity renews the owner lease`() {
        var now = 0L
        val expired = mutableListOf<String>()
        val binder = McpSessionPrincipalBinder(
            maxSessions = 1,
            idleTimeout = Duration.ofNanos(100),
            nanoTime = { now },
            onSessionExpired = { id -> expired += id; true },
        )
        assertNotNull(binder.reserve("a")).use { it.bind("issued") }
        now = 90
        assertNull(binder.decide("issued", "a"))
        now = 150
        assertNull(binder.reserve("a"))
        now = 190
        assertNotNull(binder.reserve("a")).close()
        assertEquals(listOf("issued"), expired)
        assertEquals("Unknown MCP session", binder.decide("issued", "b"))
    }

    @Test fun `failed SDK eviction keeps ownership protected and retries on later sweep`() {
        var now = 0L
        var allowEvict = false
        val binder = McpSessionPrincipalBinder(
            maxSessions = 1,
            idleTimeout = Duration.ofNanos(100),
            nanoTime = { now },
            onSessionExpired = { allowEvict },
        )
        assertNotNull(binder.reserve("a")).use { it.bind("issued") }
        now = 200
        assertEquals(0, binder.reclaimIdleSessions())
        // Session stayed in SDK, so it still occupies capacity and rejects foreign principals with 403.
        assertNull(binder.reserve("a"))
        assertEquals("MCP session is bound to another client", binder.decide("issued", "b"))
        assertEquals(1, binder.sessionCount())

        allowEvict = true
        assertEquals(1, binder.reclaimIdleSessions())
        assertEquals(0, binder.sessionCount())
        assertEquals("Unknown MCP session", binder.decide("issued", "b"))
        assertNotNull(binder.reserve("a")).close()
    }

    @Test fun `active stream prevents idle eviction and starts idle countdown when closed`() {
        var now = 0L
        val expired = mutableListOf<String>()
        val activePings = mutableListOf<String>()
        val binder = McpSessionPrincipalBinder(
            maxSessions = 2,
            maxSessionsPerPrincipal = 2,
            idleTimeout = Duration.ofNanos(100),
            nanoTime = { now },
            onSessionExpired = { id -> expired += id; true },
            onSessionActive = { id -> activePings += id },
        )
        assertNotNull(binder.reserve("a")).use { it.bind("streamed") }
        assertNotNull(binder.reserve("a")).use { it.bind("abandoned") }
        val handle = assertNotNull(binder.streamOpened("streamed"))

        now = 1_000
        assertEquals(1, binder.reclaimIdleSessions())
        assertEquals(listOf("abandoned"), expired)
        assertEquals(listOf("streamed"), activePings)
        assertNull(binder.decide("streamed", "a"))
        assertEquals("Unknown MCP session", binder.decide("abandoned", "a"))

        // Closing the stream resets the idle clock to now (1_000).
        binder.streamClosed(handle)
        now = 1_050
        assertEquals(0, binder.reclaimIdleSessions())
        now = 1_100
        assertEquals(1, binder.reclaimIdleSessions())
        assertEquals(listOf("abandoned", "streamed"), expired)
    }

    @Test fun `filter tracks servlet async SSE stream lifecycle and releases failed initialize reservations`() {
        var now = 0L
        val binder = McpSessionPrincipalBinder(
            maxSessions = 2,
            maxSessionsPerPrincipal = 1,
            idleTimeout = Duration.ofNanos(100),
            nanoTime = { now },
        )
        val filter = McpSessionPrincipalFilter(binder)

        // Failed initialize (throws) must release its reservation.
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("a")
        assertThrows<IllegalStateException> {
            filter.doFilter(MockHttpServletRequest("POST", "/mcp"), MockHttpServletResponse()) { _, _ ->
                error("downstream failure")
            }
        }
        assertEquals(0, binder.reservationCount())

        // Successful initialize binds the session.
        val initRes = MockHttpServletResponse()
        filter.doFilter(MockHttpServletRequest("POST", "/mcp"), initRes) { _, downstream ->
            (downstream as HttpServletResponse).setHeader(McpSessionPrincipalBinder.HEADER, "s1")
        }
        assertEquals(200, initRes.status)

        // GET SSE stream enters servlet async mode; session must not expire while async is open.
        val getReq = MockHttpServletRequest("GET", "/mcp").apply {
            isAsyncSupported = true
            addHeader(McpSessionPrincipalBinder.HEADER, "s1")
        }
        val getRes = MockHttpServletResponse()
        lateinit var asyncContext: MockAsyncContext
        filter.doFilter(getReq, getRes) { req, res ->
            (res as HttpServletResponse).contentType = "text/event-stream"
            asyncContext = req.startAsync(req, res) as MockAsyncContext
        }
        now = 500
        assertEquals(0, binder.reclaimIdleSessions())
        assertEquals(1, binder.sessionCount("a"))

        // Completing the async SSE stream allows idle reclamation after idleTimeout.
        asyncContext.complete()
        now = 550
        assertEquals(0, binder.reclaimIdleSessions())
        now = 600
        assertEquals(1, binder.reclaimIdleSessions())
        assertEquals(0, binder.sessionCount("a"))
    }

    @Test fun `foreign DELETE is rejected and failed owner DELETE preserves ownership`() {
        val filter = McpSessionPrincipalFilter()
        fun call(client: String, method: String, id: String? = null, downstreamStatus: Int = 200): Int {
            SecurityContextHolder.getContext().authentication = ApiKeyAuthToken(client)
            val request = MockHttpServletRequest(method, "/mcp")
            id?.let { request.addHeader(McpSessionPrincipalBinder.HEADER, it) }
            val response = MockHttpServletResponse()
            filter.doFilter(request, response) { _, downstream ->
                (downstream as HttpServletResponse).status = downstreamStatus
                if (id == null) downstream.setHeader(McpSessionPrincipalBinder.HEADER, "issued")
            }
            return response.status
        }
        assertEquals(200, call("a", "POST"))
        assertEquals(403, call("b", "DELETE", "issued"))
        assertEquals(200, call("a", "POST", "issued"))
        assertEquals(405, call("a", "DELETE", "issued", 405))
        assertEquals(403, call("b", "POST", "issued"))
        assertEquals(200, call("a", "DELETE", "issued"))
        assertEquals(404, call("b", "POST", "issued"))
    }

    @Test fun `session properties validate bounds and initialize validator rejects missing protocolVersion`() {
        val defaults = McpSessionProperties()
        assertEquals(4_096, defaults.maxSessions)
        assertEquals(0, defaults.maxPerPrincipal)
        assertEquals(256, defaults.resolvedMaxPerPrincipal)
        assertEquals(100, McpSessionProperties(maxSessions = 100).resolvedMaxPerPrincipal)
        assertEquals(4, McpSessionProperties(maxSessions = 10, maxPerPrincipal = 4).resolvedMaxPerPrincipal)
        assertEquals(Duration.ofMinutes(30), defaults.idleTimeout)
        assertEquals(Duration.ofSeconds(30), defaults.sweepInterval())
        assertEquals(Duration.ofMillis(50), McpSessionProperties(idleTimeout = Duration.ofMillis(200)).sweepInterval())

        assertThrows<IllegalArgumentException> { McpSessionProperties(maxSessions = 0) }
        assertThrows<IllegalArgumentException> { McpSessionProperties(maxSessions = 4, maxPerPrincipal = 5) }
        assertThrows<IllegalArgumentException> { McpSessionProperties(maxPerPrincipal = -1) }
        assertThrows<IllegalArgumentException> { McpSessionProperties(idleTimeout = Duration.ZERO) }
        assertThrows<IllegalArgumentException> { McpSessionProperties(idleTimeout = Duration.ofHours(25)) }

        val mapper = JsonMapper.builder().build()
        assertTrue(
            McpHttpSecurityConfiguration.isInvalidInitializeRequest(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"capabilities":{}}}""".toByteArray(),
                mapper,
            ),
        )
        assertTrue(
            McpHttpSecurityConfiguration.isInvalidInitializeRequest(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":null}}""".toByteArray(),
                mapper,
            ),
        )
        assertTrue(
            McpHttpSecurityConfiguration.isInvalidInitializeRequest(
                """{"jsonrpc":"2.0","id":1,"method":"initialize"}""".toByteArray(),
                mapper,
            ),
        )
        assertFalse(
            McpHttpSecurityConfiguration.isInvalidInitializeRequest(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{}}}""".toByteArray(),
                mapper,
            ),
        )
        assertFalse(
            McpHttpSecurityConfiguration.isInvalidInitializeRequest(
                """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""".toByteArray(),
                mapper,
            ),
        )
    }


    @Test fun `a routing 404 keeps the owner and a transport 404 drops it`() {
        val binder = McpSessionPrincipalBinder()
        val filter = McpSessionPrincipalFilter(binder)
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("alice")
        filter.doFilter(MockHttpServletRequest("POST", "/mcp"), MockHttpServletResponse()) { _, downstream ->
            (downstream as HttpServletResponse).setHeader(McpSessionPrincipalBinder.HEADER, "s1")
        }
        val routing = MockHttpServletRequest("GET", "/mcp/").apply {
            addHeader(McpSessionPrincipalBinder.HEADER, "s1")
        }
        val routingResponse = MockHttpServletResponse()
        filter.doFilter(routing, routingResponse) { _, downstream ->
            (downstream as HttpServletResponse).status = 404
        }
        assertEquals(404, routingResponse.status)
        assertTrue(binder.hasSession("s1"))

        val missing = MockHttpServletRequest("GET", "/mcp").apply {
            addHeader(McpSessionPrincipalBinder.HEADER, "s1")
            setAttribute(McpSessionPrincipalFilter.SESSION_MISSING_ATTR, true)
        }
        val missingResponse = MockHttpServletResponse()
        filter.doFilter(missing, missingResponse) { _, downstream ->
            (downstream as HttpServletResponse).status = 404
        }
        assertEquals(404, missingResponse.status)
        assertFalse(binder.hasSession("s1"))
    }

    @Test fun `deleting a session completes a replay GET that never joined the listening stream`() {
        val binder = McpSessionPrincipalBinder()
        val filter = McpSessionPrincipalFilter(binder)
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("alice")
        filter.doFilter(MockHttpServletRequest("POST", "/mcp"), MockHttpServletResponse()) { _, downstream ->
            (downstream as HttpServletResponse).setHeader(McpSessionPrincipalBinder.HEADER, "s1")
        }
        val get = MockHttpServletRequest("GET", "/mcp").apply {
            isAsyncSupported = true
            addHeader(McpSessionPrincipalBinder.HEADER, "s1")
            addHeader("Last-Event-ID", "0")
        }
        filter.doFilter(get, MockHttpServletResponse()) { request, _ ->
            request.startAsync(request, MockHttpServletResponse())
        }
        assertTrue(get.isAsyncStarted)
        val delete = MockHttpServletRequest("DELETE", "/mcp").apply {
            addHeader(McpSessionPrincipalBinder.HEADER, "s1")
        }
        filter.doFilter(delete, MockHttpServletResponse()) { _, downstream ->
            (downstream as HttpServletResponse).status = 200
        }
        assertFalse(get.isAsyncStarted, "replay GET must end when the session is deleted")
        assertFalse(binder.hasSession("s1"))
    }

    @Test fun `a subscribe that resumes after DELETE does not keep the subscription`() {
        val registry = ResourceSubscriptionRegistry()
        val binder = McpSessionPrincipalBinder(onSessionClosed = { registry.forget(it) })
        val sessionFilter = McpSessionPrincipalFilter(binder)
        val access = mockk<TelegramResourceAccess>()
        every { access.permits(any()) } returns true
        val subscriptionFilter = McpResourceSubscriptionFilter(registry, access)
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("alice")
        val issued = MockHttpServletResponse()
        sessionFilter.doFilter(MockHttpServletRequest("POST", "/mcp"), issued) { _, downstream ->
            (downstream as HttpServletResponse).setHeader(McpSessionPrincipalBinder.HEADER, "s1")
        }

        val insideSubscribe = CountDownLatch(1)
        val releaseSubscribe = CountDownLatch(1)
        val subscribeDone = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        val body = """{"jsonrpc":"2.0","id":2,"method":"resources/subscribe","params":{"uri":"telegram://personal/chats"}}"""
        val worker = pool.submit {
            SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("alice")
            try {
                val request = MockHttpServletRequest("POST", "/mcp").apply {
                    setContent(body.toByteArray())
                    contentType = "application/json"
                    addHeader(McpSessionPrincipalBinder.HEADER, "s1")
                }
                sessionFilter.doFilter(request, MockHttpServletResponse()) { req, res ->
                    subscriptionFilter.doFilter(req, res) { _, downstream ->
                        (downstream as HttpServletResponse).status = 200
                        insideSubscribe.countDown()
                        assertTrue(releaseSubscribe.await(5, TimeUnit.SECONDS))
                    }
                }
            } finally {
                subscribeDone.countDown()
                SecurityContextHolder.clearContext()
            }
        }
        assertTrue(insideSubscribe.await(5, TimeUnit.SECONDS), "subscribe never entered the chain")
        val delete = MockHttpServletRequest("DELETE", "/mcp").apply {
            addHeader(McpSessionPrincipalBinder.HEADER, "s1")
        }
        sessionFilter.doFilter(delete, MockHttpServletResponse()) { req, res ->
            subscriptionFilter.doFilter(req, res) { _, downstream ->
                (downstream as HttpServletResponse).status = 200
            }
        }
        releaseSubscribe.countDown()
        assertTrue(subscribeDone.await(5, TimeUnit.SECONDS))
        worker.get(5, TimeUnit.SECONDS)
        pool.shutdownNow()
        assertFalse(registry.isSubscribed("telegram://personal/chats"))
        assertFalse(binder.hasSession("s1"))
    }

    @Test fun `evictOrphanSession cleans up unowned SDK sessions without touching owned sessions`() {
        val evicted = ArrayList<String>()
        val binder = McpSessionPrincipalBinder(
            maxSessions = 2,
            maxSessionsPerPrincipal = 2,
            onSessionExpired = { id -> evicted += id; true },
        )
        assertNotNull(binder.reserve("alice")).use { it.bind("owned-1") }
        assertFalse(binder.evictOrphanSession("owned-1"))
        assertTrue(evicted.isEmpty())
        assertTrue(binder.evictOrphanSession("orphan-99"))
        assertEquals(listOf("orphan-99"), evicted)
        assertNull(binder.decide("owned-1", "alice"))
    }

    @Test fun `capacity is reserved only for sessionless POST to the MCP endpoint`() {
        val binder = McpSessionPrincipalBinder(maxSessions = 1, maxSessionsPerPrincipal = 1)
        val filter = McpSessionPrincipalFilter(binder)

        // Fill alice's single slot via POST /mcp.
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("alice")
        val initRes = MockHttpServletResponse()
        filter.doFilter(MockHttpServletRequest("POST", "/mcp"), initRes) { _, downstream ->
            (downstream as HttpServletResponse).setHeader(McpSessionPrincipalBinder.HEADER, "s1")
        }
        assertEquals(200, initRes.status)

        // Another sessionless POST /mcp must still be rejected with 503.
        val secondInit = MockHttpServletResponse()
        filter.doFilter(MockHttpServletRequest("POST", "/mcp"), secondInit) { _, _ ->
            error("second initialize must not pass when cap is full")
        }
        assertEquals(503, secondInit.status)

        // Daemon control routes and non-initializing MCP requests must NOT reserve a slot.
        for ((method, path) in listOf(
            "GET" to "/mcp/daemon/status",
            "POST" to "/mcp/daemon/stop",
            "GET" to "/mcp",
            "DELETE" to "/mcp",
            "GET" to "/mcp/",
            "POST" to "/mcp/",
        )) {
            var reachedChain = false
            val res = MockHttpServletResponse()
            filter.doFilter(MockHttpServletRequest(method, path), res) { _, downstream ->
                reachedChain = true
                (downstream as HttpServletResponse).status = 200
            }
            assertTrue(reachedChain, "$method $path should reach the chain when session cap is full")
            assertEquals(200, res.status, "$method $path should not return 503")
            assertEquals(0, binder.reservationCount(), "$method $path must not hold a reservation")
        }

        // Authentication still applies to daemon control routes.
        SecurityContextHolder.clearContext()
        val unauth = MockHttpServletResponse()
        filter.doFilter(MockHttpServletRequest("GET", "/mcp/daemon/status"), unauth) { _, _ ->
            error("unauthenticated daemon status must not pass")
        }
        assertEquals(401, unauth.status)
    }
}

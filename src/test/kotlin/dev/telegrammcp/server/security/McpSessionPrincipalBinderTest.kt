package dev.telegrammcp.server.security

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.web.MockAsyncContext
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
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
            assertEquals(3, aliceGranted.size)
            assertEquals(2, bobGranted.size)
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

    @Test fun `dead probed stream detected on second write does not refresh idle clock while live stream survives`() {
        var now = 0L
        var deadWrites = 0
        val binder = McpSessionPrincipalBinder(
            maxSessions = 2,
            maxSessionsPerPrincipal = 2,
            idleTimeout = Duration.ofNanos(100),
            nanoTime = { now },
        )
        assertNotNull(binder.reserve("a")).use { it.bind("dead") }
        assertNotNull(binder.reserve("a")).use { it.bind("live") }
        // First write after FIN succeeds locally; second write sees RST and returns false.
        assertNotNull(binder.streamOpened("dead") { ++deadWrites == 1 })
        assertNotNull(binder.streamOpened("live") { true })

        now = 30
        assertEquals(0, binder.reclaimIdleSessions()) // write #1 succeeds on both; touched stays 0
        now = 60
        assertEquals(0, binder.reclaimIdleSessions()) // write #2 fails on dead (removed without touching), succeeds on live
        now = 100
        assertEquals(1, binder.reclaimIdleSessions()) // dead expires right at t=100 (original touched=0)
        assertEquals("Unknown MCP session", binder.decide("dead", "a"))
        assertNull(binder.decide("live", "a"))

        // Live stream continues surviving indefinitely across sweeps.
        now = 500
        assertEquals(0, binder.reclaimIdleSessions())
        assertEquals(1, binder.sessionCount("a"))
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
        assertTrue(getRes.contentAsString.contains(": keep-alive\n\n"))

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
        assertEquals(256, defaults.maxPerPrincipal)
        assertEquals(Duration.ofMinutes(30), defaults.idleTimeout)
        assertEquals(Duration.ofSeconds(30), defaults.sweepInterval())
        assertEquals(Duration.ofMillis(50), McpSessionProperties(idleTimeout = Duration.ofMillis(200)).sweepInterval())

        assertThrows<IllegalArgumentException> { McpSessionProperties(maxSessions = 0) }
        assertThrows<IllegalArgumentException> { McpSessionProperties(maxSessions = 4, maxPerPrincipal = 5) }
        assertThrows<IllegalArgumentException> { McpSessionProperties(idleTimeout = Duration.ZERO) }
        assertThrows<IllegalArgumentException> { McpSessionProperties(idleTimeout = Duration.ofHours(25)) }

        val mapper = ObjectMapper()
        assertTrue(
            McpHttpSecurityConfiguration.isInvalidInitializeRequest(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"capabilities":{}}}""".toByteArray(),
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
}

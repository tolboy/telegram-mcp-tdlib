package dev.telegrammcp.server.security

import jakarta.servlet.ServletOutputStream
import jakarta.servlet.WriteListener
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.web.MockAsyncContext
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
        assertEquals(Duration.ofSeconds(5), defaults.probeTimeout())
        assertEquals(Duration.ofMillis(50), McpSessionProperties(idleTimeout = Duration.ofMillis(200)).sweepInterval())
        assertEquals(Duration.ofMillis(1_400), McpSessionProperties(idleTimeout = Duration.ofMillis(350)).probeTimeout())

        assertThrows<IllegalArgumentException> { McpSessionProperties(maxSessions = 0) }
        assertThrows<IllegalArgumentException> { McpSessionProperties(maxSessions = 4, maxPerPrincipal = 5) }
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

    @Test fun `bounded async probes enforce global and per-principal caps and schedule fairly across principals`() {
        var now = 0L
        val dispatched = ArrayList<Runnable>()
        val probedSessions = ArrayList<String>()
        val binder = McpSessionPrincipalBinder(
            maxSessions = 20,
            maxSessionsPerPrincipal = 10,
            idleTimeout = Duration.ofSeconds(30),
            probeTimeout = Duration.ofSeconds(5),
            maxInFlightProbes = 3,
            maxInFlightProbesPerPrincipal = 2,
            nanoTime = { now },
        )
        for (i in 1..4) {
            val id = "alice-$i"
            assertNotNull(binder.reserve("alice")).use { it.bind(id) }
            assertNotNull(binder.streamOpenedWithResult(id, probe = {
                probedSessions += id
                McpSessionPrincipalBinder.ProbeResult.ALIVE
            }))
        }
        assertNotNull(binder.reserve("bob")).use { it.bind("bob-1") }
        assertNotNull(binder.streamOpenedWithResult("bob-1", probe = {
            probedSessions += "bob-1"
            McpSessionPrincipalBinder.ProbeResult.ALIVE
        }))

        // Single sweep dispatches at most maxInFlightProbes (3), with at most 2 for alice
        // and fair round-robin ensuring bob-1 gets probed alongside alice.
        binder.reclaimIdleSessions(probeDispatcher = { dispatched += it })
        assertEquals(3, dispatched.size)
        assertEquals(3, binder.inFlightProbeCount())
        assertEquals(2, binder.inFlightProbeCount("alice"))
        assertEquals(1, binder.inFlightProbeCount("bob"))

        // While those 3 probes are still in flight, another sweep dispatches nothing extra.
        val secondSweep = ArrayList<Runnable>()
        binder.reclaimIdleSessions(probeDispatcher = { secondSweep += it })
        assertTrue(secondSweep.isEmpty())
        assertEquals(3, binder.inFlightProbeCount())

        // Complete the in-flight probes; bob-1 was included in the first batch.
        dispatched.forEach { it.run() }
        assertEquals(0, binder.inFlightProbeCount())
        assertTrue("bob-1" in probedSessions)
        assertEquals(2, probedSessions.count { it.startsWith("alice-") })

        // Next sweep picks the unprobed alice sessions first (oldest lastProbeAttempt).
        dispatched.clear()
        probedSessions.clear()
        now = TimeUnit.SECONDS.toNanos(1)
        binder.reclaimIdleSessions(probeDispatcher = { dispatched += it })
        dispatched.forEach { it.run() }
        assertTrue("alice-3" in probedSessions && "alice-4" in probedSessions)
    }

    @Test fun `stuck async probe times out without refreshing touched and keeps task slot bounded until exit`() {
        var now = 0L
        val stalledCalls = AtomicInteger(0)
        val deadCalls = AtomicInteger(0)
        val expired = ArrayList<String>()
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val pool = Executors.newCachedThreadPool()
        try {
            val binder = McpSessionPrincipalBinder(
                maxSessions = 4,
                maxSessionsPerPrincipal = 2,
                idleTimeout = Duration.ofMillis(100),
                probeTimeout = Duration.ofMillis(200),
                maxInFlightProbes = 4,
                maxInFlightProbesPerPrincipal = 2,
                nanoTime = { now },
                onSessionExpired = { id -> expired += id; true },
            )
            assertNotNull(binder.reserve("alice")).use { it.bind("stalled") }
            assertNotNull(binder.reserve("bob")).use { it.bind("idle-bob") }
            assertNotNull(
                binder.streamOpenedWithResult(
                    sessionId = "stalled",
                    probe = {
                        probeEntered.countDown()
                        releaseProbe.await(5, TimeUnit.SECONDS)
                        McpSessionPrincipalBinder.ProbeResult.ALIVE
                    },
                    onStalled = { stalledCalls.incrementAndGet() },
                    onDead = { deadCalls.incrementAndGet() },
                ),
            )

            // Sweep 1 dispatches the probe for `stalled` without blocking the caller.
            binder.reclaimIdleSessions(probeDispatcher = { pool.execute(it) })
            assertTrue(probeEntered.await(2, TimeUnit.SECONDS))
            assertEquals(1, binder.inFlightProbeCount("alice"))

            // At t=120ms, idle-bob expires while `stalled`'s probe is still blocked.
            now = TimeUnit.MILLISECONDS.toNanos(120)
            assertEquals(1, binder.reclaimIdleSessions(probeDispatcher = { pool.execute(it) }))
            assertEquals(listOf("idle-bob"), expired)
            assertEquals(1, binder.sessionCount("alice"))

            // At t=250ms (>= probeTimeout 200ms), watchdog removes `stalled`'s stream without
            // refreshing `touched`, triggers onStalled, keeps the in-flight slot held until exit,
            // and dispatches async eviction for `stalled`.
            now = TimeUnit.MILLISECONDS.toNanos(250)
            binder.reclaimIdleSessions(probeDispatcher = { pool.execute(it) })
            assertEquals(1, stalledCalls.get())
            assertEquals(1, binder.inFlightProbeCount("alice"))

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while ("stalled" !in expired && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("stalled" in expired)
            assertEquals(0, binder.sessionCount("alice"))

            // Once the blocked probe finally returns, it calls onDead and releases its slot.
            releaseProbe.countDown()
            val slotDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (binder.inFlightProbeCount() > 0 && System.nanoTime() < slotDeadline) Thread.sleep(10)
            assertEquals(0, binder.inFlightProbeCount())
            assertEquals(1, deadCalls.get())
        } finally {
            releaseProbe.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun `LockingSseResponse bounds write and flush waits, never interleaves mid-frame, and markClosed never blocks`() {
        val blockedInFlush = CountDownLatch(1)
        val releaseFlush = CountDownLatch(1)
        val sink = ByteArrayOutputStream()
        val blockingDelegate = object : ServletOutputStream() {
            @Volatile var blockNextFlush = false
            override fun write(b: Int) = synchronized(sink) { sink.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) = synchronized(sink) { sink.write(b, off, len) }
            override fun flush() {
                if (blockNextFlush) {
                    blockedInFlush.countDown()
                    releaseFlush.await(5, TimeUnit.SECONDS)
                }
            }
            override fun isReady(): Boolean = true
            override fun setWriteListener(writeListener: WriteListener?) {}
        }
        val mockRes = object : MockHttpServletResponse() {
            override fun getOutputStream(): ServletOutputStream = blockingDelegate
        }.apply { contentType = "text/event-stream" }

        var now = 0L
        val sse = McpSessionPrincipalFilter.LockingSseResponse(
            response = mockRes,
            probeTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(200),
            nanoTime = { now },
        )

        // Mid-frame partial write: sendHeartbeat must return BUSY and never insert keep-alive mid-frame.
        val out = sse.outputStream
        out.write("event: message\ndata: {\"a\":1}".toByteArray(Charsets.UTF_8))
        assertEquals(McpSessionPrincipalBinder.ProbeResult.BUSY, sse.sendHeartbeat())
        out.write("\n\n".toByteArray(Charsets.UTF_8))
        assertEquals(McpSessionPrincipalBinder.ProbeResult.ALIVE, sse.sendHeartbeat())
        assertEquals("event: message\ndata: {\"a\":1}\n\n: keep-alive\n\n", sink.toString(Charsets.UTF_8))

        // Block a heartbeat inside flush() and verify flush(), write(), and markClosed() do not hang.
        blockingDelegate.blockNextFlush = true
        val pool = Executors.newSingleThreadExecutor()
        try {
            val probeFuture = pool.submit(Callable { sse.sendHeartbeat() })
            assertTrue(blockedInFlush.await(2, TimeUnit.SECONDS))

            // Concurrent flush() and flushBuffer() (used by DELETE / DefaultSseBuilder.complete())
            // must return promptly instead of waiting on the stuck heartbeat lock.
            val flushStart = System.nanoTime()
            sse.flushBuffer()
            out.flush()
            val flushMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - flushStart)
            assertTrue(flushMs < 500, "flushBuffer()/flush() waited ${flushMs}ms on stuck heartbeat lock")
            assertTrue(sse.isBroken())

            // Concurrent write() (Spring SSE event) must throw IOException immediately once broken.
            val writeStart = System.nanoTime()
            assertThrows<IOException> { out.write("data: next\n\n".toByteArray(Charsets.UTF_8)) }
            val writeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - writeStart)
            assertTrue(writeMs < 500, "write() waited ${writeMs}ms on stuck heartbeat lock")

            // markClosed() is lock-free and never waits.
            sse.markClosed()

            releaseFlush.countDown()
            probeFuture.get(2, TimeUnit.SECONDS)
        } finally {
            releaseFlush.countDown()
            pool.shutdownNow()
        }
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
}

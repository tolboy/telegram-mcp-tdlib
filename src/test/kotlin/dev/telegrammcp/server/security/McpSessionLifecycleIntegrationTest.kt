package dev.telegrammcp.server.security

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.TelegramAccountRegistry
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.model.ChatInfo
import dev.telegrammcp.server.model.ChatType
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.resource.ResourceSubscriptionRegistry
import dev.telegrammcp.server.service.ChangeJournal
import io.mockk.every
import io.mockk.mockk
import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.McpSyncClient
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.spec.McpStreamableServerSession
import reactor.core.publisher.Mono
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStreamableServerTransportProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.env.Environment
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end HTTP MCP session lifecycle tests exercising real Tomcat servlet async SSE,
 * Spring Security filters, Spring AI WebMvcStreamableServerTransportProvider, and resource
 * subscriptions with tight session caps and short idle timeouts. Never touches TDLib.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "mcp.sessions.max-sessions=3",
        "mcp.sessions.max-per-principal=2",
        "mcp.sessions.idle-timeout=350ms",
        "mcp.resources.enabled=true",
        "mcp.resources.debounce=50ms",
        "mcp.security.clients[0].id=alpha", "mcp.security.clients[0].api-key=alpha-key",
        "mcp.security.clients[0].allowed-accounts[0]=personal",
        "mcp.security.clients[1].id=beta", "mcp.security.clients[1].api-key=beta-key",
        "mcp.security.clients[1].allowed-accounts[0]=personal",
        "mcp.security.clients[2].id=gamma", "mcp.security.clients[2].api-key=gamma-key",
        "mcp.security.clients[2].allowed-accounts[0]=personal",
    ],
)
@ActiveProfiles("test")
class McpSessionLifecycleIntegrationTest {
    @Autowired lateinit var environment: Environment
    @Autowired lateinit var accounts: TelegramAccountRegistry
    @Autowired lateinit var journal: ChangeJournal
    @Autowired lateinit var subscriptionRegistry: ResourceSubscriptionRegistry
    @Autowired lateinit var transport: WebMvcStreamableServerTransportProvider

    private val baseUrl get() = "http://127.0.0.1:${environment.getProperty("local.server.port")}"

    @BeforeEach
    fun setUp() {
        if (!accounts.has("personal")) {
            accounts.register(TelegramAccountRegistry.AccountHandle("personal", telegram))
        }
        every { telegram.getHistory(any(), any(), any(), any()) } answers {
            val chatId = firstArg<Long>()
            listOf(TelegramMessage(1L, chatId, "Chat $chatId", "Alice", text = "hi", date = Instant.EPOCH))
        }
        every { telegram.getChats(any()) } returns listOf(ChatInfo(42L, "Chat 42", ChatType.GROUP))
    }

    private fun post(http: HttpClient, key: String, body: String, sessionId: String? = null): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer $key")
                .header("Accept", "application/json, text/event-stream")
                .header("Content-Type", "application/json")
                .apply { if (sessionId != null) header("Mcp-Session-Id", sessionId) }
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun delete(http: HttpClient, key: String, sessionId: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer $key")
                .header("Mcp-Session-Id", sessionId)
                .DELETE()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun init(http: HttpClient, key: String): HttpResponse<String> = post(http, key, INIT_BODY)

    private fun sdkClient(key: String, updates: LinkedBlockingQueue<String>? = null): McpSyncClient =
        McpClient.sync(
            HttpClientStreamableHttpTransport.builder(baseUrl)
                .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer $key"))
                .build(),
        )
            .requestTimeout(Duration.ofSeconds(10))
            .resourcesUpdateConsumer { contents -> contents.forEach { updates?.add(it.uri()) } }
            .build()

    private fun awaitStatus(expected: Int, timeoutMs: Long = 4_000, request: () -> Int) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var last = -1
        while (System.nanoTime() < deadline) {
            last = request()
            if (last == expected) return
            Thread.sleep(40)
        }
        assertEquals(expected, last, "Timed out waiting for HTTP $expected")
    }

    private fun deleteAll(http: HttpClient, sessions: List<Pair<String, String>>) {
        for ((key, id) in sessions) {
            runCatching { delete(http, key, id) }
        }
    }

    @Test
    fun `per-principal limit isolates client A from client B and DELETE frees slots immediately`() {
        HttpClient.newHttpClient().use { http ->
            val created = mutableListOf<Pair<String, String>>()
            try {
                val a1 = init(http, "alpha-key")
                assertEquals(200, a1.statusCode())
                val a1Id = a1.headers().firstValue("Mcp-Session-Id").orElseThrow()
                created += "alpha-key" to a1Id

                val a2 = init(http, "alpha-key")
                assertEquals(200, a2.statusCode())
                val a2Id = a2.headers().firstValue("Mcp-Session-Id").orElseThrow()
                created += "alpha-key" to a2Id

                // Client A is at its per-principal cap (2), while global cap is 3.
                assertEquals(503, init(http, "alpha-key").statusCode())

                // Client B can still initialize even while client A is saturated.
                val b1 = init(http, "beta-key")
                assertEquals(200, b1.statusCode())
                val b1Id = b1.headers().firstValue("Mcp-Session-Id").orElseThrow()
                created += "beta-key" to b1Id

                // Foreign DELETE is rejected with 403 and leaves the session protected.
                assertEquals(403, delete(http, "beta-key", a1Id).statusCode())
                assertEquals(503, init(http, "alpha-key").statusCode())

                // Owner DELETE succeeds under shipped disallow-delete=false and immediately frees the slot.
                assertEquals(200, delete(http, "alpha-key", a1Id).statusCode())
                assertEquals(404, delete(http, "alpha-key", a1Id).statusCode())

                val a3 = init(http, "alpha-key")
                assertEquals(200, a3.statusCode())
                created += "alpha-key" to a3.headers().firstValue("Mcp-Session-Id").orElseThrow()
            } finally {
                deleteAll(http, created)
            }
        }
    }

    @Test
    fun `concurrent initializes never exceed per-principal limit`() {
        HttpClient.newHttpClient().use { http ->
            val created = mutableListOf<Pair<String, String>>()
            val pool = Executors.newFixedThreadPool(8)
            try {
                val start = CountDownLatch(1)
                val tasks = (1..8).map {
                    pool.submit(Callable {
                        start.await(5, TimeUnit.SECONDS)
                        init(http, "alpha-key")
                    })
                }
                start.countDown()
                val responses = tasks.map { it.get(10, TimeUnit.SECONDS) }
                val succeeded = responses.filter { it.statusCode() == 200 }
                val rejected = responses.filter { it.statusCode() == 503 }
                succeeded.forEach { created += "alpha-key" to it.headers().firstValue("Mcp-Session-Id").orElseThrow() }
                assertEquals(2, succeeded.size, "At most max-per-principal (2) concurrent initializes may succeed")
                assertEquals(6, rejected.size, "Excess concurrent initializes must receive 503")
            } finally {
                pool.shutdownNow()
                deleteAll(http, created)
            }
        }
    }

    @Test
    fun `failed initializes release reservations and do not leak SDK sessions`() {
        HttpClient.newHttpClient().use { http ->
            val created = mutableListOf<Pair<String, String>>()
            try {
                // Repeat malformed and missing-protocolVersion initializes more times than global max-sessions (3).
                repeat(5) {
                    assertEquals(400, post(http, "alpha-key", "not-json").statusCode())
                    val missingVersion = post(
                        http,
                        "alpha-key",
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"capabilities":{},"clientInfo":{"name":"bad","version":"1"}}}""",
                    )
                    assertEquals(400, missingVersion.statusCode())
                }

                // All 3 global slots (2 for alpha, 1 for beta) must still be available in both binder and SDK.
                for (key in listOf("alpha-key", "alpha-key", "beta-key")) {
                    val res = init(http, key)
                    assertEquals(200, res.statusCode())
                    created += key to res.headers().firstValue("Mcp-Session-Id").orElseThrow()
                }
            } finally {
                deleteAll(http, created)
            }
        }
    }

    @Test
    fun `oversized sessionless POST with Content-Length or chunked encoding returns 413 and leaks no SDK sessions`() {
        HttpClient.newHttpClient().use { http ->
            val created = mutableListOf<Pair<String, String>>()
            try {
                val oversizedMissingParams =
                    ("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""" + " ".repeat(1_100_000))
                        .toByteArray(Charsets.UTF_8)
                val oversizedNullVersion =
                    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":null,"capabilities":{},"clientInfo":{"name":"oversized","version":"1"},"pad":"${"x".repeat(1_100_000)}"}}"""
                        .toByteArray(Charsets.UTF_8)
                val oversizedValidTrailing =
                    (INIT_BODY + " ".repeat(1_100_000)).toByteArray(Charsets.UTF_8)

                for (chunked in listOf(false, true)) {
                    for (payload in listOf(oversizedMissingParams, oversizedNullVersion, oversizedValidTrailing)) {
                        repeat(2) {
                            val publisher = if (chunked) {
                                HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(payload) }
                            } else {
                                HttpRequest.BodyPublishers.ofByteArray(payload)
                            }
                            val resp = http.send(
                                HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                                    .timeout(Duration.ofSeconds(10))
                                    .header("Authorization", "Bearer alpha-key")
                                    .header("Accept", "application/json, text/event-stream")
                                    .header("Content-Type", "application/json")
                                    .POST(publisher)
                                    .build(),
                                HttpResponse.BodyHandlers.ofString(),
                            )
                            assertEquals(
                                413,
                                resp.statusCode(),
                                "Expected 413 for oversized sessionless POST (chunked=$chunked, size=${payload.size})",
                            )
                            assertTooLargeJsonRpcEnvelope(
                                resp.body(),
                                "oversized sessionless POST (chunked=$chunked, size=${payload.size})",
                            )
                        }
                    }
                }
                // Mcp-Method is present, so the routing-header filter sees the body first.
                // Size limits still answer 413, for both a declared length and chunked encoding.
                val routingPayload = (INIT_BODY + " ".repeat(1_100_000)).toByteArray(Charsets.UTF_8)
                for (chunked in listOf(false, true)) {
                    val publisher = if (chunked) {
                        HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(routingPayload) }
                    } else {
                        HttpRequest.BodyPublishers.ofByteArray(routingPayload)
                    }
                    val routed = http.send(
                        HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                            .timeout(Duration.ofSeconds(10))
                            .header("Authorization", "Bearer alpha-key")
                            .header("Accept", "application/json, text/event-stream")
                            .header("Content-Type", "application/json")
                            .header("Mcp-Method", "initialize")
                            .POST(publisher)
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    assertEquals(413, routed.statusCode(), "Mcp-Method oversized initialize must be 413 (chunked=$chunked)")
                    assertTooLargeJsonRpcEnvelope(routed.body(), "Mcp-Method oversized initialize (chunked=$chunked)")
                }

                // All 3 global slots (2 alpha, 1 beta) must remain available in both binder and SDK.
                for (key in listOf("alpha-key", "alpha-key", "beta-key")) {
                    val res = init(http, key)
                    assertEquals(
                        200,
                        res.statusCode(),
                        "All global slots must stay free after oversized sessionless POSTs (503 means leaked SDK sessions)",
                    )
                    created += key to res.headers().firstValue("Mcp-Session-Id").orElseThrow()
                }
            } finally {
                deleteAll(http, created)
            }
        }
    }

    @Test
    fun `post-startSession SDK initialize failure cleans up orphan SDK session automatically`() {
        val factoryField = WebMvcStreamableServerTransportProvider::class.java
            .getDeclaredField("sessionFactory")
            .apply { isAccessible = true }
        val original = factoryField.get(transport) as McpStreamableServerSession.Factory
        HttpClient.newHttpClient().use { http ->
            val created = mutableListOf<Pair<String, String>>()
            try {
                // Delegate through the installed TrackingSessionFactory so startSession still creates
                // a real SDK session, then fail initResult.block() after transport.sessions.put().
                transport.setSessionFactory { req ->
                    val init = original.startSession(req)
                    McpStreamableServerSession.McpStreamableServerSessionInit(
                        init.session(),
                        Mono.error(IllegalStateException("simulated SDK init failure")),
                    )
                }
                repeat(5) {
                    val failed = init(http, "alpha-key")
                    assertEquals(500, failed.statusCode())
                }
                transport.setSessionFactory(original)

                // Every global slot must still be usable (no orphan sessions leaked in transport.sessions).
                for (key in listOf("alpha-key", "alpha-key", "beta-key")) {
                    val res = init(http, key)
                    assertEquals(200, res.statusCode(), "Orphan SDK session leaked after failed initialize")
                    created += key to res.headers().firstValue("Mcp-Session-Id").orElseThrow()
                }
            } finally {
                transport.setSessionFactory(original)
                deleteAll(http, created)
            }
        }
    }

    @Test
    fun `abandoned sessions expire cleanly from ownership, SDK, and subscriptions while active SSE stream survives`() {
        HttpClient.newHttpClient().use { http ->
            val updates = LinkedBlockingQueue<String>()
            val streaming = sdkClient("alpha-key", updates)
            val created = mutableListOf<Pair<String, String>>()
            try {
                // 1. Active streaming client subscribes and opens its GET SSE stream, then sends no further requests.
                streaming.initialize()
                streaming.subscribeResource(McpSchema.SubscribeRequest.builder("telegram://personal/chat/42").build())
                Thread.sleep(150) // allow GET stream to attach

                // 2. Second session for alpha and one for beta have NO GET stream (abandoned); global cap 3/3 is full.
                val abandonedAlpha = init(http, "alpha-key")
                assertEquals(200, abandonedAlpha.statusCode())
                val abandonedAlphaId = abandonedAlpha.headers().firstValue("Mcp-Session-Id").orElseThrow()
                created += "alpha-key" to abandonedAlphaId

                // Subscribe on the abandoned session too so we verify expiry clears its subscription entry.
                val subResp = post(
                    http,
                    "alpha-key",
                    """{"jsonrpc":"2.0","id":2,"method":"resources/subscribe","params":{"uri":"telegram://personal/chats"}}""",
                    abandonedAlphaId,
                )
                assertEquals(200, subResp.statusCode())
                assertTrue(subscriptionRegistry.isSubscribed("telegram://personal/chats"))

                val abandonedBeta = init(http, "beta-key")
                assertEquals(200, abandonedBeta.statusCode())
                val abandonedBetaId = abandonedBeta.headers().firstValue("Mcp-Session-Id").orElseThrow()
                created += "beta-key" to abandonedBetaId

                // Both alpha's cap (2/2) and global cap (3/3) are full.
                assertEquals(503, init(http, "alpha-key").statusCode())
                assertEquals(503, init(http, "gamma-key").statusCode())

                // 3. Wait past idle-timeout (350ms) without touching the abandoned sessions:
                //    the background sweeper must evict them from binder, SDK, and subscriptions.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                while (subscriptionRegistry.isSubscribed("telegram://personal/chats") && System.nanoTime() < deadline) {
                    Thread.sleep(40)
                }
                assertTrue(
                    !subscriptionRegistry.isSubscribed("telegram://personal/chats"),
                    "Expired session subscriptions must be forgotten by the idle sweeper",
                )
                assertEquals(
                    404,
                    post(http, "beta-key", """{"jsonrpc":"2.0","id":3,"method":"tools/list"}""", abandonedBetaId).statusCode(),
                )
                assertEquals(
                    404,
                    post(http, "alpha-key", """{"jsonrpc":"2.0","id":4,"method":"tools/list"}""", abandonedAlphaId).statusCode(),
                )

                // 4. Both freed slots are reusable in both binder AND SDK (global cap is 3, active stream holds 1).
                val gamma1 = init(http, "gamma-key")
                assertEquals(200, gamma1.statusCode())
                created += "gamma-key" to gamma1.headers().firstValue("Mcp-Session-Id").orElseThrow()

                val gamma2 = init(http, "gamma-key")
                assertEquals(200, gamma2.statusCode())
                created += "gamma-key" to gamma2.headers().firstValue("Mcp-Session-Id").orElseThrow()

                // 5. The active streaming session sent NO requests for > idle-timeout and MUST still be alive
                //    and delivering resource update notifications over its GET SSE stream.
                journal.append("personal", "new", 42, 777)
                assertEquals("telegram://personal/chat/42", updates.poll(5, TimeUnit.SECONDS))
                val tools = streaming.listTools()
                assertNotNull(tools)

                // 6. Graceful close sends DELETE under shipped configuration and clears its subscription.
                streaming.closeGracefully()
                assertTrue(
                    !subscriptionRegistry.isSubscribed("telegram://personal/chat/42"),
                    "Graceful close (DELETE) must remove the session's subscriptions",
                )
            } finally {
                runCatching { streaming.closeGracefully() }
                deleteAll(http, created)
            }
        }
    }

    private fun assertTooLargeJsonRpcEnvelope(body: String, context: String) {
        val tree = jacksonObjectMapper().readTree(body)
        assertEquals("2.0", tree.path("jsonrpc").asText(), "$context: expected JSON-RPC 2.0 envelope, got $body")
        assertTrue(tree.has("id") && tree.get("id").isNull, "$context: expected id:null, got $body")
        assertEquals(-32600, tree.path("error").path("code").asInt(), "$context: expected error.code -32600, got $body")
        assertEquals(
            "Request body exceeds 1 MiB",
            tree.path("error").path("message").asText(),
            "$context: expected size-limit message, got $body",
        )
    }

    companion object {
        private const val INIT_BODY =
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"lifecycle-test","version":"1"}}}"""

        private val telegram = mockk<TelegramClientService>(relaxed = true)
        private val permissions = Files.createTempFile("mcp-session-lifecycle-permissions-", ".json").also {
            Files.writeString(
                it,
                jacksonObjectMapper().writeValueAsString(
                    PermissionDocument(
                        1,
                        listOf(
                            PermissionGrant("alpha", "personal", setOf("read"), null),
                            PermissionGrant("beta", "personal", setOf("read"), null),
                            PermissionGrant("gamma", "personal", setOf("read"), null),
                        ),
                    ),
                ),
            )
            it.toFile().deleteOnExit()
        }

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("mcp.permissions-file") { permissions.toString() }
        }
    }
}

/**
 * Verifies that when an operator explicitly re-enables disallow-delete=true,
 * external owner DELETE answers 405 and preserves session ownership, while
 * internal idle expiry still reclaims the SDK session cleanly.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.ai.mcp.server.streamable-http.disallow-delete=true",
        "spring.ai.mcp.server.streamable-http.keep-alive-interval=200ms",
        "mcp.sessions.max-sessions=1",
        "mcp.sessions.max-per-principal=1",
        "mcp.sessions.idle-timeout=300ms",
        "mcp.security.clients[0].id=owner", "mcp.security.clients[0].api-key=owner-key",
        "mcp.security.clients[1].id=other", "mcp.security.clients[1].api-key=other-key",
    ],
)
@ActiveProfiles("test")
class McpSessionDisallowDeleteOverrideIntegrationTest {
    @Autowired lateinit var environment: Environment
    @Autowired lateinit var binder: McpSessionPrincipalBinder

    private val port get() = environment.getProperty("local.server.port")!!.toInt()
    private val baseUrl get() = "http://127.0.0.1:$port"
    private val initBody =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"disallow-delete-test","version":"1"}}}"""

    private fun awaitEmptySlots() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (binder.sessionCount() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(40)
        }
        assertEquals(0, binder.sessionCount(), "Expected session slot to clear between tests")
    }

    @Test
    fun `explicit disallow-delete returns 405, preserves ownership, and still allows idle reclamation`() {
        awaitEmptySlots()
        HttpClient.newHttpClient().use { http ->
            val initialized = http.send(
                HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                    .header("Authorization", "Bearer owner-key")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(initBody))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, initialized.statusCode())
            val sessionId = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow()

            // Owner DELETE gets 405 when explicitly disallowed, and session stays alive and protected.
            val deleteResp = http.send(
                HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                    .header("Authorization", "Bearer owner-key")
                    .header("Mcp-Session-Id", sessionId)
                    .DELETE()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(405, deleteResp.statusCode())

            val foreignResp = http.send(
                HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                    .header("Authorization", "Bearer other-key")
                    .header("Mcp-Session-Id", sessionId)
                    .DELETE()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(403, foreignResp.statusCode())

            // Wait past idle-timeout (300ms) so internal eviction reclaims the slot in both binder and SDK.
            Thread.sleep(500)
            val reinit = http.send(
                HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                    .header("Authorization", "Bearer other-key")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(initBody))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, reinit.statusCode(), "Idle eviction must still reclaim SDK sessions when disallow-delete=true")
            awaitEmptySlots()
        }
    }

    @Test
    fun `GET with Last-Event-ID frees its slot without DELETE when disallow-delete is true`() {
        awaitEmptySlots()
        HttpClient.newHttpClient().use { http ->
            val initialized = http.send(
                HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                    .header("Authorization", "Bearer owner-key")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(initBody))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, initialized.statusCode())
            val sessionId = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow()

            val socket = Socket("127.0.0.1", port)
            try {
                val req = buildString {
                    append("GET /mcp HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("Authorization: Bearer owner-key\r\n")
                    append("Accept: text/event-stream\r\n")
                    append("Mcp-Session-Id: $sessionId\r\n")
                    append("Last-Event-ID: 0\r\n")
                    append("Connection: keep-alive\r\n")
                    append("\r\n")
                }
                socket.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().flush()
                Thread.sleep(150)

                val blocked = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                        .header("Authorization", "Bearer other-key")
                        .header("Accept", "application/json, text/event-stream")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(initBody))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(503, blocked.statusCode())
            } finally {
                runCatching { socket.close() }
            }

            // Without DELETE (disallow-delete=true), pings must detect the dropped stream
            // and idle eviction must free the slot for another client.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            var reinitStatus = -1
            while (System.nanoTime() < deadline) {
                reinitStatus = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                        .header("Authorization", "Bearer other-key")
                        .header("Accept", "application/json, text/event-stream")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(initBody))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                ).statusCode()
                if (reinitStatus == 200) break
                Thread.sleep(50)
            }
            assertEquals(
                200,
                reinitStatus,
                "Slot held by a dropped GET with Last-Event-ID must become reusable without DELETE under disallow-delete=true",
            )
            awaitEmptySlots()
        }
    }
}

/**
 * A client that drops its GET stream (TCP FIN or RST) is detected by the SDK
 * keep-alive ping. The first write after a FIN can still succeed, so the slot
 * frees after the next failed ping plus the idle timeout. A live client that
 * keeps reading and does not answer pings stays open.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "mcp.sessions.max-sessions=1",
        "mcp.sessions.max-per-principal=1",
        "mcp.sessions.idle-timeout=350ms",
        "spring.ai.mcp.server.request-timeout=150ms",
        "spring.ai.mcp.server.streamable-http.keep-alive-interval=200ms",
        "mcp.security.clients[0].id=alpha", "mcp.security.clients[0].api-key=alpha-key",
        "mcp.security.clients[1].id=beta", "mcp.security.clients[1].api-key=beta-key",
    ],
)
@ActiveProfiles("test")
class McpSessionKilledStreamIntegrationTest {
    @Autowired lateinit var environment: Environment

    private val port get() = environment.getProperty("local.server.port")!!.toInt()
    private val baseUrl get() = "http://127.0.0.1:$port"

    private val initBody =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"killed-stream-test","version":"1"}}}"""

    private fun init(http: HttpClient, key: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("$baseUrl/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(initBody))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun delete(http: HttpClient, key: String, sessionId: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("$baseUrl/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $key")
            .header("Mcp-Session-Id", sessionId)
            .DELETE()
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun openRawGetStream(key: String, sessionId: String): Socket {
        val socket = Socket("127.0.0.1", port)
        val req = buildString {
            append("GET /mcp HTTP/1.1\r\n")
            append("Host: 127.0.0.1:$port\r\n")
            append("Authorization: Bearer $key\r\n")
            append("Accept: text/event-stream\r\n")
            append("Mcp-Session-Id: $sessionId\r\n")
            append("Connection: keep-alive\r\n")
            append("\r\n")
        }
        socket.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
        Thread.sleep(150) // allow Tomcat to start async and attach the SSE listening stream
        return socket
    }

    private fun verifyKilledStreamReclaimed(resetWithLingerZero: Boolean) {
        HttpClient.newHttpClient().use { http ->
            val initialized = init(http, "alpha-key")
            assertEquals(200, initialized.statusCode())
            val sessionId = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow()
            var reclaimed = false
            try {
                val socket = openRawGetStream("alpha-key", sessionId)
                assertEquals(503, init(http, "beta-key").statusCode(), "Single global slot must be held while stream is open")

                if (resetWithLingerZero) {
                    socket.setSoLinger(true, 0)
                }
                socket.close()

                // Poll beta's initialize (does not touch alpha's session) until both binder and SDK release the slot.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                var reinitResponse: HttpResponse<String>? = null
                while (System.nanoTime() < deadline) {
                    val res = init(http, "beta-key")
                    if (res.statusCode() == 200) {
                        reinitResponse = res
                        break
                    }
                    Thread.sleep(50)
                }
                val response = assertNotNull(
                    reinitResponse,
                    "Slot was not reclaimed after closing GET SSE socket (reset=$resetWithLingerZero); expected 200 but stayed 503",
                )
                reclaimed = true
                val betaSession = response.headers().firstValue("Mcp-Session-Id").orElseThrow()
                try {
                    // Old session must also be gone (404).
                    assertEquals(404, delete(http, "alpha-key", sessionId).statusCode())
                } finally {
                    delete(http, "beta-key", betaSession)
                }
            } finally {
                if (!reclaimed) runCatching { delete(http, "alpha-key", sessionId) }
            }
        }
    }

    @Test
    fun `replay GET ends when the session is deleted`() {
        HttpClient.newHttpClient().use { http ->
            val initialized = init(http, "alpha-key")
            assertEquals(200, initialized.statusCode())
            val sessionId = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow()
            val socket = Socket("127.0.0.1", port)
            try {
                val req = buildString {
                    append("GET /mcp HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("Authorization: Bearer alpha-key\r\n")
                    append("Accept: text/event-stream\r\n")
                    append("Mcp-Session-Id: $sessionId\r\n")
                    append("Last-Event-ID: 0\r\n")
                    append("Connection: close\r\n")
                    append("\r\n")
                }
                socket.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().flush()
                // An empty replay writes no SSE event, so the response may stay
                // unflushed until the session delete completes the async GET.
                Thread.sleep(200)
                assertEquals(200, delete(http, "alpha-key", sessionId).statusCode())
                socket.soTimeout = 2_000
                var ended = false
                val buf = ByteArray(1024)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (System.nanoTime() < deadline) {
                    val n = try {
                        socket.getInputStream().read(buf)
                    } catch (_: java.net.SocketTimeoutException) {
                        0
                    } catch (_: java.io.IOException) {
                        -1
                    }
                    if (n < 0) {
                        ended = true
                        break
                    }
                }
                assertTrue(ended, "Last-Event-ID GET must end when the session is deleted")
            } finally {
                runCatching { socket.close() }
                runCatching { delete(http, "alpha-key", sessionId) }
            }
        }
    }

    @Test
    fun `GET with Last-Event-ID frees its slot after disconnect without DELETE`() {
        HttpClient.newHttpClient().use { http ->
            val initialized = init(http, "alpha-key")
            assertEquals(200, initialized.statusCode())
            val sessionId = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow()
            var reclaimed = false
            try {
                val socket = Socket("127.0.0.1", port)
                try {
                    val req = buildString {
                        append("GET /mcp HTTP/1.1\r\n")
                        append("Host: 127.0.0.1:$port\r\n")
                        append("Authorization: Bearer alpha-key\r\n")
                        append("Accept: text/event-stream\r\n")
                        append("Mcp-Session-Id: $sessionId\r\n")
                        append("Last-Event-ID: 0\r\n")
                        append("Connection: keep-alive\r\n")
                        append("\r\n")
                    }
                    socket.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                    socket.getOutputStream().flush()
                    Thread.sleep(150)
                    assertEquals(503, init(http, "beta-key").statusCode())
                } finally {
                    runCatching { socket.close() }
                }

                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                var reinitResponse: HttpResponse<String>? = null
                while (System.nanoTime() < deadline) {
                    val res = init(http, "beta-key")
                    if (res.statusCode() == 200) {
                        reinitResponse = res
                        break
                    }
                    Thread.sleep(50)
                }
                val response = assertNotNull(
                    reinitResponse,
                    "Slot held by a dropped GET with Last-Event-ID must become reusable without DELETE",
                )
                reclaimed = true
                val betaSession = response.headers().firstValue("Mcp-Session-Id").orElseThrow()
                try {
                    assertEquals(404, delete(http, "alpha-key", sessionId).statusCode())
                } finally {
                    delete(http, "beta-key", betaSession)
                }
            } finally {
                if (!reclaimed) runCatching { delete(http, "alpha-key", sessionId) }
            }
        }
    }

    @Test
    fun `late reply to an expired SDK ping returns 202 and a subsequent tool call still works`() {
        HttpClient.newHttpClient().use { http ->
            val initialized = init(http, "alpha-key")
            assertEquals(200, initialized.statusCode())
            val sessionId = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow()
            http.send(
                HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer alpha-key")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Content-Type", "application/json")
                    .header("Mcp-Session-Id", sessionId)
                    .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
                    .build(),
                HttpResponse.BodyHandlers.discarding(),
            )
            val socket = openRawGetStream("alpha-key", sessionId)
            val seen = StringBuilder()
            val reader = Thread {
                runCatching {
                    val buf = ByteArray(1024)
                    val input = socket.getInputStream()
                    while (!Thread.currentThread().isInterrupted) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        synchronized(seen) { seen.append(String(buf, 0, n, Charsets.UTF_8)) }
                    }
                }
            }.apply { isDaemon = true; start() }
            try {
                // Wait for a real SDK ping frame and extract its JSON-RPC id.
                val pingIdRegex = Regex("""data:\s*(\{[^\r\n]*"method"\s*:\s*"ping"[^\r\n]*\})""")
                var pingJson: String? = null
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                while (System.nanoTime() < deadline) {
                    val text = synchronized(seen) { seen.toString() }
                    pingJson = pingIdRegex.find(text)?.groupValues?.get(1)
                    if (pingJson != null) break
                    Thread.sleep(30)
                }
                val mapper = jacksonObjectMapper()
                val pingNode = mapper.readTree(assertNotNull(pingJson, "Expected an SDK ping frame on GET stream"))
                val pingIdJson = mapper.writeValueAsString(pingNode.get("id"))

                // Let the SDK's request-timeout (150ms) expire and remove the pending ping id.
                Thread.sleep(300)

                val lateReply = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer alpha-key")
                        .header("Accept", "application/json, text/event-stream")
                        .header("Content-Type", "application/json")
                        .header("Mcp-Session-Id", sessionId)
                        .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":$pingIdJson,"result":{}}"""))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(202, lateReply.statusCode(), "Late reply to an expired ping must not fail with 500")

                // A real tool call on the same session must still succeed afterward.
                val toolCall = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer alpha-key")
                        .header("Accept", "application/json, text/event-stream")
                        .header("Content-Type", "application/json")
                        .header("Mcp-Session-Id", sessionId)
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"validate_widget","arguments":{"html":"<b>ok</b>"}}}""",
                            ),
                        )
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(200, toolCall.statusCode(), "Tool call after late ping reply must succeed")
                assertTrue(toolCall.body().contains("valid"), "Expected validate_widget result, got: ${toolCall.body()}")

                // Malformed JSON-RPC response must still fail rather than being masked as 202.
                val malformed = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer alpha-key")
                        .header("Accept", "application/json, text/event-stream")
                        .header("Content-Type", "application/json")
                        .header("Mcp-Session-Id", sessionId)
                        .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":"bad","error":"not-an-object"}"""))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertTrue(malformed.statusCode() >= 400, "Malformed JSON-RPC response must not return 202")
            } finally {
                reader.interrupt()
                runCatching { socket.close() }
                runCatching { delete(http, "alpha-key", sessionId) }
            }
        }
    }

    @Test
    fun `killed GET stream with normal close (FIN) frees slot in both binder and SDK`() {
        verifyKilledStreamReclaimed(resetWithLingerZero = false)
    }

    @Test
    fun `killed GET stream with TCP reset (SO_LINGER 0) frees slot in both binder and SDK`() {
        verifyKilledStreamReclaimed(resetWithLingerZero = true)
    }

    @Test
    fun `live silent raw-socket GET stream receives SDK pings and stays open without answering them`() {
        HttpClient.newHttpClient().use { http ->
            val initialized = init(http, "alpha-key")
            assertEquals(200, initialized.statusCode())
            val sessionId = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow()
            val socket = openRawGetStream("alpha-key", sessionId)
            val seen = StringBuilder()
            val reader = Thread {
                runCatching {
                    val buf = ByteArray(1024)
                    val input = socket.getInputStream()
                    while (!Thread.currentThread().isInterrupted) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        synchronized(seen) { seen.append(String(buf, 0, n, Charsets.UTF_8)) }
                    }
                }
            }.apply { isDaemon = true; start() }
            try {
                // Past two idle timeouts, with no POST and no ping reply. An unanswered
                // ping must not close a client that is still reading.
                Thread.sleep(900)
                val received = synchronized(seen) { seen.toString() }
                assertTrue(
                    received.contains("\"method\":\"ping\"") || received.contains("\"method\": \"ping\""),
                    "Expected an SDK ping on the open GET stream, got: $received",
                )
                // Session must still be alive in both binder and SDK.
                val toolsResp = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer alpha-key")
                        .header("Accept", "application/json, text/event-stream")
                        .header("Content-Type", "application/json")
                        .header("Mcp-Session-Id", sessionId)
                        .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(200, toolsResp.statusCode())
            } finally {
                reader.interrupt()
                runCatching { socket.close() }
                runCatching { delete(http, "alpha-key", sessionId) }
            }
        }
    }
}

/**
 * A client that stops reading can block one SDK ping write until Tomcat's
 * connection timeout. Idle eviction runs on its own thread and must still
 * reclaim other sessions while that write is blocked. The stalled stream
 * itself ends when the write times out.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "mcp.sessions.max-sessions=4",
        "mcp.sessions.max-per-principal=2",
        "mcp.sessions.idle-timeout=350ms",
        "spring.ai.mcp.server.streamable-http.keep-alive-interval=200ms",
        "server.tomcat.connection-timeout=2s",
        "mcp.security.clients[0].id=alpha", "mcp.security.clients[0].api-key=alpha-key",
        "mcp.security.clients[1].id=beta", "mcp.security.clients[1].api-key=beta-key",
        "mcp.security.clients[2].id=gamma", "mcp.security.clients[2].api-key=gamma-key",
    ],
)
@ActiveProfiles("test")
class McpSessionStalledStreamIntegrationTest {
    @Autowired lateinit var environment: Environment
    @Autowired lateinit var transport: WebMvcStreamableServerTransportProvider
    @Autowired lateinit var binder: McpSessionPrincipalBinder

    private val port get() = environment.getProperty("local.server.port")!!.toInt()
    private val baseUrl get() = "http://127.0.0.1:$port"

    private val initBody =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"stalled-stream-test","version":"1"}}}"""

    private fun init(http: HttpClient, key: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("$baseUrl/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(initBody))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun postToolsList(http: HttpClient, key: String, sessionId: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("$baseUrl/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
            .header("Mcp-Session-Id", sessionId)
            .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun delete(http: HttpClient, key: String, sessionId: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("$baseUrl/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $key")
            .header("Mcp-Session-Id", sessionId)
            .DELETE()
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun openRawGetStream(key: String, sessionId: String, receiveBufferBytes: Int? = null): Socket {
        val socket = Socket()
        if (receiveBufferBytes != null) {
            socket.receiveBufferSize = receiveBufferBytes
        }
        socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
        val req = buildString {
            append("GET /mcp HTTP/1.1\r\n")
            append("Host: 127.0.0.1:$port\r\n")
            append("Authorization: Bearer $key\r\n")
            append("Accept: text/event-stream\r\n")
            append("Mcp-Session-Id: $sessionId\r\n")
            append("Connection: keep-alive\r\n")
            append("\r\n")
        }
        socket.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
        Thread.sleep(150)
        return socket
    }

    /**
     * Fills the server-to-client TCP buffers for [sessionId] until a write blocks, then
     * drains just enough bytes for that in-flight write to complete and release Spring AI's
     * transport lock, leaving the TCP window full so the very next SSE heartbeat blocks in
     * Tomcat's write path.
     */
    private fun stallWithoutReading(sessionId: String, pool: java.util.concurrent.ExecutorService): java.util.concurrent.Future<*> {
        val payload = mapOf("pad" to "x".repeat(65_536))
        for (attempt in 1..512) {
            val future = pool.submit {
                runCatching {
                    transport.notifyClient(sessionId, "notifications/test", payload).block()
                }
            }
            try {
                future.get(250, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                return future
            }
        }
        error("Failed to fill TCP send buffer without reading after 512 writes")
    }

    private fun awaitCondition(timeoutMs: Long, description: String, condition: () -> Boolean): Long {
        val start = System.nanoTime()
        val deadline = start + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            Thread.sleep(40)
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue(condition(), "Timed out after ${elapsedMs}ms waiting for: $description")
        return elapsedMs
    }

    @Test
    fun `stalled GET SSE client cannot delay idle eviction and is reclaimed after the write timeout`() {
        HttpClient.newHttpClient().use { http ->
            val pool = Executors.newCachedThreadPool()
            val created = mutableListOf<Pair<String, String>>()
            val sockets = mutableListOf<Socket>()
            val gammaSeen = StringBuilder()
            var gammaReader: Thread? = null
            try {
                val gammaInit = init(http, "gamma-key")
                assertEquals(200, gammaInit.statusCode())
                val gammaId = gammaInit.headers().firstValue("Mcp-Session-Id").orElseThrow()
                created += "gamma-key" to gammaId
                val gammaSocket = openRawGetStream("gamma-key", gammaId)
                sockets += gammaSocket
                gammaReader = Thread {
                    runCatching {
                        val buf = ByteArray(1024)
                        val input = gammaSocket.getInputStream()
                        while (!Thread.currentThread().isInterrupted) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            synchronized(gammaSeen) { gammaSeen.append(String(buf, 0, n, Charsets.UTF_8)) }
                        }
                    }
                }.apply { isDaemon = true; start() }

                val stalledInit = init(http, "alpha-key")
                assertEquals(200, stalledInit.statusCode())
                val stalledId = stalledInit.headers().firstValue("Mcp-Session-Id").orElseThrow()
                created += "alpha-key" to stalledId
                val stalledSocket = openRawGetStream("alpha-key", stalledId, receiveBufferBytes = 1024)
                sockets += stalledSocket

                val blocked = stallWithoutReading(stalledId, pool)
                assertFalse(blocked.isDone, "a write must still be blocked before the idle session starts")

                // Start the idle clock only after the write is blocked, so eviction
                // has to happen on the reaper while Tomcat is still inside that write.
                val idleBetaInit = init(http, "beta-key")
                assertEquals(200, idleBetaInit.statusCode())
                val idleBetaId = idleBetaInit.headers().firstValue("Mcp-Session-Id").orElseThrow()
                created += "beta-key" to idleBetaId

                var sawBetaEvictedWhileBlocked = false
                val betaDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500)
                while (System.nanoTime() < betaDeadline) {
                    if (binder.sessionCount("beta") == 0 && !blocked.isDone) {
                        sawBetaEvictedWhileBlocked = true
                        break
                    }
                    if (blocked.isDone) break
                    Thread.sleep(40)
                }
                assertTrue(
                    sawBetaEvictedWhileBlocked,
                    "beta must be evicted while alpha's write is still blocked (done=${blocked.isDone}, beta=${binder.sessionCount("beta")})",
                )

                awaitCondition(timeoutMs = 8_000, "stalled alpha stream closed and evicted after the write timeout") {
                    binder.sessionCount("alpha") == 0
                }

                stalledSocket.soTimeout = 2_000
                var sawServerClose = false
                val drainBuf = ByteArray(16_384)
                val closeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                while (System.nanoTime() < closeDeadline) {
                    val n = try {
                        stalledSocket.getInputStream().read(drainBuf)
                    } catch (_: java.net.SocketTimeoutException) {
                        0
                    } catch (_: java.io.IOException) {
                        -1
                    }
                    if (n < 0) {
                        sawServerClose = true
                        break
                    }
                }
                assertTrue(sawServerClose, "Expected server to close the stalled client's TCP socket")
                assertEquals(404, postToolsList(http, "beta-key", idleBetaId).statusCode())
                assertEquals(404, postToolsList(http, "alpha-key", stalledId).statusCode())

                for (key in listOf("alpha-key", "beta-key")) {
                    val reinit = init(http, key)
                    assertEquals(200, reinit.statusCode(), "Expected reclaimed slot for $key")
                    created += key to reinit.headers().firstValue("Mcp-Session-Id").orElseThrow()
                }

                assertEquals(200, postToolsList(http, "gamma-key", gammaId).statusCode())
                awaitCondition(timeoutMs = 4_000, "live client receives an SDK ping") {
                    val received = synchronized(gammaSeen) { gammaSeen.toString() }
                    received.contains("\"method\":\"ping\"") || received.contains("\"method\": \"ping\"")
                }
            } finally {
                gammaReader?.interrupt()
                sockets.forEach { runCatching { it.close() } }
                pool.shutdownNow()
                created.forEach { (key, id) -> runCatching { delete(http, key, id) } }
            }
        }
    }
}

/**
 * Verifies that daemon control routes under /mcp/daemon/... stay reachable when
 * the caller's per-principal session cap is full, while keeping authentication
 * and X-Daemon-Instance checks enforced.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "daemon.instance=test-daemon-instance",
        "mcp.sessions.max-sessions=2",
        "mcp.sessions.max-per-principal=1",
        "mcp.security.clients[0].id=daemon-owner", "mcp.security.clients[0].api-key=daemon-key",
    ],
)
@ActiveProfiles("test")
class McpSessionDaemonControlIntegrationTest {
    @Autowired lateinit var environment: Environment

    private val baseUrl get() = "http://127.0.0.1:${environment.getProperty("local.server.port")}"
    private val initBody =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"daemon-control-test","version":"1"}}}"""

    @Test
    fun `daemon control routes do not consume session slots while auth and instance checks remain enforced`() {
        HttpClient.newHttpClient().use { http ->
            val initialized = http.send(
                HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer daemon-key")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(initBody))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, initialized.statusCode())
            val sessionId = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow()
            try {
                // Per-principal cap (1) is full, so another MCP initialize returns 503.
                val secondInit = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer daemon-key")
                        .header("Accept", "application/json, text/event-stream")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(initBody))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(503, secondInit.statusCode())

                // Daemon status with valid auth + matching instance still returns 200.
                val statusOk = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp/daemon/status"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer daemon-key")
                        .header("X-Daemon-Instance", "test-daemon-instance")
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(200, statusOk.statusCode())
                assertEquals(
                    "test-daemon-instance",
                    jacksonObjectMapper().readTree(statusOk.body()).path("instance").asText(),
                )

                // Missing instance header is rejected by DaemonController (not 503 from session cap).
                val statusWrongInstance = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp/daemon/status"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer daemon-key")
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertTrue(
                    statusWrongInstance.statusCode() >= 400 && statusWrongInstance.statusCode() != 503,
                    "Missing X-Daemon-Instance must be rejected by DaemonController, got ${statusWrongInstance.statusCode()}",
                )
                assertFalse(statusWrongInstance.body().contains("test-daemon-instance"))

                val stopWrongInstance = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp/daemon/stop"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer daemon-key")
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertTrue(
                    stopWrongInstance.statusCode() >= 400 && stopWrongInstance.statusCode() != 503,
                    "Missing X-Daemon-Instance on stop must be rejected by DaemonController, got ${stopWrongInstance.statusCode()}",
                )
                assertFalse(stopWrongInstance.body().contains("STOPPING"))

                // Unauthenticated daemon status still returns 401.
                val statusUnauth = http.send(
                    HttpRequest.newBuilder(URI("$baseUrl/mcp/daemon/status"))
                        .timeout(Duration.ofSeconds(10))
                        .header("X-Daemon-Instance", "test-daemon-instance")
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(401, statusUnauth.statusCode())
            } finally {
                runCatching {
                    http.send(
                        HttpRequest.newBuilder(URI("$baseUrl/mcp"))
                            .timeout(Duration.ofSeconds(10))
                            .header("Authorization", "Bearer daemon-key")
                            .header("Mcp-Session-Id", sessionId)
                            .DELETE()
                            .build(),
                        HttpResponse.BodyHandlers.discarding(),
                    )
                }
            }
        }
    }
}

package dev.telegrammcp.server.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import dev.telegrammcp.server.client.McpCallCancellation
import dev.telegrammcp.server.client.McpCallCancelledException
import dev.telegrammcp.server.config.McpSecurityProperties
import dev.telegrammcp.server.service.PlatformPaths
import io.mockk.every
import io.mockk.mockk
import io.modelcontextprotocol.server.McpInitRequestHandler
import io.modelcontextprotocol.server.McpRequestHandler
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.server.McpServerFeatures
import io.modelcontextprotocol.server.McpSyncServer
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.spec.McpServerSession
import io.modelcontextprotocol.spec.McpServerTransport
import io.modelcontextprotocol.spec.McpServerTransportProvider
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.springframework.ai.mcp.customizer.McpSyncServerCustomizer
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import reactor.core.publisher.Mono
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The real STDIO beans, SDK server and pipes, with a synthetic permissions file and no Telegram client. */
@Timeout(60)
class StdioToolListPermissionTest {
    @TempDir
    lateinit var tempDir: Path

    private val visibleAccounts = AtomicReference<() -> List<String>> { listOf("work") }

    /** One entry per lookup: the thread that decided. */
    private val lookups = CopyOnWriteArrayList<Thread>()

    @Test
    fun `one worker decides the whole list so no element can be dropped between threads`() = stdio { client ->
        repeat(3) { round ->
            lookups.clear()
            assertEquals(ALLOWED, client.list("round-$round"))
            assertEquals(1, lookups.size, "each list must be decided in one pass, not once per tool on its own worker")
            assertTrue(lookups.single().name.startsWith("boundedElastic"), "decided on ${lookups.single().name}")
        }
    }

    @Test
    fun `denied tools stay hidden and the original order is kept`() = stdio { client ->
        val listed = client.list("order")
        assertEquals(ALLOWED, listed)
        assertTrue(listed.none { it in DENIED })
    }

    @Test
    fun `account visibility is read again at each request`() = stdio { client ->
        assertEquals(ALLOWED, client.list("before"))
        visibleAccounts.set { emptyList() }
        assertEquals(emptyList(), client.list("none"))
        visibleAccounts.set { listOf("work") }
        assertEquals(ALLOWED, client.list("after"))
    }

    @Test
    fun `a failing filter answers with an opaque error and the session goes on`() = stdio { client ->
        visibleAccounts.set { error("secret detail") }
        client.send("""{"jsonrpc":"2.0","id":"broken","method":"tools/list"}""")
        val broken = client.await("broken")
        assertFalse(broken.has("result"), broken.toString())
        assertEquals(McpSchema.ErrorCodes.INTERNAL_ERROR, broken.path("error").path("code").asInt())
        assertFalse("secret detail" in broken.toString() || TOOLS.any { it in broken.toString() }, broken.toString())
        visibleAccounts.set { listOf("work") }
        assertEquals(ALLOWED, client.list("recovered"))
        assertEquals("ok", client.call("next", "read_1"))
    }

    @Test
    fun `parallel and pipelined lists are complete and every id is answered once`() = stdio { client ->
        val ids = (0 until 200).map { if (it % 2 == 0) "$it" else "\"s$it\"" }
        client.send(ids.joinToString("\n") { id ->
            """{"jsonrpc":"2.0","id":$id,"method":"tools/list"}""" + "\n" +
                """{"jsonrpc":"2.0","id":"ping-${id.trim('"')}","method":"ping"}"""
        })
        val replies = List(ids.size * 2) { client.next() }
        assertEquals(ids.size * 2, replies.map { it.path("id").toString() }.toSet().size)
        assertEquals(ids.toSet(), replies.filter { it.path("result").has("tools") }.map { it.path("id").toString() }.toSet())
        replies.filter { it.path("result").has("tools") }.forEach { assertEquals(ALLOWED, names(it)) }
    }

    @Test
    fun `a slow lookup blocks neither the reader nor cancellation and a cancelled list stays filtered`() = stdio { client ->
        val lookupStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        visibleAccounts.set {
            lookupStarted.countDown()
            check(release.await(30, TimeUnit.SECONDS))
            listOf("work")
        }
        try {
            client.send("""{"jsonrpc":"2.0","id":"slow","method":"tools/list"}""")
            assertTrue(lookupStarted.await(10, TimeUnit.SECONDS))
            client.send("""{"jsonrpc":"2.0","id":"blocked","method":"tools/call","params":{"name":"read_0","arguments":{}}}""")
            assertTrue(client.toolEntered.await(10, TimeUnit.SECONDS), "a pending lookup must not stop a tool call")
            client.send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"slow"}}""")
            client.send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"blocked"}}""")
            // The lookup is still pending, so only the reader can have delivered this cancellation.
            assertEquals("cancelled", text(client.await("blocked")))
            assertEquals("ok", client.call("other", "read_1"))
        } finally {
            release.countDown()
        }
        assertEquals(ALLOWED, names(client.await("slow")))
        assertEquals(ALLOWED, client.list("next"))
    }

    @Test
    fun `a denied tool added later is announced unchanged and never listed`() = stdio { client ->
        client.server.addTool(specification("send_message"))
        val notification = client.next()
        assertEquals(McpSchema.METHOD_NOTIFICATION_TOOLS_LIST_CHANGED, notification.path("method").asString())
        assertEquals(ALLOWED, client.list("after-change"))
        client.server.addTool(specification("read_new"))
        client.next()
        assertEquals(ALLOWED + "read_new", client.list("after-allowed"))
    }

    @Test
    fun `stdio without a permissions file lists everything and never looks up accounts`() = stdio(permissionsFile = false) { client ->
        assertEquals(TOOLS, client.list("all"))
        assertEquals(0, lookups.size)
    }

    @Test
    fun `an unexpected tools-list result is refused and never forwarded`() {
        for (result in listOf<Any>(mapOf("tools" to listOf(mapOf("name" to "send_file"))), listOf("send_file"), "send_file")) {
            val reply = exchange(McpSchema.METHOD_TOOLS_LIST, result) { it }
            assertEquals("id-1", reply.id())
            assertNull(reply.result())
            assertEquals(McpSchema.ErrorCodes.INTERNAL_ERROR, reply.error().code())
            assertFalse("send_file" in reply.toString())
        }
    }

    @Test
    fun `every page is filtered and keeps its cursor and metadata`() {
        val page = McpSchema.ListToolsResult(listOf(tool("read_1"), tool("send_file"), tool("read_0")), "cursor-2", mapOf("k" to "v"))
        val reply = exchange(McpSchema.METHOD_TOOLS_LIST, page) { tools -> tools.filter { it.name().startsWith("read_") } }
        val result = reply.result() as McpSchema.ListToolsResult
        assertEquals(listOf("read_1", "read_0"), result.tools().map { it.name() })
        assertEquals("cursor-2", result.nextCursor())
        assertEquals(mapOf<String, Any>("k" to "v"), result.meta())
    }

    @Test
    fun `a tool list is filtered whatever the method and any other reply passes through as is`() {
        val list = McpSchema.ListToolsResult(listOf(tool("send_file")), null)
        assertEquals(emptyList(), (exchange("other/method", list) { emptyList() }.result() as McpSchema.ListToolsResult).tools())
        val other = mapOf("tools" to "not a tool list")
        assertSame<Any?>(other, exchange("other/method", other) { error("must not be asked") }.result())
    }

    /** One request through the real SDK session and both STDIO wrappers; [result] is what the SDK handler returns. */
    private fun exchange(method: String, result: Any, filter: (List<McpSchema.Tool>) -> List<McpSchema.Tool>): McpSchema.JSONRPCResponse {
        val sent = LinkedBlockingQueue<McpSchema.JSONRPCMessage>()
        val transport = mockk<McpServerTransport>()
        every { transport.sendMessage(any()) } answers { Mono.fromRunnable { sent.add(firstArg()) } }
        val session = StdioCancellationSession(
            McpServerSession(
                "test", Duration.ofSeconds(5), StdioToolListTransport(transport, filter),
                McpInitRequestHandler { Mono.empty() },
                mapOf(method to McpRequestHandler<Any> { _, _ -> Mono.just(result) }),
                emptyMap(),
            ),
        )
        session.handle(McpSchema.JSONRPCNotification("2.0", McpSchema.METHOD_NOTIFICATION_INITIALIZED, null)).block()
        session.handle(McpSchema.JSONRPCRequest("2.0", method, "id-1", null)).block(Duration.ofSeconds(10))
        assertEquals(1, sent.size)
        return sent.single() as McpSchema.JSONRPCResponse
    }

    private fun stdio(permissionsFile: Boolean = true, block: (Client) -> Unit) {
        val serverIn = PipedInputStream(1 shl 20)
        val toServer = PipedOutputStream(serverIn)
        val fromServer = PipedInputStream(1 shl 20)
        val serverOut = PrintStream(PipedOutputStream(fromServer), true, Charsets.UTF_8)
        val accounts = mockk<AccountAccessPolicy>()
        every { accounts.visibleAccounts() } answers {
            lookups.add(Thread.currentThread())
            visibleAccounts.get().invoke()
        }
        val context = AnnotationConfigApplicationContext()
        context.environment.setActiveProfiles("stdio")
        context.registerBean("mcpServerJsonMapper", JsonMapper::class.java, Supplier { JSON })
        context.registerBean(AccessPermissionService::class.java, Supplier { permissions(permissionsFile) })
        context.registerBean(AccountAccessPolicy::class.java, Supplier { accounts })
        context.register(McpStdioCancellationConfiguration::class.java, McpHttpSecurityConfiguration::class.java)
        // The SDK transport takes both streams when it is constructed.
        val previousIn = System.`in`
        val previousOut = System.out
        try {
            System.setIn(serverIn)
            System.setOut(serverOut)
            context.refresh()
        } finally {
            System.setIn(previousIn)
            System.setOut(previousOut)
        }
        context.use {
            val toolEntered = CountDownLatch(1)
            val builder = McpServer.sync(context.getBean(McpServerTransportProvider::class.java))
                .serverInfo("stdio-permission-test", "1")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
                .tools(TOOLS.map { name -> specification(name, toolEntered) })
            context.getBean(McpSyncServerCustomizer::class.java).customize(builder)
            val server = builder.build()
            val client = Client(server, toServer, toolEntered)
            Thread({
                runCatching {
                    // A log line written while System.out was swapped precedes the first JSON frame.
                    fromServer.bufferedReader().forEachLine { line ->
                        if (line.startsWith("{")) client.lines.add(JSON.readTree(line))
                    }
                }
            }, "stdio-test-client").apply { isDaemon = true }.start()
            try {
                client.send("""{"jsonrpc":"2.0","id":"init","method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}""")
                assertTrue(client.await("init").has("result"))
                client.send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
                block(client)
            } finally {
                toServer.close()
                server.closeGracefully()
            }
        }
    }

    private fun permissions(file: Boolean): AccessPermissionService {
        if (!file) return AccessPermissionService(McpSecurityProperties(), PlatformPaths(), MAPPER)
        val path = tempDir.resolve("permissions.json")
        Files.writeString(
            path,
            """{"version":1,"grants":[{"client":"stdio","account":"work","actions":["read"],"chat_ids":null}]}""",
        )
        return AccessPermissionService(McpSecurityProperties(permissionsFile = path.toString()), PlatformPaths(), MAPPER)
    }

    private class Client(val server: McpSyncServer, private val output: PipedOutputStream, val toolEntered: CountDownLatch) {
        val lines = LinkedBlockingQueue<JsonNode>()

        fun send(json: String) {
            output.write((json + "\n").toByteArray())
            output.flush()
        }

        fun next(): JsonNode = checkNotNull(lines.poll(20, TimeUnit.SECONDS)) { "no message from the server" }

        fun await(id: String): JsonNode {
            while (true) {
                val message = next()
                if (message.path("id").asString("") == id) return message
            }
        }

        fun list(id: String): List<String> {
            send("""{"jsonrpc":"2.0","id":"$id","method":"tools/list"}""")
            return names(await(id))
        }

        fun call(id: String, tool: String): String {
            send("""{"jsonrpc":"2.0","id":"$id","method":"tools/call","params":{"name":"$tool","arguments":{}}}""")
            return text(await(id))
        }
    }

    companion object {
        private val JSON: JsonMapper = JsonMapper.builder().build()
        private val MAPPER = ObjectMapper().registerKotlinModule()
        private val DENIED = listOf("send_file", "edit_message", "delete_message", "download_media", "translate_message")
        private val TOOLS = (0 until 40).flatMap { index ->
            listOfNotNull("read_$index", DENIED.getOrNull(index / 8).takeIf { index % 8 == 3 })
        }
        private val ALLOWED = TOOLS - DENIED.toSet()

        private fun names(response: JsonNode): List<String> {
            assertTrue(response.path("result").has("tools"), response.toString())
            return response.path("result").path("tools").asIterable().map { it.path("name").asString() }
        }

        private fun text(response: JsonNode): String =
            response.path("result").path("content").path(0).path("text").asString("")

        private fun tool(name: String) = McpSchema.Tool.builder(name, mapOf("type" to "object")).build()

        /** `read_0` waits for its cancellation; every other tool answers at once. */
        private fun specification(name: String, entered: CountDownLatch? = null) =
            McpServerFeatures.SyncToolSpecification.builder()
                .tool(tool(name))
                .callHandler { _, _ ->
                    val answer = if (name != "read_0") "ok" else try {
                        entered?.countDown()
                        McpCallCancellation.await(CompletableFuture<String>(), TimeUnit.SECONDS.toNanos(20))
                    } catch (_: McpCallCancelledException) {
                        "cancelled"
                    }
                    McpSchema.CallToolResult.builder().addTextContent(answer).build()
                }
                .build()
    }
}

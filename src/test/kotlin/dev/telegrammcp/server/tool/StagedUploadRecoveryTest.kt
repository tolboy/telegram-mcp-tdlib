package dev.telegrammcp.server.tool

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.McpCallCancellation
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.client.ToolCallDeadline
import dev.telegrammcp.server.config.AntiSpamProperties
import dev.telegrammcp.server.config.ServerModeProperties
import dev.telegrammcp.server.exception.SendOutcomeUnknownException
import dev.telegrammcp.server.exception.TelegramTimeoutException
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.service.AntiSpamDailySendStore
import dev.telegrammcp.server.service.AntiSpamGuardService
import dev.telegrammcp.server.service.AntiSpamPolicyService
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.service.FileSecurityService
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.service.OperationGuardService
import dev.telegrammcp.server.service.PlatformPaths
import dev.telegrammcp.server.service.SendOperationService
import dev.telegrammcp.server.tool.media.SendAlbumTool
import dev.telegrammcp.server.tool.media.SendFileTool
import dev.telegrammcp.server.tool.media.SendStickerTool
import dev.telegrammcp.server.tool.media.SendVoiceTool
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Exercises the real staging/journal boundary; stable-path staging mocks cannot catch these regressions. */
class StagedUploadRecoveryTest {
    @TempDir lateinit var directory: Path
    private val mapper = jacksonObjectMapper().findAndRegisterModules()
    private val client = mockk<TelegramClientService>()
    private val resolver = mockk<EntityResolverService> { every { resolve(any<Any>()) } returns 42L }
    private val guardrails = mockk<GuardrailService>(relaxed = true)
    private val guard = mockk<OperationGuardService>(relaxed = true)
    private val audit = mockk<AuditService>(relaxed = true)
    private val exchange = mockk<McpSyncServerExchange>(relaxed = true)
    private val metrics = SimpleMeterRegistry()

    private fun paths(): PlatformPaths = mockk {
        every { applicationDataDirectory } returns directory.resolve("state")
        every { resolveApplicationPath(any(), any()) } answers { Path.of(firstArg<String>()).toAbsolutePath().normalize() }
    }

    private fun files(): FileSecurityService = FileSecurityService(
        ServerModeProperties(fileSecurity = ServerModeProperties.FileSecurityProps(
            allowedRoots = listOf(directory.resolve("uploads").toString()), maxFileSizeBytes = 1024)), paths())

    private fun source(name: String): Path {
        Files.createDirectories(directory.resolve("uploads"))
        return Files.writeString(directory.resolve("uploads").resolve(name), "original bytes for $name")
    }

    private fun message(id: Long) = TelegramMessage(id, 42, "Chat", "Sender", text = "sent", date = Instant.EPOCH)

    private fun receipt(result: io.modelcontextprotocol.spec.McpSchema.CallToolResult): Map<*, *> =
        (result.structuredContent() as Map<*, *>)["data"] as Map<*, *>

    @Test
    fun `real upload snapshots preserve filenames and replay identical media without another dispatch`() {
        val first = source("invoice.pdf")
        val second = source("second.pdf")
        val files = files()
        val observedPaths = mutableListOf<Path>()
        fun observe(path: String) {
            val staged = Path.of(path)
            assertTrue(staged.startsWith(directory.resolve("state/upload-snapshots")))
            assertTrue(staged.fileName.toString() in setOf("invoice.pdf", "second.pdf"))
            assertTrue(Files.readString(staged).startsWith("original bytes"))
            observedPaths.add(staged)
        }
        every { client.sendFile(any(), any(), any()) } answers { observe(secondArg()); message(100) }
        every { client.sendVoice(any(), any(), any(), any()) } answers { observe(secondArg()); message(100) }
        every { client.sendSticker(any(), any(), any()) } answers { observe(secondArg()); message(100) }
        every { client.sendAlbum(any(), any()) } answers {
            secondArg<List<dev.telegrammcp.server.model.AlbumItem>>().forEach { observe(it.filePath) }
            listOf(message(100), message(101))
        }
        SendOperationService(mockk { every { currentAccount() } returns "work" }, paths(), mapper).use { operations ->
            val cases: List<Pair<McpToolHandler, Map<String, Any>>> = listOf(
                SendFileTool(client, resolver, guardrails, files, guard, audit, mapper, metrics, operations) to
                    mapOf("chat_id" to 42, "file_path" to first.toString()),
                SendVoiceTool(client, resolver, guardrails, files, guard, audit, mapper, metrics, operations) to
                    mapOf("chat_id" to 42, "file_path" to first.toString()),
                SendStickerTool(client, resolver, guardrails, files, guard, audit, mapper, metrics, operations) to
                    mapOf("chat_id" to 42, "file_path" to first.toString()),
                SendAlbumTool(client, resolver, guardrails, files, guard, audit, mapper, metrics, operations) to
                    mapOf("chat_id" to 42, "items" to listOf(
                        mapOf("file_path" to first.toString(), "type" to "document"),
                        mapOf("file_path" to second.toString(), "type" to "document"))),
            )
            for ((tool, input) in cases) {
                val arguments = input + ("idempotency_key" to tool.definition().name())
                assertFalse(tool.executeChecked(exchange, arguments).isError, tool.definition().name())
                val replay = tool.executeChecked(exchange, arguments)
                assertFalse(replay.isError, "A fresh staging UUID must not conflict with ${tool.definition().name()} replay")
                assertEquals("SENT", receipt(replay)["status"])
                assertEquals(true, receipt(replay)["replayed"])
                verify(exactly = 1) { guard.checkPermission(tool.definition().name(), arguments + ("chat_id" to 42L)) }
            }
        }
        verify(exactly = 1) { client.sendFile(any(), any(), any()) }
        verify(exactly = 1) { client.sendVoice(any(), any(), any(), any()) }
        verify(exactly = 1) { client.sendSticker(any(), any(), any()) }
        verify(exactly = 1) { client.sendAlbum(any(), any()) }
        assertEquals(5, observedPaths.size)
        assertTrue(observedPaths.none { Files.exists(it) }, "Confirmed/replayed uploads must release their transient copies")
    }

    @Test
    fun `unknown file delivery replays UNKNOWN while retaining the original snapshot`() {
        val source = source("recording.ogg")
        val files = files()
        lateinit var dispatched: Path
        every { client.sendFile(any(), any(), any()) } answers {
            dispatched = Path.of(secondArg<String>())
            throw SendOutcomeUnknownException(42, cause = java.util.concurrent.TimeoutException())
        }
        SendOperationService(mockk { every { currentAccount() } returns "work" }, paths(), mapper).use { operations ->
            val tool = SendFileTool(client, resolver, guardrails, files, guard, audit, mapper, metrics, operations)
            val arguments = mapOf("chat_id" to 42, "file_path" to source.toString(), "idempotency_key" to "one-file")
            assertTrue(tool.executeChecked(exchange, arguments).isError)
            assertTrue(Files.exists(dispatched))
            val replay = tool.executeChecked(exchange, arguments)
            assertFalse(replay.isError)
            assertEquals("UNKNOWN", receipt(replay)["status"])
            assertEquals(true, receipt(replay)["replayed"])
            assertTrue(Files.exists(dispatched), "An unresolved send still owns its original bytes")
            verify(exactly = 1) { client.sendFile(any(), any(), any()) }
            verify(exactly = 1) { guard.checkPermission("send_file", arguments + ("chat_id" to 42L)) }
        }
    }

    private fun retainedCopies(): List<Path> {
        val root = directory.resolve("state/upload-snapshots")
        if (!Files.exists(root)) return emptyList()
        return Files.walk(root).use { entries ->
            entries.filter { Files.isRegularFile(it) && it.fileName.toString() !in setOf(".store.lock", ".lease") }.toList()
        }
    }

    private fun realGuard(cap: Int): Pair<AntiSpamGuardService, OperationGuardService> {
        val props = AntiSpamProperties(globalDailySendCap = cap, overridesFile = null)
        val spam = AntiSpamGuardService(props, metrics, AntiSpamPolicyService(props), platformPaths = paths())
        return spam to OperationGuardService(ServerModeProperties(readOnly = false), spam)
    }

    /** Runs [check] for single and album uploads, each with and without an idempotency key. */
    private fun forEachUpload(guard: OperationGuardService, check: (McpToolHandler, Map<String, Any>, Int, String) -> Unit) {
        val file = source("full.bin")
        Files.write(file, ByteArray(1024))
        SendOperationService(mockk { every { currentAccount() } returns "work" }, paths(), mapper).use { operations ->
            val single = SendFileTool(client, resolver, guardrails, files(), guard, audit, mapper, metrics, operations)
            val album = SendAlbumTool(client, resolver, guardrails, files(), guard, audit, mapper, metrics, operations)
            val item = mapOf("file_path" to file.toString(), "type" to "document")
            for (keyed in listOf(false, true)) {
                fun withKey(input: Map<String, Any>, key: String) = if (keyed) input + ("idempotency_key" to key) else input
                check(single, withKey(mapOf("chat_id" to 42, "file_path" to file.toString()), "file"), 1, "send_file keyed=$keyed")
                check(album, withKey(mapOf("chat_id" to 42, "items" to listOf(item, item)), "album"), 2, "send_album keyed=$keyed")
            }
        }
    }

    @Test
    fun `uploads rejected by the anti-spam guard leave no staged copy and keep the snapshot budget free`() {
        val (spam, guard) = realGuard(cap = 1)
        spam.check("send_message", mapOf("chat_id" to 1L, "text" to "uses the cap"))
        forEachUpload(guard) { tool, arguments, _, label ->
            // One more full-size attempt than the shared budget of four files could retain.
            repeat(5) {
                val result = tool.executeChecked(exchange, arguments)
                assertTrue(result.isError)
                val text = (result.content.first() as McpSchema.TextContent).text()
                assertTrue(text.contains("account-wide daily send cap"), "$label attempt $it: $text")
                assertEquals(emptyList(), retainedCopies(), label)
            }
        }
    }

    @Test
    fun `an unreadable counter leaves no staged copy`() {
        val (_, guard) = realGuard(cap = 5)
        val counter = AntiSpamDailySendStore(paths()).stateFileFor("default")
        Files.createDirectories(counter.parent)
        Files.writeString(counter, "{broken")
        forEachUpload(guard) { tool, arguments, _, label ->
            val result = tool.executeChecked(exchange, arguments)
            assertTrue((result.content.first() as McpSchema.TextContent).text().contains("could not be read"), label)
            assertEquals(emptyList(), retainedCopies(), label)
        }
    }

    /**
     * Resolving `self` opens the private chat, which counts as a dispatched write,
     * so the guard's timeout is then not retryable. The upload itself still never started.
     */
    @Test
    fun `a deadline or cancellation during admission leaves no staged copy`() {
        val (_, guard) = realGuard(cap = 5)
        every { resolver.resolve(any<Any>()) } answers { ToolCallDeadline.markWriteDispatched(); 42L }
        val counterDirectory = Files.createDirectories(AntiSpamDailySendStore(paths()).stateFileFor("default").parent)
        FileChannel.open(counterDirectory.resolve("store.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                forEachUpload(guard) { tool, arguments, _, label ->
                    val late = ToolCallDeadline.run(Duration.ofMillis(300)) { tool.executeChecked(exchange, arguments) }
                    assertTrue((late.content.first() as McpSchema.TextContent).text().contains("deadline ran out"), label)
                    assertEquals(emptyList(), retainedCopies(), "$label deadline")

                    val key = "staged-upload-cancel"
                    McpCallCancellation.bind(key)
                    try {
                        McpCallCancellation.cancel(key)
                        val cancelled = ToolCallDeadline.run { tool.executeChecked(exchange, arguments) }
                        assertTrue((cancelled.content.first() as McpSchema.TextContent).text().contains("cancelled before dispatch"), label)
                    } finally {
                        McpCallCancellation.unbind()
                    }
                    assertEquals(emptyList(), retainedCopies(), "$label cancellation")
                }
            }
        }
    }

    @Test
    fun `an admitted upload with an unknown outcome still keeps every staged copy`() {
        // Not sent itself, but an earlier write of the same send was: exactly the ambiguous case.
        val failures = listOf(
            SendOutcomeUnknownException(42, cause = TimeoutException()),
            TelegramTimeoutException("SendMessage", TelegramTimeoutException.Reason.TOOL_DEADLINE,
                requestSent = false, retryable = false, waitedMillis = 1),
        )
        for ((round, failure) in failures.withIndex()) {
            val (_, guard) = realGuard(cap = 100)
            every { client.sendFile(any(), any(), any()) } throws failure
            every { client.sendAlbum(any(), any()) } throws failure
            forEachUpload(guard) { tool, arguments, copies, label ->
                val fresh = if ("idempotency_key" in arguments) arguments + ("idempotency_key" to "round-$round-$copies") else arguments
                assertTrue(tool.executeChecked(exchange, fresh).isError)
                assertEquals(copies, retainedCopies().size, "$label after ${failure.javaClass.simpleName}")
                Files.walk(directory.resolve("state/upload-snapshots")).use { entries ->
                    entries.sorted(Comparator.reverseOrder()).forEach(Files::delete)
                }
            }
        }
    }
}

package dev.telegrammcp.server.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.config.ServerModeProperties
import dev.telegrammcp.server.exception.AccountAccessDeniedException
import dev.telegrammcp.server.exception.AntiSpamException
import dev.telegrammcp.server.exception.ChatNotAllowedException
import dev.telegrammcp.server.exception.ConfirmationRequiredException
import dev.telegrammcp.server.exception.FileSecurityException
import dev.telegrammcp.server.exception.GuardrailViolationException
import dev.telegrammcp.server.exception.ReadOnlyModeException
import dev.telegrammcp.server.client.ToolCallDeadline
import dev.telegrammcp.server.model.AuditCategory
import dev.telegrammcp.server.model.AuditOutcome
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.modelcontextprotocol.spec.McpSchema
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.UserPrincipal
import java.nio.file.spi.FileSystemProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readText
import kotlin.streams.asSequence
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuditServiceTest {

    private lateinit var meterRegistry: SimpleMeterRegistry
    private val objectMapper = jacksonObjectMapper().findAndRegisterModules()

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        meterRegistry = SimpleMeterRegistry()
    }

    private fun auditService(
        enabled: Boolean = true,
        logArguments: Boolean = false,
        auditFile: String = "",
        maxFileSizeBytes: Long = ServerModeProperties.AuditProps.DEFAULT_MAX_FILE_SIZE_BYTES,
        maxFiles: Int = ServerModeProperties.AuditProps.DEFAULT_MAX_FILES,
        platformPaths: PlatformPaths = PlatformPaths(),
    ): AuditService {
        return AuditService(
            props = ServerModeProperties(
                audit = ServerModeProperties.AuditProps(
                    enabled = enabled,
                    logArguments = logArguments,
                    file = auditFile,
                    maxFileSizeBytes = maxFileSizeBytes,
                    maxFiles = maxFiles,
                ),
            ),
            meterRegistry = meterRegistry,
            objectMapper = objectMapper,
            platformPaths = platformPaths,
        )
    }

    @Test
    fun `records audit entry on success`() {
        val service = auditService()

        service.record(
            toolName = "send_message",
            arguments = mapOf("chat_id" to 42, "text" to "hello"),
            outcome = AuditOutcome.SUCCESS,
            durationMs = 100,
        )

        val entries = service.getRecentEntries()
        assertEquals(1, entries.size)
        assertEquals("send_message", entries[0].toolName)
        assertEquals(AuditCategory.SEND_MESSAGE, entries[0].category)
        assertEquals(AuditOutcome.SUCCESS, entries[0].outcome)
        assertEquals(100L, entries[0].durationMs)
    }

    @Test
    fun `records audit entry on error`() {
        val service = auditService()

        service.record(
            toolName = "get_history",
            outcome = AuditOutcome.ERROR,
            error = "Chat not found",
        )

        val entries = service.getRecentEntries()
        assertEquals(1, entries.size)
        assertEquals(AuditOutcome.ERROR, entries[0].outcome)
        assertEquals("Tool execution failed; see application logs", entries[0].errorMessage)
    }

    @Test
    fun `classifies policy exceptions consistently`() {
        assertEquals(
            AuditOutcome.BLOCKED_READONLY,
            AuditService.outcomeFor(ReadOnlyModeException("send_message")),
        )
        assertEquals(
            AuditOutcome.BLOCKED_CONFIRMATION,
            AuditService.outcomeFor(ConfirmationRequiredException("delete_message", "destructive")),
        )
        assertEquals(
            AuditOutcome.BLOCKED_ANTISPAM,
            AuditService.outcomeFor(AntiSpamException("send_message", "rate limit")),
        )
        listOf(
            GuardrailViolationException("unsafe input"),
            AccountAccessDeniedException("private"),
            ChatNotAllowedException(42),
            FileSecurityException("outside allowed roots"),
        ).forEach { error ->
            assertEquals(AuditOutcome.BLOCKED_GUARDRAIL, AuditService.outcomeFor(error))
        }
        assertEquals(AuditOutcome.ERROR, AuditService.outcomeFor(IllegalStateException("boom")))
    }

    @Test
    fun `does not record when disabled`() {
        val service = auditService(enabled = false)

        service.record("send_message")

        val entries = service.getRecentEntries()
        assertTrue(entries.isEmpty())
    }

    @Test
    fun `omits every argument value when logArguments is false`() {
        val service = auditService(logArguments = false)

        service.record(
            toolName = "send_message",
            arguments = mapOf(
                "chat_id" to "@private_contact",
                "query" to "private message fragment",
                "text" to "secret stuff",
                "token" to "abc123",
            ),
        )

        assertTrue(service.getRecentEntries().single().arguments.isEmpty())
    }

    @Test
    fun `redacts password fields when logArguments is true`() {
        val service = auditService(logArguments = true)

        service.record(
            toolName = "send_message",
            arguments = mapOf("chat_id" to 42, "password" to "secret123"),
        )

        val entries = service.getRecentEntries()
        assertEquals("***REDACTED***", entries[0].arguments["password"])
    }

    @Test
    fun `redacts sensitive keys nested in object and array arguments`() {
        val service = auditService(logArguments = true)

        service.record(
            toolName = "send_message",
            arguments = mapOf(
                "chat_id" to 42,
                "options" to mapOf(
                    "bot_token" to "123:abc",
                    "proxyPassword" to "hunter2",
                    "label" to "kept",
                ),
                "recipients" to listOf(
                    mapOf("phone_number" to "+15551234567", "name" to "kept-too"),
                ),
            ),
        )

        val entry = service.getRecentEntries().first()
        @Suppress("UNCHECKED_CAST")
        val options = entry.arguments["options"] as Map<String, Any>
        assertEquals("***REDACTED***", options["bot_token"])
        assertEquals("***REDACTED***", options["proxyPassword"])
        assertEquals("kept", options["label"])

        @Suppress("UNCHECKED_CAST")
        val recipient = (entry.arguments["recipients"] as List<Map<String, Any>>).first()
        assertEquals("***REDACTED***", recipient["phone_number"])
        assertEquals("kept-too", recipient["name"])
    }

    @Test
    fun `increments metrics counter`() {
        val service = auditService()

        service.record("send_message", outcome = AuditOutcome.SUCCESS)
        service.record("send_message", outcome = AuditOutcome.SUCCESS)
        service.record("get_history", outcome = AuditOutcome.ERROR, error = "fail")

        val sendCounter = meterRegistry.counter(
            "mcp.audit.operations",
            "tool", "send_message",
            "category", AuditCategory.SEND_MESSAGE.name,
            "outcome", AuditOutcome.SUCCESS.name,
        )
        assertEquals(2.0, sendCounter.count())
    }

    @Test
    fun `ring buffer limits entries to 1000`() {
        val service = auditService()

        repeat(1050) { i ->
            service.record("get_history", arguments = mapOf("i" to i))
        }

        val entries = service.getRecentEntries(2000)
        assertEquals(1000, entries.size)
    }

    @Test
    fun `newest entries come first`() {
        val service = auditService(logArguments = true)

        service.record("get_history", arguments = mapOf("chat_id" to 1))
        service.record("send_message", arguments = mapOf("chat_id" to 2))

        val entries = service.getRecentEntries()
        assertEquals("send_message", entries[0].toolName)
        assertEquals("get_history", entries[1].toolName)
    }

    @Test
    fun `appends redacted entries to the configured durable JSONL file`() {
        val target = tempDir.resolve("nested").resolve("telegram-audit.jsonl")
        val service = auditService(logArguments = true, auditFile = target.toString())

        service.record(
            "send_message",
            arguments = mapOf("chat_id" to 42, "text" to "test", "api_token" to "secret"),
        )

        val lines = Files.readAllLines(target)
        assertEquals(1, lines.size)
        val payload = objectMapper.readTree(lines.single())
        assertEquals("send_message", payload["toolName"].asText())
        assertEquals("***REDACTED***", payload["arguments"]["api_token"].asText())
        assertEquals("test", payload["arguments"]["text"].asText())
    }

    @Test
    fun `durable JSONL omits identifiers and queries unless arguments are enabled`() {
        val target = tempDir.resolve("audit-no-arguments.jsonl")
        val service = auditService(logArguments = false, auditFile = target.toString())

        service.record(
            "search_global",
            arguments = mapOf(
                "chat_id" to "@private_contact",
                "query" to "private message fragment",
            ),
            outcome = AuditOutcome.ERROR,
            error = "Could not read @private_contact while searching private message fragment",
        )

        val durableText = Files.readString(target)
        val payload = objectMapper.readTree(durableText)
        assertEquals(0, payload["arguments"].size())
        assertTrue("@private_contact" !in durableText)
        assertTrue("private message fragment" !in durableText)
    }

    @Test
    fun `durable errors redact recognized secret argument values when argument logging is enabled`() {
        val target = tempDir.resolve("audit-redacted-error.jsonl")
        val service = auditService(logArguments = true, auditFile = target.toString())

        service.record(
            "send_message",
            arguments = mapOf("api_token" to "super-secret-value"),
            outcome = AuditOutcome.ERROR,
            error = "Remote rejected super-secret-value",
        )

        val durableText = Files.readString(target)
        assertTrue("super-secret-value" !in durableText)
        assertTrue("***REDACTED***" in durableText)
    }

    @Test
    fun `durable audit refuses a symbolic-link target`() {
        val realTarget = tempDir.resolve("real-audit.jsonl")
        val linkTarget = tempDir.resolve("linked-audit.jsonl")
        Files.writeString(realTarget, "")
        val linkCreated = runCatching {
            Files.createSymbolicLink(linkTarget, realTarget)
        }.isSuccess
        assumeTrue(linkCreated, "Symbolic links are unavailable for this test user")
        val service = auditService(auditFile = linkTarget.toString())

        service.record("get_history")

        assertEquals("", Files.readString(realTarget))
        assertEquals(
            1.0,
            meterRegistry.counter("mcp.audit.durable_write_failures").count(),
        )
    }

    @Test
    fun `dispatch fallback records handlers that do not audit themselves`() {
        val service = auditService()

        service.executeWithFallbackAudit("get_history", mapOf("chat_id" to 42)) {
            McpSchema.CallToolResult.builder().addTextContent("ok").isError(false).build()
        }

        assertEquals(listOf("get_history"), service.getRecentEntries().map { it.toolName })
    }

    @Test
    fun `dispatch fallback does not duplicate a handler audit entry`() {
        val service = auditService()

        service.executeWithFallbackAudit("send_message", mapOf("chat_id" to 42)) {
            service.record("send_message", outcome = AuditOutcome.SUCCESS)
            McpSchema.CallToolResult.builder().addTextContent("ok").isError(false).build()
        }

        assertEquals(1, service.getRecentEntries().size)
    }

    @Test
    fun `verbose audit excludes all reply and widget contents even on denial`() {
        val service = auditService(logArguments = true)
        for (tool in listOf("prepare_reply", "validate_widget")) {
            service.record(tool, mapOf("text" to "hidden", "html" to "hidden", "chat_data" to "hidden"),
                outcome = AuditOutcome.ERROR, error = "hidden")
        }
        assertEquals(2, service.getRecentEntries().size)
        assertTrue(service.getRecentEntries().all { it.arguments.isEmpty() && "hidden" !in it.errorMessage.orEmpty() })
    }

    @Test
    fun `a denied private call keeps its policy reason and names the client`() {
        val service = auditService(logArguments = true)
        service.record("prepare_reply", mapOf("text" to "hidden"), outcome = AuditOutcome.BLOCKED_ANTISPAM, error = "hidden")
        val entry = service.getRecentEntries().single()
        assertEquals("Blocked by anti-spam policy", entry.errorMessage)
        assertEquals("stdio", entry.client)
    }

    @Test
    fun `shipped default never rotates or deletes even when audit log exceeds 50 MiB`() {
        val target = tempDir.resolve("shipped-default-oversized.jsonl")
        val oversizedBytes = 50L * 1024L * 1024L + 64L
        java.io.RandomAccessFile(target.toFile(), "rw").use { raf ->
            raf.setLength(oversizedBytes)
        }
        val service = auditService(auditFile = target.toString())

        service.record("get_history")
        service.record("send_message")

        assertFalse(Files.exists(AuditService.rotatedFile(target, 1)), "Shipped default must not rotate")
        assertFalse(Files.exists(AuditService.auditLockFile(target)), "Shipped default must not create a lock file")
        assertTrue(Files.size(target) > oversizedBytes, "Shipped default must keep appending without truncating or deleting")
    }

    @Test
    fun `existing oversized audit log is rotated on next write when 50 MiB limit is enabled`() {
        val target = tempDir.resolve("oversized-50mib.jsonl")
        val limit = 50L * 1024L * 1024L
        val oversizedBytes = limit + 64L
        java.io.RandomAccessFile(target.toFile(), "rw").use { raf ->
            raf.setLength(oversizedBytes)
        }
        val service = auditService(auditFile = target.toString(), maxFileSizeBytes = limit)

        service.record("get_history")

        val rotated = target.resolveSibling("${target.fileName}.1")
        assertTrue(Files.exists(rotated), "Existing oversized audit log should be rotated to .1 on next write")
        assertEquals(oversizedBytes, Files.size(rotated), "Existing oversized audit log must be rotated intact, not truncated")
        val activeLines = Files.readAllLines(target)
        assertEquals(1, activeLines.size)
        assertEquals("get_history", objectMapper.readTree(activeLines.single())["toolName"].asText())
    }

    @Test
    fun `audit rotation settings default to off and 10 files and validate at startup`() {
        val defaults = ServerModeProperties.AuditProps()
        assertEquals(0L, defaults.maxFileSizeBytes)
        assertEquals(10, defaults.maxFiles)

        assertThrows<IllegalArgumentException> {
            ServerModeProperties.AuditProps(maxFileSizeBytes = -1)
        }
        assertThrows<IllegalArgumentException> {
            ServerModeProperties.AuditProps(maxFiles = -1)
        }
        assertThrows<IllegalArgumentException> {
            ServerModeProperties.AuditProps(maxFileSizeBytes = 1024, maxFiles = 0)
        }
        // Disabled mode allows maxFiles = 0 or any non-negative count.
        assertEquals(0L, ServerModeProperties.AuditProps(maxFileSizeBytes = 0, maxFiles = 0).maxFileSizeBytes)

        // Verify Spring Boot property binding fails startup on invalid settings.
        val invalidBinder = Binder(
            MapConfigurationPropertySource(
                mapOf(
                    "server-mode.audit.max-file-size-bytes" to "1024",
                    "server-mode.audit.max-files" to "0",
                ),
            ),
        )
        assertThrows<BindException> {
            invalidBinder.bind("server-mode", ServerModeProperties::class.java).get()
        }
    }

    @Test
    fun `rotates before an append that would exceed the exact byte boundary`() {
        val fixedClock = java.time.Clock.fixed(
            java.time.Instant.parse("2026-01-01T00:00:00.123456789Z"),
            java.time.ZoneOffset.UTC,
        )
        val probe = tempDir.resolve("probe.jsonl")
        val probeService = auditService(logArguments = true, auditFile = probe.toString(), maxFileSizeBytes = 0)
            .apply { clock = fixedClock }
        probeService.record("get_history", arguments = mapOf("seq" to "100"), durationMs = 10)
        val recordBytes = Files.size(probe)
        assertTrue(recordBytes > 0)

        // Exact boundary: limit == 2 * recordBytes -> 2 records fit exactly with zero rotation;
        // 3rd record would exceed limit -> rotates BEFORE append.
        val exactFit = tempDir.resolve("exact-fit.jsonl")
        val fitService = auditService(
            logArguments = true,
            auditFile = exactFit.toString(),
            maxFileSizeBytes = recordBytes * 2,
            maxFiles = 3,
        ).apply { clock = fixedClock }

        fitService.record("get_history", arguments = mapOf("seq" to "101"), durationMs = 10)
        assertEquals(recordBytes, Files.size(exactFit))
        assertFalse(Files.exists(AuditService.rotatedFile(exactFit, 1)))

        fitService.record("get_history", arguments = mapOf("seq" to "102"), durationMs = 10)
        assertEquals(recordBytes * 2, Files.size(exactFit), "Appending right up to the exact limit must not rotate")
        assertFalse(Files.exists(AuditService.rotatedFile(exactFit, 1)))
        assertEquals(listOf("101", "102"), readSeqs(exactFit))

        fitService.record("get_history", arguments = mapOf("seq" to "103"), durationMs = 10)
        val rotated1 = AuditService.rotatedFile(exactFit, 1)
        assertTrue(Files.exists(rotated1), "Exceeding limit must rotate BEFORE append")
        assertEquals(recordBytes * 2, Files.size(rotated1))
        assertEquals(listOf("101", "102"), readSeqs(rotated1))
        assertEquals(recordBytes, Files.size(exactFit))
        assertEquals(listOf("103"), readSeqs(exactFit))

        // 1 byte tighter: limit == 2 * recordBytes - 1 -> 2nd record exceeds limit by 1 byte and rotates before append.
        val oneByteOver = tempDir.resolve("one-byte-over.jsonl")
        val tightService = auditService(
            logArguments = true,
            auditFile = oneByteOver.toString(),
            maxFileSizeBytes = recordBytes * 2 - 1,
            maxFiles = 3,
        ).apply { clock = fixedClock }

        tightService.record("get_history", arguments = mapOf("seq" to "201"), durationMs = 10)
        assertFalse(Files.exists(AuditService.rotatedFile(oneByteOver, 1)))
        tightService.record("get_history", arguments = mapOf("seq" to "202"), durationMs = 10)
        assertTrue(Files.exists(AuditService.rotatedFile(oneByteOver, 1)))
        assertEquals(listOf("201"), readSeqs(AuditService.rotatedFile(oneByteOver, 1)))
        assertEquals(listOf("202"), readSeqs(oneByteOver))

        // Overflow-safe boundary check at Long.MAX_VALUE.
        val maxService = auditService(auditFile = exactFit.toString(), maxFileSizeBytes = Long.MAX_VALUE)
        assertFalse(maxService.shouldRotate(Long.MAX_VALUE - 10, 10))
        assertTrue(maxService.shouldRotate(Long.MAX_VALUE - 10, 11))
        assertFalse(maxService.shouldRotate(0L, Long.MAX_VALUE))
    }

    @Test
    fun `retention keeps newest N rotated files and only deletes exact rotation names`() {
        val target = tempDir.resolve("retention.jsonl")
        val probe = tempDir.resolve("retention-probe.jsonl")
        auditService(logArguments = true, auditFile = probe.toString(), maxFileSizeBytes = 0)
            .record("get_history", arguments = mapOf("seq" to "001"), durationMs = 1)
        // Limit fits 1 record so every subsequent record triggers a rotation.
        val limit = Files.size(probe) + 16L

        // Unrelated neighbours and an older stale rotation from a previously higher maxFiles.
        val backup = Files.writeString(tempDir.resolve("retention.jsonl.backup"), "keep backup")
        val zero = Files.writeString(tempDir.resolve("retention.jsonl.0"), "keep zero")
        val padded = Files.writeString(tempDir.resolve("retention.jsonl.01"), "keep padded")
        val otherLog = Files.writeString(tempDir.resolve("other.jsonl.1"), "keep other")
        val staleOld = Files.writeString(tempDir.resolve("retention.jsonl.4"), "stale old rotation")

        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = limit,
            maxFiles = 3,
        )

        for (i in 1..6) {
            service.record("get_history", arguments = mapOf("seq" to "%03d".format(i)), durationMs = 1)
        }

        assertEquals(listOf("006"), readSeqs(target))
        assertEquals(listOf("005"), readSeqs(AuditService.rotatedFile(target, 1)))
        assertEquals(listOf("004"), readSeqs(AuditService.rotatedFile(target, 2)))
        assertEquals(listOf("003"), readSeqs(AuditService.rotatedFile(target, 3)))
        assertFalse(Files.exists(staleOld), "Stale exact-name rotation beyond maxFiles should be pruned")
        assertFalse(Files.exists(AuditService.rotatedFile(target, 5)))

        // Non-rotation neighbours must never be touched.
        assertEquals("keep backup", Files.readString(backup))
        assertEquals("keep zero", Files.readString(zero))
        assertEquals("keep padded", Files.readString(padded))
        assertEquals("keep other", Files.readString(otherLog))

        // Rotated files and lock file keep owner-only permissions on POSIX.
        for (path in listOf(target, AuditService.rotatedFile(target, 1), AuditService.rotatedFile(target, 2), AuditService.auditLockFile(target))) {
            assertPosixOwnerOnlyPermissions(path)
        }
    }

    @Test
    fun `oversized existing file is rotated intact on next write and oversized single record is still written`() {
        val target = tempDir.resolve("oversized-small.jsonl")
        val existingContent = "{\"legacy\":\"oversized-existing-entry-that-exceeds-limit\"}\n"
        Files.writeString(target, existingContent)

        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 10L, // smaller than both existing file and any single new record
            maxFiles = 3,
        )

        service.record("get_history", arguments = mapOf("seq" to "first-big"), durationMs = 5)
        val rotated1 = AuditService.rotatedFile(target, 1)
        assertEquals(existingContent, Files.readString(rotated1), "Existing oversized file must be rotated intact")
        assertEquals(listOf("first-big"), readSeqs(target), "Oversized single record must still be written whole")

        service.record("get_history", arguments = mapOf("seq" to "second-big"), durationMs = 5)
        assertEquals(listOf("first-big"), readSeqs(AuditService.rotatedFile(target, 1)))
        assertEquals(existingContent, Files.readString(AuditService.rotatedFile(target, 2)))
        assertEquals(listOf("second-big"), readSeqs(target))
    }

    @Test
    fun `disabled mode with size 0 never rotates and creates no lock or rotated files`() {
        val target = tempDir.resolve("disabled-rotation.jsonl")
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 0L,
            maxFiles = 0,
        )

        repeat(20) { i ->
            service.record("get_history", arguments = mapOf("seq" to i.toString()), durationMs = 1)
        }

        assertEquals(20, Files.readAllLines(target).size)
        assertFalse(Files.exists(AuditService.rotatedFile(target, 1)))
        assertFalse(Files.exists(AuditService.auditLockFile(target)))
    }

    @Test
    fun `concurrent writers across threads and instances account for every record without loss splits or duplicates`() {
        val target = tempDir.resolve("concurrent-audit.jsonl")
        val serviceOne = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 2_400L,
            maxFiles = 100,
        )
        val serviceTwo = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 2_400L,
            maxFiles = 100,
        )

        val threads = 8
        val perThread = 35
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(threads)
        try {
            val futures = (0 until threads).map { t ->
                val svc = if (t % 2 == 0) serviceOne else serviceTwo
                executor.submit {
                    ready.countDown()
                    assertTrue(go.await(5, TimeUnit.SECONDS))
                    for (i in 0 until perThread) {
                        svc.record(
                            toolName = "get_history",
                            arguments = mapOf("seq" to "t$t-r$i"),
                            durationMs = i.toLong(),
                        )
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            futures.forEach { it.get(20, TimeUnit.SECONDS) }
        } finally {
            go.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }

        val allFiles = mutableListOf(target)
        var index = 1
        while (true) {
            val rotated = AuditService.rotatedFile(target, index)
            if (!Files.exists(rotated)) break
            allFiles.add(rotated)
            index++
        }
        assertTrue(allFiles.size > 2, "Expected multiple rotations under concurrent writes; got ${allFiles.size} file(s)")

        val observed = mutableListOf<String>()
        for (file in allFiles) {
            for (line in Files.readAllLines(file, StandardCharsets.UTF_8)) {
                val node = objectMapper.readTree(line)
                observed += node["arguments"]["seq"].asText()
            }
        }
        val expected = (0 until threads).flatMap { t -> (0 until perThread).map { i -> "t$t-r$i" } }.toSet()
        assertEquals(expected.size, observed.size, "No records may be lost or duplicated")
        assertEquals(expected, observed.toSet(), "Every concurrent record must appear intact")
        assertEquals(0.0, meterRegistry.counter("mcp.audit.durable_write_failures").count())
        assertEquals(0.0, meterRegistry.counter(AuditService.ROTATION_FAILURE_METRIC).count())
        assertEquals(0, AuditService.activeLocalLockCount())
    }

    @Test
    fun `cross-process lock file serializes rotation until external holder releases`() {
        val target = tempDir.resolve("cross-process.jsonl")
        val lockFile = AuditService.auditLockFile(target)
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 10L,
            maxFiles = 3,
        )
        service.record("get_history", arguments = mapOf("seq" to "before"), durationMs = 1)

        val writerStarted = CountDownLatch(1)
        val writerDone = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { external ->
                val heldLock = external.lock()
                val future = executor.submit {
                    writerStarted.countDown()
                    service.record("get_history", arguments = mapOf("seq" to "after"), durationMs = 1)
                    writerDone.countDown()
                }
                assertTrue(writerStarted.await(5, TimeUnit.SECONDS))
                // While external lock is held, the writer must wait instead of rotating concurrently.
                assertFalse(writerDone.await(150, TimeUnit.MILLISECONDS))
                assertFalse(Files.exists(AuditService.rotatedFile(target, 1)))
                // Release external lock -> writer acquires lock, rotates, and records cleanly.
                heldLock.release()
                future.get(5, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }

        assertEquals(listOf("before"), readSeqs(AuditService.rotatedFile(target, 1)))
        assertEquals(listOf("after"), readSeqs(target))
        assertEquals(0.0, meterRegistry.counter(AuditService.ROTATION_FAILURE_METRIC).count())
    }

    @Test
    fun `rotation-off write failure never truncates records appended by another process`() {
        val target = tempDir.resolve("no-truncate-default.jsonl")
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 0L, // shipped default: no cross-process lock
        )
        service.record("get_history", arguments = mapOf("seq" to "initial"), durationMs = 1)

        val peerLine = """{"toolName":"send_message","arguments":{"seq":"from-peer-process"}}""" + System.lineSeparator()
        val peerAppended = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        try {
            service.openAppendChannel = { path ->
                val delegate = FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
                InterceptingFileChannel(
                    delegate = delegate,
                    onWrite = {
                        // Simulate an independent process appending a complete record right before this write fails.
                        if (peerAppended.compareAndSet(false, true)) {
                            executor.submit {
                                FileChannel.open(target, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { peer ->
                                    val buf = ByteBuffer.wrap(peerLine.toByteArray(StandardCharsets.UTF_8))
                                    while (buf.hasRemaining()) peer.write(buf)
                                    peer.force(false)
                                }
                            }.get(5, TimeUnit.SECONDS)
                        }
                        throw IOException("simulated disk failure after peer appended")
                    },
                )
            }

            service.record("get_history", arguments = mapOf("seq" to "failing-local"), durationMs = 1)
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }

        assertEquals(1.0, meterRegistry.counter("mcp.audit.durable_write_failures").count())
        assertEquals(
            listOf("initial", "from-peer-process"),
            readSeqs(target),
            "Failed unlocked append must never truncate another process's committed record",
        )
    }

    @Test
    fun `lock-timeout unlocked fallback failure never truncates lock-holder records`() {
        val target = tempDir.resolve("no-truncate-fallback.jsonl")
        val lockFile = AuditService.auditLockFile(target)
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 10_000L,
            maxFiles = 3,
        ).apply {
            crossProcessLockTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(15)
        }
        service.record("get_history", arguments = mapOf("seq" to "initial"), durationMs = 1)

        val holderLine = """{"toolName":"send_message","arguments":{"seq":"from-lock-holder"}}""" + System.lineSeparator()
        val holderAppended = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        try {
            FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { lockHolder ->
                val held = lockHolder.lock()
                try {
                    service.openAppendChannel = { path ->
                        val delegate = FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
                        InterceptingFileChannel(
                            delegate = delegate,
                            onWrite = {
                                if (holderAppended.compareAndSet(false, true)) {
                                    executor.submit {
                                        FileChannel.open(target, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { other ->
                                            val buf = ByteBuffer.wrap(holderLine.toByteArray(StandardCharsets.UTF_8))
                                            while (buf.hasRemaining()) other.write(buf)
                                            other.force(false)
                                        }
                                    }.get(5, TimeUnit.SECONDS)
                                }
                                throw IOException("simulated fallback write failure")
                            },
                        )
                    }

                    service.record("get_history", arguments = mapOf("seq" to "fallback-failed"), durationMs = 1)
                } finally {
                    held.release()
                }
            }
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }

        assertEquals(1.0, meterRegistry.counter(AuditService.ROTATION_FAILURE_METRIC).count())
        assertEquals(1.0, meterRegistry.counter("mcp.audit.durable_write_failures").count())
        assertEquals(
            listOf("initial", "from-lock-holder"),
            readSeqs(target),
            "Failed unlocked fallback append must never truncate records written by the lock holder",
        )
        assertTrue(service.getRecentEntries().any { it.arguments["seq"] == "fallback-failed" })
    }

    @Test
    fun `unlocked fallback recovers when another process renames the active file before open`() {
        val target = tempDir.resolve("fallback-rename-race.jsonl")
        val lockFile = AuditService.auditLockFile(target)
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 10_000L,
            maxFiles = 3,
        ).apply {
            crossProcessLockTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(15)
        }
        service.record("get_history", arguments = mapOf("seq" to "before-rename"), durationMs = 1)

        val openAttempts = AtomicInteger()
        val beforeFirstOpen = CountDownLatch(1)
        val renamed = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { lockHolder ->
                val held = lockHolder.lock()
                try {
                    val rotator = executor.submit {
                        assertTrue(beforeFirstOpen.await(5, TimeUnit.SECONDS))
                        Files.move(target, AuditService.rotatedFile(target, 1), StandardCopyOption.REPLACE_EXISTING)
                        renamed.countDown()
                    }
                    service.openAppendChannel = { path ->
                        if (openAttempts.incrementAndGet() == 1) {
                            beforeFirstOpen.countDown()
                            assertTrue(renamed.await(5, TimeUnit.SECONDS))
                        }
                        FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
                    }

                    service.record("get_history", arguments = mapOf("seq" to "during-rename"), durationMs = 1)
                    rotator.get(5, TimeUnit.SECONDS)
                } finally {
                    held.release()
                }
            }
        } finally {
            beforeFirstOpen.countDown()
            renamed.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }

        assertEquals(1.0, meterRegistry.counter(AuditService.ROTATION_FAILURE_METRIC).count())
        assertEquals(0.0, meterRegistry.counter("mcp.audit.durable_write_failures").count())
        assertEquals(listOf("before-rename"), readSeqs(AuditService.rotatedFile(target, 1)))
        assertEquals(listOf("during-rename"), readSeqs(target))
    }

    @Test
    fun `locked partial write keeps written bytes and force failure keeps the complete line`() {
        val target = tempDir.resolve("locked-partial.jsonl")
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 100_000L,
            maxFiles = 3,
        )
        service.record("get_history", arguments = mapOf("seq" to "baseline"), durationMs = 1)
        val baselineSize = Files.size(target)

        // 1. Genuine partial write under exclusive lock with no concurrent append -> cleanly rewound to start.
        val wrotePrefix = AtomicBoolean(false)
        service.openAppendChannel = { path ->
            val delegate = FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
            InterceptingFileChannel(
                delegate = delegate,
                onWrite = { src ->
                    if (wrotePrefix.compareAndSet(false, true)) {
                        val partial = ByteArray(10)
                        src.get(partial)
                        delegate.write(ByteBuffer.wrap(partial))
                    } else {
                        throw IOException("simulated ENOSPC mid-record")
                    }
                },
            )
        }
        service.record("get_history", arguments = mapOf("seq" to "torn"), durationMs = 1)
        assertTrue(Files.size(target) > baselineSize, "Locked partial write must keep the bytes already written")

        // 2. Partial write where an independent channel appended after our partial bytes -> must NOT truncate peer bytes.
        val wrotePrefix2 = AtomicBoolean(false)
        val peerTail = """{"toolName":"send_message","arguments":{"seq":"peer-after-partial"}}""" + System.lineSeparator()
        service.openAppendChannel = { path ->
            val delegate = FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
            InterceptingFileChannel(
                delegate = delegate,
                onWrite = { src ->
                    if (wrotePrefix2.compareAndSet(false, true)) {
                        val partial = ByteArray(5)
                        src.get(partial)
                        val count = delegate.write(ByteBuffer.wrap(partial))
                        FileChannel.open(target, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { other ->
                            val buf = ByteBuffer.wrap(peerTail.toByteArray(StandardCharsets.UTF_8))
                            while (buf.hasRemaining()) other.write(buf)
                        }
                        count
                    } else {
                        throw IOException("simulated write failure after peer appended")
                    }
                },
            )
        }
        service.record("get_history", arguments = mapOf("seq" to "torn-with-peer"), durationMs = 1)
        assertTrue(
            Files.readString(target, StandardCharsets.UTF_8).contains("peer-after-partial"),
            "Must never truncate past bytes written by another process",
        )

        // 3. Full record written under lock, then force(false) fails -> complete line is preserved.
        val forceTarget = tempDir.resolve("locked-force-fail.jsonl")
        val forceService = auditService(
            logArguments = true,
            auditFile = forceTarget.toString(),
            maxFileSizeBytes = 100_000L,
            maxFiles = 3,
        )
        forceService.openAppendChannel = { path ->
            val delegate = FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
            InterceptingFileChannel(
                delegate = delegate,
                onForce = { throw IOException("simulated fsync failure after complete write") },
            )
        }
        forceService.record("get_history", arguments = mapOf("seq" to "complete-before-fsync"), durationMs = 1)
        assertEquals(listOf("complete-before-fsync"), readSeqs(forceTarget))
    }

    @Test
    fun `interrupted cross-process lock wait preserves interrupt flag and still appends record`() {
        val target = tempDir.resolve("interrupted-lock-wait.jsonl")
        val lockFile = AuditService.auditLockFile(target)
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 10_000L,
            maxFiles = 3,
        ).apply {
            crossProcessLockTimeoutNanos = TimeUnit.SECONDS.toNanos(30)
        }
        service.record("get_history", arguments = mapOf("seq" to "before-interrupt"), durationMs = 1)

        val interruptPreserved = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        try {
            FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { external ->
                val held = external.lock()
                try {
                    val future = executor.submit {
                        Thread.currentThread().interrupt()
                        service.record("get_history", arguments = mapOf("seq" to "while-interrupted"), durationMs = 1)
                        interruptPreserved.set(Thread.interrupted())
                    }
                    // Only a wait that ignores the interrupt runs into the 30 s lock timeout.
                    future.get(15, TimeUnit.SECONDS)
                } finally {
                    held.release()
                }
            }
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }

        assertTrue(interruptPreserved.get(), "Interrupted lock wait must preserve thread interrupt flag")
        assertEquals(1.0, meterRegistry.counter(AuditService.ROTATION_FAILURE_METRIC).count())
        assertEquals(0.0, meterRegistry.counter("mcp.audit.durable_write_failures").count())
        assertEquals(listOf("before-interrupt", "while-interrupted"), readSeqs(target))
    }

    @Test
    fun `rotation failure logs counts metric and still appends record without failing`() {
        val target = tempDir.resolve("rotation-failure.jsonl")
        // Placing a directory at .1 forces rotation validation to fail deterministically on every OS.
        val blockingDir = Files.createDirectory(AuditService.rotatedFile(target, 1))
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 10L,
            maxFiles = 3,
        )

        service.record("get_history", arguments = mapOf("seq" to "r1"), durationMs = 1)
        service.record("get_history", arguments = mapOf("seq" to "r2"), durationMs = 1)

        assertTrue(Files.isDirectory(blockingDir), "Blocking non-file target must not be deleted")
        assertEquals(listOf("r1", "r2"), readSeqs(target), "Both records must still be appended to active file")
        assertEquals(1.0, meterRegistry.counter(AuditService.ROTATION_FAILURE_METRIC).count())
        assertEquals(0.0, meterRegistry.counter("mcp.audit.durable_write_failures").count())
    }

    @Test
    fun `rotation refuses a symbolic-link rotation target and preserves the record`() {
        val target = tempDir.resolve("symlink-rot.jsonl")
        val outside = Files.writeString(tempDir.resolve("outside.txt"), "do-not-overwrite")
        val linkTarget = AuditService.rotatedFile(target, 1)
        val linkCreated = runCatching { Files.createSymbolicLink(linkTarget, outside) }.isSuccess
        assumeTrue(linkCreated, "Symbolic links are unavailable for this test user")

        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 10L,
            maxFiles = 3,
        )
        service.record("get_history", arguments = mapOf("seq" to "r1"), durationMs = 1)
        service.record("get_history", arguments = mapOf("seq" to "r2"), durationMs = 1)

        assertEquals("do-not-overwrite", Files.readString(outside))
        assertEquals(listOf("r1", "r2"), readSeqs(target))
        assertEquals(1.0, meterRegistry.counter(AuditService.ROTATION_FAILURE_METRIC).count())
    }

    @Test
    fun `symlink refusal protects active log rotation targets and lock file on every platform`() {
        // 1. Active log flagged as symlink -> refused, no lock created, durable_write_failures incremented.
        val activeTarget = tempDir.resolve("sim-active.jsonl")
        Files.writeString(activeTarget, "")
        val activeService = auditService(auditFile = activeTarget.toString(), maxFileSizeBytes = 10L, maxFiles = 3)
        activeService.isSymbolicLinkCheck = { it == activeTarget.toAbsolutePath().normalize() }
        activeService.record("get_history")
        assertEquals("", Files.readString(activeTarget))
        assertFalse(Files.exists(AuditService.auditLockFile(activeTarget)))
        assertEquals(1.0, meterRegistry.counter("mcp.audit.durable_write_failures").count())

        // 2. Rotation target .2 flagged as symlink -> rotation aborted before moving .1, record still appended.
        val rotTarget = tempDir.resolve("sim-rot.jsonl")
        val rot1 = AuditService.rotatedFile(rotTarget, 1)
        val rot2 = AuditService.rotatedFile(rotTarget, 2)
        val rot3 = AuditService.rotatedFile(rotTarget, 3)
        Files.writeString(rot1, "{\"existing\":\"one\"}\n")
        Files.writeString(rot2, "{\"existing\":\"two\"}\n")
        Files.writeString(rot3, "{\"existing\":\"three\"}\n")
        val rotService = auditService(logArguments = true, auditFile = rotTarget.toString(), maxFileSizeBytes = 10L, maxFiles = 3)
        rotService.isSymbolicLinkCheck = { it == rot2.toAbsolutePath().normalize() }
        rotService.record("get_history", arguments = mapOf("seq" to "a1"), durationMs = 1)
        rotService.record("get_history", arguments = mapOf("seq" to "a2"), durationMs = 1)
        assertEquals("{\"existing\":\"three\"}\n", Files.readString(rot3), ".3 must not be overwritten when .2 fails validation")
        assertEquals(listOf("a1", "a2"), readSeqs(rotTarget))
        assertEquals(1.0, meterRegistry.counter(AuditService.ROTATION_FAILURE_METRIC).count())

        // 3. Lock file flagged as symlink -> rotation skipped with metric, record still appended safely.
        val lockTarget = tempDir.resolve("sim-lock.jsonl")
        val lockPath = AuditService.auditLockFile(lockTarget)
        val lockService = auditService(logArguments = true, auditFile = lockTarget.toString(), maxFileSizeBytes = 10L, maxFiles = 3)
        lockService.isSymbolicLinkCheck = { it == lockPath.toAbsolutePath().normalize() }
        lockService.record("get_history", arguments = mapOf("seq" to "l1"), durationMs = 1)
        assertEquals(listOf("l1"), readSeqs(lockTarget))
        assertEquals(2.0, meterRegistry.counter(AuditService.ROTATION_FAILURE_METRIC).count())
    }

    @Test
    fun `no audit file configured performs no disk IO`() {
        val paths = mockk<PlatformPaths>(relaxed = false)
        val service = auditService(auditFile = "   ", platformPaths = paths)

        service.record("get_history")
        service.record("send_message", outcome = AuditOutcome.ERROR, error = "boom")

        assertEquals(2, service.getRecentEntries().size)
        verify(exactly = 0) { paths.resolveApplicationPath(any(), any()) }
        verify(exactly = 0) { paths.applicationDataDirectory }
    }

    private fun readSeqs(file: Path): List<String> =
        Files.readAllLines(file, StandardCharsets.UTF_8).map { line ->
            objectMapper.readTree(line)["arguments"]["seq"].asText()
        }

    private fun assertPosixOwnerOnlyPermissions(path: Path) {
        val posix = Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            ?: return
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            posix.readAttributes().permissions(),
            "Expected 0600 permissions on $path",
        )
    }

    @Test
    fun `failed locked write keeps partial bytes instead of truncating`() {
        val target = tempDir.resolve("keep-partial.jsonl")
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 100_000L,
            maxFiles = 3,
        )
        service.record("get_history", arguments = mapOf("seq" to "baseline"), durationMs = 1)
        val baseline = Files.readAllBytes(target)
        val wrote = AtomicBoolean(false)
        service.openAppendChannel = { path ->
            val delegate = FileChannel.open(
                path,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
                LinkOption.NOFOLLOW_LINKS,
            )
            InterceptingFileChannel(
                delegate = delegate,
                onWrite = { src ->
                    if (wrote.compareAndSet(false, true)) {
                        val partial = "TORN!!!!".toByteArray(StandardCharsets.US_ASCII)
                        src.position(src.position() + partial.size)
                        delegate.write(ByteBuffer.wrap(partial))
                    } else {
                        throw IOException("simulated short write")
                    }
                },
            )
        }
        service.record("get_history", arguments = mapOf("seq" to "torn"), durationMs = 1)
        val after = Files.readAllBytes(target)
        assertTrue(after.size > baseline.size, "A failed write must leave its partial bytes in place")
        assertTrue(
            String(after, StandardCharsets.US_ASCII).contains("TORN!!!!"),
            "Partial bytes must not be truncated away",
        )
    }

    @Test
    fun `truncate cannot remove a peer record appended after the size check`() {
        val target = tempDir.resolve("peer-after-size.jsonl")
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 100_000L,
            maxFiles = 3,
        )
        service.record("get_history", arguments = mapOf("seq" to "baseline"), durationMs = 1)
        val peer = """{"toolName":"send_message","arguments":{"seq":"peer-after-size-check"}}""" +
            System.lineSeparator()
        val sizeCalls = AtomicInteger()
        val reportedSize = java.util.concurrent.atomic.AtomicLong(-1L)
        val wrote = AtomicBoolean(false)
        service.openAppendChannel = { path ->
            val delegate = FileChannel.open(
                path,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
                LinkOption.NOFOLLOW_LINKS,
            )
            InterceptingFileChannel(
                delegate = delegate,
                onWrite = { src ->
                    if (wrote.compareAndSet(false, true)) {
                        val partial = "PREFIX!!".toByteArray(StandardCharsets.US_ASCII)
                        src.position(src.position() + partial.size)
                        val count = delegate.write(ByteBuffer.wrap(partial))
                        reportedSize.set(delegate.size())
                        FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { other ->
                            val buf = ByteBuffer.wrap(peer.toByteArray(StandardCharsets.UTF_8))
                            while (buf.hasRemaining()) other.write(buf)
                        }
                        count
                    } else {
                        throw IOException("simulated failure after the size check can still rewind")
                    }
                },
                onSize = {
                    val call = sizeCalls.incrementAndGet()
                    val hidden = reportedSize.get()
                    if (call >= 2 && hidden >= 0L) hidden else delegate.size()
                },
            )
        }
        service.record("get_history", arguments = mapOf("seq" to "torn"), durationMs = 1)
        assertTrue(
            Files.readString(target).contains("peer-after-size-check"),
            "A rewind after a failed write must not delete another process's record",
        )
    }

    @Test
    fun `partial line does not swallow the next audit record`() {
        for (rotation in listOf(0L, 100_000L)) {
            val target = tempDir.resolve("partial-next-$rotation.jsonl")
            Files.writeString(target, """{"partial":true""")
            val service = auditService(
                logArguments = true,
                auditFile = target.toString(),
                maxFileSizeBytes = rotation,
                maxFiles = 3,
            )
            service.record("get_history", arguments = mapOf("seq" to "next"), durationMs = 1)
            val text = Files.readString(target)
            assertTrue(text.startsWith("""{"partial":true"""), text)
            val nextLine = text.lineSequence().firstOrNull { it.contains("\"seq\":\"next\"") }
            assertTrue(nextLine != null && "partial" !in nextLine, text)
        }
    }

    @Test
    fun `retry after a partial rotation does not evict an archive while a free slot exists`() {
        val target = tempDir.resolve("resume-shift.jsonl")
        Files.writeString(target, "ACTIVE-OVERSIZED\n")
        Files.writeString(AuditService.rotatedFile(target, 2), "ARCHIVE-A\n")
        Files.writeString(AuditService.rotatedFile(target, 3), "ARCHIVE-B\n")
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 10L,
            maxFiles = 3,
        )
        service.record("get_history", arguments = mapOf("seq" to "fresh"), durationMs = 1)
        val surviving = Files.list(tempDir).use { stream ->
            stream.filter { it.fileName.toString().startsWith("resume-shift.jsonl") }
                .sorted()
                .map { "${it.fileName}: ${Files.readString(it)}" }
                .toList()
                .joinToString("\n")
        }
        assertTrue("ARCHIVE-A" in surviving, surviving)
        assertTrue("ARCHIVE-B" in surviving, surviving)
        assertTrue("ACTIVE-OVERSIZED" in surviving, surviving)
        assertTrue("fresh" in surviving, surviving)
    }

    @Test
    fun `unlocked fallback recreates the active file when it disappears during preparation`() {
        val target = tempDir.resolve("prepare-race.jsonl")
        val lockFile = AuditService.auditLockFile(target)
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 10_000L,
            maxFiles = 3,
        ).apply { crossProcessLockTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(20) }
        service.record("get_history", arguments = mapOf("seq" to "before"), durationMs = 1)
        val presentChecks = AtomicInteger()
        service.isSymbolicLinkCheck = { path ->
            if (path.fileName?.toString() == target.fileName.toString() && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (presentChecks.incrementAndGet() == 3) {
                    Files.move(
                        path,
                        AuditService.rotatedFile(target, 1),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            }
            false
        }
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { holder ->
            holder.lock().use {
                service.record("get_history", arguments = mapOf("seq" to "during"), durationMs = 1)
            }
        }
        assertEquals(0.0, meterRegistry.counter("mcp.audit.durable_write_failures").count())
        val combined = listOf(target, AuditService.rotatedFile(target, 1))
            .filter { Files.exists(it) }
            .joinToString("\n") { Files.readString(it) }
        assertTrue("during" in combined, combined)
    }

    @Test
    fun `queued audit writers share one lock wait budget`() {
        // A wait is never shorter than its budget, so if every queued writer started its own, the last
        // one would need at least 3 budgets on any machine. With one shared budget all finish after
        // about 1, which leaves a whole budget of slack for a slow disk or scheduler below the limit.
        val budgetMs = 2_000L
        val target = tempDir.resolve("shared-budget.jsonl")
        val lockFile = AuditService.auditLockFile(target)
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 100_000L,
            maxFiles = 3,
        ).apply { crossProcessLockTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(budgetMs) }
        service.record("get_history", arguments = mapOf("seq" to "seed"), durationMs = 1)
        val ready = CountDownLatch(3)
        val go = CountDownLatch(1)
        val elapsedMs = LongArray(3)
        val executor = Executors.newFixedThreadPool(3)
        try {
            FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { holder ->
                holder.lock().use {
                    val futures = (0 until 3).map { index ->
                        executor.submit {
                            ready.countDown()
                            assertTrue(go.await(5, TimeUnit.SECONDS))
                            val started = System.nanoTime()
                            service.record("get_history", arguments = mapOf("seq" to "q$index"), durationMs = 1)
                            elapsedMs[index] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                        }
                    }
                    assertTrue(ready.await(5, TimeUnit.SECONDS))
                    go.countDown()
                    futures.forEach { it.get(30, TimeUnit.SECONDS) }
                }
            }
        } finally {
            go.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
        val slowest = elapsedMs.max()
        assertTrue(slowest < 2 * budgetMs, "slowest queued append took ${slowest}ms; elapsed=${elapsedMs.toList()}")
        assertTrue(elapsedMs.min() >= budgetMs, "the lock was not held for the whole budget; elapsed=${elapsedMs.toList()}")
        assertEquals(setOf("seed", "q0", "q1", "q2"), readSeqs(target).toSet())
    }

    @Test
    fun `audit lock wait respects the remaining tool deadline`() {
        val target = tempDir.resolve("tool-deadline.jsonl")
        val lockFile = AuditService.auditLockFile(target)
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 100_000L,
            maxFiles = 3,
        ).apply { crossProcessLockTimeoutNanos = TimeUnit.SECONDS.toNanos(30) }
        service.record("get_history", arguments = mapOf("seq" to "seed"), durationMs = 1)
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { holder ->
            holder.lock().use {
                val started = System.nanoTime()
                ToolCallDeadline.run(Duration.ofMillis(80)) {
                    service.record("get_history", arguments = mapOf("seq" to "within-deadline"), durationMs = 1)
                }
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                // Only a wait that ignores the 80 ms deadline runs into the 30 s budget.
                assertTrue(elapsedMs < 15_000, "audit lock wait ignored the tool deadline and took ${elapsedMs}ms")
            }
        }
        assertEquals(listOf("seed", "within-deadline"), readSeqs(target))
    }

    @Test
    fun `rotation off still appends when the tool deadline is already exhausted`() {
        val target = tempDir.resolve("rotation-off-deadline.jsonl")
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 0L,
        )
        ToolCallDeadline.run(Duration.ofNanos(1)) {
            Thread.sleep(5)
            service.record("get_history", arguments = mapOf("seq" to "still-written"), durationMs = 1)
        }
        assertEquals(listOf("still-written"), readSeqs(target))
        assertFalse(Files.exists(AuditService.auditLockFile(target)))
    }

    @Test
    fun `rotation never deletes an unrelated file whose name only matches under Kotlin ignoreCase`() {
        val target = tempDir.resolve("audit.jsonl")
        val archive1 = AuditService.rotatedFile(target, 1)
        val unrelatedDotlessI = tempDir.resolve("aud\u0131t.jsonl.2")
        Files.writeString(target, "ACTIVE-OVERSIZED\n")
        Files.writeString(archive1, "ARCHIVE-1\n")
        Files.writeString(unrelatedDotlessI, "UNRELATED-DOTLESS-I\n")

        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 10L,
            maxFiles = 1,
        )
        service.record("get_history", arguments = mapOf("seq" to "after"), durationMs = 1)

        assertTrue(
            Files.exists(unrelatedDotlessI),
            "Rotation must never delete an unrelated file matched only by Kotlin ignoreCase",
        )
        assertEquals("UNRELATED-DOTLESS-I\n", Files.readString(unrelatedDotlessI))
        assertEquals("ACTIVE-OVERSIZED\n", Files.readString(archive1))
        assertEquals(listOf("after"), readSeqs(target))
    }

    @Test
    fun `rotation preserves an archive whose name differs only by case`() {
        val probeLower = tempDir.resolve("ktm-case-probe-a")
        val probeUpper = tempDir.resolve("ktm-case-probe-A")
        Files.writeString(probeLower, "x")
        val ignoresCase = Files.exists(probeUpper)
        Files.deleteIfExists(probeLower)
        assumeTrue(ignoresCase, "Directory compares file names case-sensitively")

        val configured = tempDir.resolve("audit.jsonl")
        Files.writeString(tempDir.resolve("Audit.jsonl.1"), "CASE-ARCHIVE\n")
        Files.writeString(configured, "CURRENT-ACTIVE\n")
        val service = auditService(
            logArguments = true,
            auditFile = configured.toString(),
            maxFileSizeBytes = 10L,
            maxFiles = 2,
        )
        service.record("get_history", arguments = mapOf("seq" to "fresh"), durationMs = 1)
        val surviving = Files.list(tempDir).use { stream ->
            stream.filter { it.fileName.toString().contains("audit", ignoreCase = true) }
                .map { Files.readString(it) }
                .toList()
                .joinToString("\n")
        }
        assertTrue("CASE-ARCHIVE" in surviving, surviving)
        assertTrue("CURRENT-ACTIVE" in surviving, surviving)
    }

    @Test
    fun `parseRotationIndex matches only exact case-sensitive positive integers`() {
        assertEquals(1, AuditService.parseRotationIndex("audit.jsonl", "audit.jsonl.1"))
        assertEquals(null, AuditService.parseRotationIndex("audit.jsonl", "Audit.jsonl.1"))
        assertEquals(null, AuditService.parseRotationIndex("audit.jsonl", "aud\u0131t.jsonl.2"))
        assertEquals(null, AuditService.parseRotationIndex("audit.jsonl", "audit.jsonl.notes"))
        assertEquals(null, AuditService.parseRotationIndex("audit.jsonl", "audit.jsonl.0"))
    }

    @Test
    fun `owner-only permission failure is counted and the record is still written`() {
        val target = tempDir.resolve("perm-fail.jsonl")
        val service = auditService(
            logArguments = true,
            auditFile = target.toString(),
            maxFileSizeBytes = 0L,
        )
        service.ownerOnlyRestriction = { throw IOException("simulated chmod denial") }
        service.record("get_history", arguments = mapOf("seq" to "kept"), durationMs = 1)
        assertEquals(listOf("kept"), readSeqs(target))
        assertFalse(Files.exists(AuditService.auditLockFile(target)))
        assertEquals(1.0, meterRegistry.counter(AuditService.PERMISSION_FAILURE_METRIC).count())
        assertEquals(0.0, meterRegistry.counter("mcp.audit.durable_write_failures").count())
    }

    @Test
    fun `an ACL is never rewritten when the file owner is not the server account`() {
        // A file created from an elevated shell: BUILTIN\Administrators owns it and the
        // server account has access only through its own entry.
        val administrators = mockk<UserPrincipal>()
        val serverAccount = mockk<UserPrincipal>()
        val view = mockk<AclFileAttributeView>(relaxUnitFun = true)
        every { view.owner } returns administrators
        every { view.acl } returns listOf(administrators, serverAccount).map { principal ->
            AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(principal)
                .setPermissions(*AclEntryPermission.entries.toTypedArray())
                .build()
        }
        val path = mockk<Path>()
        val provider = mockk<FileSystemProvider>()
        every { path.fileSystem.provider() } returns provider
        every { provider.getFileAttributeView(path, PosixFileAttributeView::class.java, *anyVararg()) } returns null
        every { provider.getFileAttributeView(path, AclFileAttributeView::class.java, *anyVararg()) } returns view

        auditService().ownerOnlyRestriction(path)

        verify(exactly = 0) { view.acl = any() }
    }

    @Test
    fun `an existing Windows audit file keeps its ACL and stays writable after appends and rotation`() {
        val target = tempDir.resolve("existing-acl.jsonl")
        Files.writeString(target, "{\"arguments\":{\"seq\":\"old\"}}\n")
        assumeTrue(
            Files.getFileStore(target).supportsFileAttributeView(AclFileAttributeView::class.java),
            "Needs a file store with ACL support",
        )
        val view = Files.getFileAttributeView(target, AclFileAttributeView::class.java)
        // Reuse a principal from the ACL: account names depend on the Windows language.
        val principal = view.acl.map { it.principal() }.firstOrNull { it != view.owner } ?: view.owner
        val extraEntry = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(principal)
            .setPermissions(AclEntryPermission.READ_DATA)
            .build()
        view.acl = view.acl + extraEntry
        val before = view.acl
        assertTrue(extraEntry in before)

        auditService(logArguments = true, auditFile = target.toString(), maxFileSizeBytes = 0L)
            .record("get_history", arguments = mapOf("seq" to "appended"), durationMs = 1)
        assertEquals(before, view.acl)
        assertEquals(listOf("old", "appended"), readSeqs(target))

        // Every non-empty file exceeds this limit, so each record rotates first.
        val rotating = auditService(logArguments = true, auditFile = target.toString(), maxFileSizeBytes = 1L)
        rotating.record("get_history", arguments = mapOf("seq" to "second"), durationMs = 1)
        rotating.record("get_history", arguments = mapOf("seq" to "third"), durationMs = 1)

        val archive = AuditService.rotatedFile(target, 2)
        assertEquals(listOf("old", "appended"), readSeqs(archive))
        assertEquals(before, Files.getFileAttributeView(archive, AclFileAttributeView::class.java).acl)
        assertEquals(listOf("second"), readSeqs(AuditService.rotatedFile(target, 1)))
        assertEquals(listOf("third"), readSeqs(target))
        // Files the server created itself keep the access they inherit from the directory.
        val inherited = Files.createFile(tempDir.resolve("plain")).let {
            Files.getFileAttributeView(it, AclFileAttributeView::class.java).acl
        }
        for (created in listOf(target, AuditService.rotatedFile(target, 1), AuditService.auditLockFile(target))) {
            assertEquals(inherited, Files.getFileAttributeView(created, AclFileAttributeView::class.java).acl)
            Files.delete(created)
        }
        assertEquals(0.0, meterRegistry.counter(AuditService.PERMISSION_FAILURE_METRIC).count())
        assertEquals(0.0, meterRegistry.counter(AuditService.ROTATION_FAILURE_METRIC).count())
        assertEquals(0.0, meterRegistry.counter(AuditService.DURABLE_WRITE_FAILURE_METRIC).count())
    }

    @Test
    fun `every registered tool has an explicit audit category`() {
        val toolRoot = locateProjectRoot()
            .resolve(Paths.get("src", "main", "kotlin", "dev", "telegrammcp", "server", "tool"))
        val pattern = Regex("""const val TOOL_NAME = "([a-z0-9_]+)"""")
        val toolNames = Files.walk(toolRoot).use { stream ->
            stream.asSequence()
                .filter { it.toString().endsWith(".kt") }
                .flatMap { file -> pattern.findAll(file.readText()).map { it.groupValues[1] } }
                .toMutableSet()
        }.also {
            // This account-agnostic handler intentionally uses a literal name.
            it += "list_accounts"
        }

        val unclassified = toolNames.filter { AuditService.categoryFor(it) == AuditCategory.UNCLASSIFIED }
        assertTrue(unclassified.isEmpty(), "Tools without explicit audit categories: ${unclassified.sorted()}")
    }

    private class InterceptingFileChannel(
        private val delegate: FileChannel,
        private val onWrite: (ByteBuffer) -> Int = { delegate.write(it) },
        private val onForce: (Boolean) -> Unit = { delegate.force(it) },
        private val onSize: () -> Long = { delegate.size() },
    ) : FileChannel() {
        override fun read(dst: ByteBuffer): Int = delegate.read(dst)
        override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int): Long = delegate.read(dsts, offset, length)
        override fun write(src: ByteBuffer): Int = onWrite(src)
        override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int): Long = delegate.write(srcs, offset, length)
        override fun position(): Long = delegate.position()
        override fun position(newPosition: Long): FileChannel { delegate.position(newPosition); return this }
        override fun size(): Long = onSize()
        override fun truncate(size: Long): FileChannel { delegate.truncate(size); return this }
        override fun force(metaData: Boolean) = onForce(metaData)
        override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long = delegate.transferTo(position, count, target)
        override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long = delegate.transferFrom(src, position, count)
        override fun read(dst: ByteBuffer, position: Long): Int = delegate.read(dst, position)
        override fun write(src: ByteBuffer, position: Long): Int = delegate.write(src, position)
        override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer = delegate.map(mode, position, size)
        override fun lock(position: Long, size: Long, shared: Boolean): FileLock = delegate.lock(position, size, shared)
        override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock? = delegate.tryLock(position, size, shared)
        override fun implCloseChannel() = delegate.close()
    }

    private fun locateProjectRoot(): Path {
        var dir: Path? = Paths.get(System.getProperty("user.dir")).toAbsolutePath()
        while (dir != null) {
            if (Files.exists(dir.resolve("settings.gradle.kts"))) return dir
            dir = dir.parent
        }
        error("Project root not found upwards from ${System.getProperty("user.dir")}")
    }
}

package dev.telegrammcp.server.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.*
import dev.telegrammcp.server.exception.ChatNotAllowedException
import dev.telegrammcp.server.exception.TelegramBusyException
import dev.telegrammcp.server.exception.TelegramTimeoutException
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.config.McpSecurityProperties
import dev.telegrammcp.server.config.TelegramProperties
import dev.telegrammcp.server.tool.ToolError
import dev.telegrammcp.server.tool.executeChecked
import dev.telegrammcp.server.tool.task.ExportJobTool
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.*
import io.modelcontextprotocol.spec.McpSchema
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*

class ExportJobServiceTest {
    @TempDir lateinit var root: Path
    private val mapper = jacksonObjectMapper().findAndRegisterModules()
    private val client = mockk<TelegramClientService>()
    private val registry = TelegramAccountRegistry().apply {
        register(TelegramAccountRegistry.AccountHandle("default", client))
        register(TelegramAccountRegistry.AccountHandle("other", client))
    }
    private val accounts = TelegramAccountContext(registry)
    private val guard = GuardrailService(McpSecurityProperties(), TelegramProperties())
    private fun service(g: GuardrailService = guard, c: TelegramClientService = client): ExportJobService {
        val paths = mockk<PlatformPaths>()
        every { paths.applicationDataDirectory } answers { root }
        return ExportJobService(paths, mapper, accounts, c, g)
    }
    private fun message(id: Long) = TelegramMessage(id, 42, null, "Alice", text = "message $id", date = Instant.EPOCH)

    @Test fun `restart resumes exclusive cursor and short page does not imply complete`() = accounts.withAccount("default") {
        every { client.getHistory(42, 0, 0, 100) } returns listOf(message(300), message(200))
        every { client.getHistory(42, 200, 0, 100) } returns listOf(message(100))
        every { client.getHistory(42, 100, 0, 100) } returns emptyList()
        val first = service()
        val id = first.create(42).job.jobId
        assertEquals(0, first.operate(id, "status").job.pages)
        assertEquals("PAUSED", first.operate(id, "resume").job.status)
        val restarted = service()
        assertEquals(3L, restarted.operate(id, "resume").job.messageCount)
        assertEquals("COMPLETE", restarted.operate(id, "resume").job.status)
        assertEquals(listOf(300L, 200L), restarted.operate(id, "page", 0).messages.map { it.messageId })
        assertEquals(listOf(100L), restarted.operate(id, "page", 1).messages.map { it.messageId })
        verify(exactly = 1) { client.getHistory(42, 0, 0, 100) }
    }

    @Test fun `failed fetch keeps checkpoint and cancelled jobs cannot resume`() = accounts.withAccount("default") {
        every { client.getHistory(any(), any(), any(), any()) } throws IllegalStateException("timeout")
        val jobs = service()
        val id = jobs.create(42).job.jobId
        assertFailsWith<IllegalStateException> { jobs.operate(id, "resume") }
        assertEquals(0, service().operate(id, "status").job.pages)
        jobs.operate(id, "cancel")
        assertFailsWith<IllegalArgumentException> { jobs.operate(id, "resume") }
        assertEquals("DELETED", jobs.operate(id, "delete").job.status)
        assertFailsWith<IllegalArgumentException> { jobs.operate(id, "status") }
    }

    @Test fun `jobs are isolated by client account and current chat policy`() = accounts.withAccount("default") {
        val jobs = service()
        val id = jobs.create(42).job.jobId
        accounts.withAccount("other") { assertFailsWith<IllegalArgumentException> { jobs.operate(id, "status") } }
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken("other-client", null)
        try { assertFailsWith<IllegalArgumentException> { jobs.operate(id, "status") } }
        finally { SecurityContextHolder.clearContext() }
        val denied = mockk<GuardrailService>()
        every { denied.validateChatAccess(42) } throws IllegalArgumentException("revoked")
        for (action in listOf("status", "resume", "page", "cancel", "delete")) {
            assertFailsWith<IllegalArgumentException> { service(denied).operate(id, action, 0) }
        }
    }

    @Test fun `unexpected chat cannot be persisted`() = accounts.withAccount("default") {
        every { client.getHistory(any(), any(), any(), any()) } returns listOf(message(3).copy(chatId = 99))
        val jobs = service()
        val id = jobs.create(42).job.jobId
        assertFailsWith<IllegalArgumentException> { jobs.operate(id, "resume") }
        assertEquals(0, jobs.operate(id, "status").job.pages)
    }

    @Test fun `checkpoint failure leaves page uncommitted and retry preserves the native cursor`() = accounts.withAccount("default") {
        val nativeId = 300L shl 20
        every { client.getHistory(42, 0, 0, 100) } returns listOf(message(nativeId))
        every { client.getHistory(42, nativeId, 0, 100) } returns emptyList()
        val jobs = service()
        val id = jobs.create(42).job.jobId
        mockkObject(DurableFiles)
        try {
            every { DurableFiles.write(match { it.fileName.toString() == "$id.json" }, any()) } throws java.io.IOException("simulated checkpoint failure")
            assertFailsWith<java.io.IOException> { jobs.operate(id, "resume") }
        } finally { unmockkObject(DurableFiles) }
        assertEquals(0, service().operate(id, "status").job.pages)
        assertFailsWith<IllegalArgumentException> { jobs.operate(id, "page", 0) }
        assertEquals(1L, jobs.operate(id, "resume").job.messageCount)
        assertEquals("COMPLETE", jobs.operate(id, "resume").job.status)
        assertEquals(listOf(nativeId), jobs.operate(id, "page", 0).messages.map { it.messageId })
        verify(exactly = 1) { client.getHistory(42, nativeId, 0, 100) }
    }

    @Test fun `slow resume of job A does not stall job A status page or job B across clients and accounts`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { client.getHistory(42, 0, 0, 100) } returns listOf(message(300))
        every { client.getHistory(42, 300, 0, 100) } answers {
            entered.countDown()
            assertTrue(release.await(10, TimeUnit.SECONDS), "blocked getHistory was not released")
            listOf(message(200))
        }
        every { client.getHistory(77, 0, 0, 100) } returns listOf(TelegramMessage(500, 77, null, "Bob", text = "b", date = Instant.EPOCH))
        val jobs = service()

        val jobA = accounts.withAccount("default") {
            val id = jobs.create(42).job.jobId
            jobs.operate(id, "resume")
            id
        }
        val jobBSameClient = accounts.withAccount("default") { jobs.create(77).job.jobId }
        val jobBOtherAccount = accounts.withAccount("other") { jobs.create(77).job.jobId }
        val jobBOtherClient = accounts.withAccount("default") {
            withClient("client-b") { jobs.create(77).job.jobId }
        }

        val executor = Executors.newFixedThreadPool(4)
        try {
            val slowResume = executor.submit<ExportJobResult> {
                accounts.withAccount("default") { jobs.operate(jobA, "resume") }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS), "slow resume did not enter getHistory")

            val checksDone = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            executor.submit {
                try {
                    accounts.withAccount("default") {
                        assertEquals(1, jobs.operate(jobA, "status").job.pages)
                        assertEquals(listOf(300L), jobs.operate(jobA, "page", 0).messages.map { it.messageId })

                        val created = jobs.create(77).job.jobId
                        assertEquals(0, jobs.operate(created, "status").job.pages)
                        assertEquals("CANCELLED", jobs.operate(created, "cancel").job.status)
                        assertEquals("DELETED", jobs.operate(created, "delete").job.status)

                        assertEquals(1, jobs.operate(jobBSameClient, "resume").job.pages)
                        assertEquals(listOf(500L), jobs.operate(jobBSameClient, "page", 0).messages.map { it.messageId })
                    }
                    accounts.withAccount("default") {
                        withClient("client-b") {
                            assertEquals(1, jobs.operate(jobBOtherClient, "resume").job.pages)
                            assertEquals(1, jobs.operate(jobBOtherClient, "status").job.pages)
                        }
                    }
                    accounts.withAccount("other") {
                        assertEquals(1, jobs.operate(jobBOtherAccount, "resume").job.pages)
                        assertEquals(1, jobs.operate(jobBOtherAccount, "status").job.pages)
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    checksDone.countDown()
                }
            }

            assertTrue(
                checksDone.await(2, TimeUnit.SECONDS),
                "Other export operations stalled behind slow resume of job A",
            )
            failure.get()?.let { throw it }

            release.countDown()
            assertEquals(2, slowResume.get(5, TimeUnit.SECONDS).job.pages)
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `cancel during in-flight resume wins and leaves no orphan page file`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { client.getHistory(42, 0, 0, 100) } answers {
            entered.countDown()
            assertTrue(release.await(10, TimeUnit.SECONDS), "blocked getHistory was not released")
            listOf(message(300))
        }
        val jobs = service()
        val id = accounts.withAccount("default") { jobs.create(42).job.jobId }
        val scopeDir = Files.list(root.resolve("exports")).use { it.findFirst().orElseThrow() }

        val executor = Executors.newFixedThreadPool(2)
        try {
            val inFlight = executor.submit<Result<ExportJobResult>> {
                runCatching { accounts.withAccount("default") { jobs.operate(id, "resume") } }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val cancelFuture = executor.submit<ExportJobResult> {
                accounts.withAccount("default") { jobs.operate(id, "cancel") }
            }
            val cancelled = cancelFuture.get(2, TimeUnit.SECONDS)
            assertEquals("CANCELLED", cancelled.job.status)

            release.countDown()
            val lateResult = inFlight.get(5, TimeUnit.SECONDS)
            assertTrue(lateResult.isFailure, "Late resume must not succeed after cancel")
            assertIs<IllegalArgumentException>(lateResult.exceptionOrNull())

            val status = accounts.withAccount("default") { jobs.operate(id, "status").job }
            assertEquals("CANCELLED", status.status)
            assertEquals(0, status.pages)
            assertFalse(Files.exists(scopeDir.resolve("$id-0.page")), "Cancelled resume must not leave orphan page file")
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `delete during in-flight resume wins without reviving job or leaving orphan page file`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { client.getHistory(42, 0, 0, 100) } answers {
            entered.countDown()
            assertTrue(release.await(10, TimeUnit.SECONDS), "blocked getHistory was not released")
            listOf(message(300))
        }
        val jobs = service()
        val id = accounts.withAccount("default") { jobs.create(42).job.jobId }
        val scopeDir = Files.list(root.resolve("exports")).use { it.findFirst().orElseThrow() }

        val executor = Executors.newFixedThreadPool(2)
        try {
            val inFlight = executor.submit<Result<ExportJobResult>> {
                runCatching { accounts.withAccount("default") { jobs.operate(id, "resume") } }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val deleteFuture = executor.submit<ExportJobResult> {
                accounts.withAccount("default") { jobs.operate(id, "delete") }
            }
            assertEquals("DELETED", deleteFuture.get(2, TimeUnit.SECONDS).job.status)

            release.countDown()
            val lateResult = inFlight.get(5, TimeUnit.SECONDS)
            assertTrue(lateResult.isFailure, "Late resume must not revive deleted job")
            assertIs<IllegalArgumentException>(lateResult.exceptionOrNull())

            assertFalse(Files.exists(scopeDir.resolve("$id.json")), "Deleted job record must not be revived")
            assertFalse(Files.exists(scopeDir.resolve("$id-0.page")), "Deleted job must not have orphan page file")
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `concurrent resume of same job fails fast as retryable busy without double commit`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        every { client.getHistory(42, 0, 0, 100) } answers {
            calls.incrementAndGet()
            entered.countDown()
            assertTrue(release.await(10, TimeUnit.SECONDS), "blocked getHistory was not released")
            listOf(message(300), message(200))
        }
        val jobs = service()
        val id = accounts.withAccount("default") { jobs.create(42).job.jobId }

        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<ExportJobResult> {
                accounts.withAccount("default") { jobs.operate(id, "resume") }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val second = executor.submit<Result<ExportJobResult>> {
                runCatching { accounts.withAccount("default") { jobs.operate(id, "resume") } }
            }
            val secondResult = second.get(2, TimeUnit.SECONDS)
            val busy = assertIs<TelegramBusyException>(secondResult.exceptionOrNull())
            assertTrue(busy.retryable)
            val toolError = ToolError.from(busy)
            assertEquals(ToolError.TELEGRAM_BUSY, toolError.code)
            assertTrue(toolError.retryable)
            assertTrue("not sent" in toolError.next_action, toolError.next_action)
            assertEquals(1, calls.get(), "Concurrent resume must not start a duplicate Telegram fetch")

            release.countDown()
            val committed = first.get(5, TimeUnit.SECONDS).job
            assertEquals(1, committed.pages)
            assertEquals(200L, committed.cursor)
            assertEquals(2L, committed.messageCount)
            assertEquals(0, jobs.activeResumeCount(), "Per-job lock state must be cleaned up after completion")
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `two separate instances simulating multiple processes never double commit or overwrite a page`() {
        val bothInFetch = CountDownLatch(2)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val clientOne = mockk<TelegramClientService>()
        val clientTwo = mockk<TelegramClientService>()
        every { clientOne.getHistory(42, 0, 0, 100) } answers {
            bothInFetch.countDown()
            assertTrue(releaseFirst.await(10, TimeUnit.SECONDS))
            listOf(message(300), message(200))
        }
        every { clientTwo.getHistory(42, 0, 0, 100) } answers {
            bothInFetch.countDown()
            assertTrue(releaseSecond.await(10, TimeUnit.SECONDS))
            listOf(message(999))
        }
        val processOne = service(c = clientOne)
        val processTwo = service(c = clientTwo)
        val id = accounts.withAccount("default") { processOne.create(42).job.jobId }

        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<Result<ExportJobResult>> {
                runCatching { accounts.withAccount("default") { processOne.operate(id, "resume") } }
            }
            val second = executor.submit<Result<ExportJobResult>> {
                runCatching { accounts.withAccount("default") { processTwo.operate(id, "resume") } }
            }
            assertTrue(bothInFetch.await(5, TimeUnit.SECONDS), "Both instances should fetch concurrently")

            releaseFirst.countDown()
            val firstOutcome = first.get(5, TimeUnit.SECONDS).getOrThrow()
            assertEquals(1, firstOutcome.job.pages)
            assertEquals(200L, firstOutcome.job.cursor)

            releaseSecond.countDown()
            val secondOutcome = second.get(5, TimeUnit.SECONDS)
            val busy = assertIs<TelegramBusyException>(secondOutcome.exceptionOrNull())
            assertTrue(busy.retryable)

            val stored = accounts.withAccount("default") { processOne.operate(id, "page", 0) }
            assertEquals(1, stored.job.pages)
            assertEquals(200L, stored.job.cursor)
            assertEquals(listOf(300L, 200L), stored.messages.map { it.messageId })
            assertEquals(0, processOne.activeResumeCount())
            assertEquals(0, processTwo.activeResumeCount())
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `chat access revoked during in-flight resume prevents commit and leaves no page file`() {
        val allowed = AtomicBoolean(true)
        val dynamicGuard = mockk<GuardrailService>()
        every { dynamicGuard.validateChatAccess(42) } answers {
            if (!allowed.get()) throw ChatNotAllowedException(42)
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { client.getHistory(42, 0, 0, 100) } answers {
            entered.countDown()
            assertTrue(release.await(10, TimeUnit.SECONDS))
            listOf(message(300))
        }
        val jobs = service(dynamicGuard)
        val id = accounts.withAccount("default") { jobs.create(42).job.jobId }
        val scopeDir = Files.list(root.resolve("exports")).use { it.findFirst().orElseThrow() }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val inFlight = executor.submit<Result<ExportJobResult>> {
                runCatching { accounts.withAccount("default") { jobs.operate(id, "resume") } }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            allowed.set(false)
            release.countDown()

            val result = inFlight.get(5, TimeUnit.SECONDS)
            assertIs<ChatNotAllowedException>(result.exceptionOrNull())
            assertFalse(Files.exists(scopeDir.resolve("$id-0.page")), "Revoked chat access must not persist fetched page")
            allowed.set(true)
            assertEquals(0, accounts.withAccount("default") { jobs.operate(id, "status").job.pages })
            assertEquals(0, jobs.activeResumeCount())
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `lock waits respect ToolCallDeadline and MCP cancellation and clean up lock state`() {
        val jobs = service()
        val id = accounts.withAccount("default") { jobs.create(42).job.jobId }
        val scopeDir = Files.list(root.resolve("exports")).use { it.findFirst().orElseThrow() }

        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val holder = executor.submit {
                DurableFiles.locked(scopeDir) {
                    lockHeld.countDown()
                    assertTrue(releaseLock.await(10, TimeUnit.SECONDS))
                }
            }
            assertTrue(lockHeld.await(5, TimeUnit.SECONDS))

            // 1. ToolCallDeadline ends the lock wait promptly.
            val deadlineError = assertFailsWith<TelegramTimeoutException> {
                ToolCallDeadline.run(Duration.ofMillis(80)) {
                    accounts.withAccount("default") { jobs.operate(id, "status") }
                }
            }
            assertEquals(TelegramTimeoutException.Reason.TOOL_DEADLINE, deadlineError.reason)
            assertFalse(deadlineError.requestSent)
            assertTrue(deadlineError.retryable)

            // 2. MCP cancellation wakes the lock wait promptly.
            val cancelKey = "export-lock-cancel-test"
            val waitingStarted = CountDownLatch(1)
            val cancelFuture = executor.submit<Result<ExportJobResult>> {
                val flag = McpCallCancellation.bind(cancelKey)
                try {
                    waitingStarted.countDown()
                    runCatching {
                        accounts.withAccount("default") { jobs.operate(id, "status") }
                    }
                } finally {
                    McpCallCancellation.release(cancelKey, flag)
                }
            }
            assertTrue(waitingStarted.await(5, TimeUnit.SECONDS))
            McpCallCancellation.cancel(cancelKey)
            val cancelError = assertIs<TelegramTimeoutException>(cancelFuture.get(2, TimeUnit.SECONDS).exceptionOrNull())
            assertEquals(TelegramTimeoutException.Reason.LOCAL_CANCEL, cancelError.reason)
            assertFalse(cancelError.requestSent)
            assertTrue(cancelError.retryable)

            releaseLock.countDown()
            holder.get(5, TimeUnit.SECONDS)
            assertEquals(0, DurableFiles.activeLocalLockCount(), "In-JVM lock map must clean up idle entries")
        } finally {
            releaseLock.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `concurrent starts preserve the exact 100 job limit and leave lock state clean`() {
        val jobs = service()
        accounts.withAccount("default") {
            repeat(95) { jobs.create(42) }
        }
        val threads = 15
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val successes = AtomicInteger()
        val limitErrors = AtomicInteger()
        val executor = Executors.newFixedThreadPool(threads)
        try {
            val futures = (1..threads).map {
                executor.submit {
                    ready.countDown()
                    assertTrue(go.await(5, TimeUnit.SECONDS))
                    try {
                        accounts.withAccount("default") { jobs.create(42) }
                        successes.incrementAndGet()
                    } catch (ex: IllegalArgumentException) {
                        assertTrue("Export job limit reached (100)" in ex.message.orEmpty(), ex.message)
                        limitErrors.incrementAndGet()
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(5, successes.get())
            assertEquals(10, limitErrors.get())
            val scopeDir = Files.list(root.resolve("exports")).use { it.findFirst().orElseThrow() }
            val persisted = Files.list(scopeDir).use { it.filter { p -> p.fileName.toString().endsWith(".json") }.count() }
            assertEquals(100L, persisted)
            assertEquals(0, DurableFiles.activeLocalLockCount())
        } finally {
            go.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `per-job lock state cleans up on failure and permits immediate subsequent resume`() = accounts.withAccount("default") {
        val failFirst = AtomicBoolean(true)
        every { client.getHistory(42, 0, 0, 100) } answers {
            if (failFirst.getAndSet(false)) throw IllegalStateException("transient failure")
            listOf(message(300))
        }
        val jobs = service()
        val id = jobs.create(42).job.jobId
        assertFailsWith<IllegalStateException> { jobs.operate(id, "resume") }
        assertEquals(0, jobs.activeResumeCount())
        assertEquals(1, jobs.operate(id, "resume").job.pages)
        assertEquals(0, jobs.activeResumeCount())
        assertEquals(0, DurableFiles.activeLocalLockCount())
    }

    @Test fun `external store lock contention respects ToolCallDeadline and MCP cancellation`() {
        val jobs = service()
        val id = accounts.withAccount("default") { jobs.create(42).job.jobId }
        val scopeDir = Files.list(root.resolve("exports")).use { it.findFirst().orElseThrow() }
        val lockFile = scopeDir.resolve("store.lock")
        val executor = Executors.newSingleThreadExecutor()
        try {
            FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { externalChannel ->
                externalChannel.lock().use {
                    val deadlineError = assertFailsWith<TelegramTimeoutException> {
                        ToolCallDeadline.run(Duration.ofMillis(80)) {
                            accounts.withAccount("default") { jobs.operate(id, "status") }
                        }
                    }
                    assertEquals(TelegramTimeoutException.Reason.TOOL_DEADLINE, deadlineError.reason)
                    assertFalse(deadlineError.requestSent)
                    assertTrue(deadlineError.retryable)

                    val cancelKey = "export-external-lock-cancel"
                    val started = CountDownLatch(1)
                    val cancelFuture = executor.submit<Result<ExportJobResult>> {
                        val flag = McpCallCancellation.bind(cancelKey)
                        try {
                            started.countDown()
                            runCatching { accounts.withAccount("default") { jobs.operate(id, "status") } }
                        } finally {
                            McpCallCancellation.release(cancelKey, flag)
                        }
                    }
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    McpCallCancellation.cancel(cancelKey)
                    val cancelError = assertIs<TelegramTimeoutException>(
                        cancelFuture.get(2, TimeUnit.SECONDS).exceptionOrNull(),
                    )
                    assertEquals(TelegramTimeoutException.Reason.LOCAL_CANCEL, cancelError.reason)
                    assertFalse(cancelError.requestSent)
                    assertTrue(cancelError.retryable)
                }
            }
            assertEquals(0, DurableFiles.activeLocalLockCount())
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `export job tool surfaces concurrent resume as structured retryable TELEGRAM_BUSY`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { client.getHistory(42, 0, 0, 100) } answers {
            entered.countDown()
            assertTrue(release.await(10, TimeUnit.SECONDS))
            listOf(message(300))
        }
        val jobs = service()
        val resolver = mockk<EntityResolverService>()
        every { resolver.resolve(42L) } returns 42L
        val tool = ExportJobTool(jobs, resolver, mapper, SimpleMeterRegistry())
        val id = accounts.withAccount("default") { jobs.create(42).job.jobId }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val first = executor.submit {
                accounts.withAccount("default") { jobs.operate(id, "resume") }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val result = accounts.withAccount("default") {
                tool.executeChecked(mockk(), mapOf("action" to "resume", "job_id" to id))
            }
            assertTrue(result.isError == true)
            val envelope = result.structuredContent() as Map<*, *>
            val error = (envelope["data"] as Map<*, *>)["error"] as Map<*, *>
            assertEquals(ToolError.TELEGRAM_BUSY, error["code"])
            assertEquals(true, error["retryable"])
            assertEquals(1L, (error["retry_after_seconds"] as Number).toLong())

            release.countDown()
            first.get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `create rechecks chat access inside the store lock before saving a job`() {
        val dynamicGuard = mockk<GuardrailService>()
        every { dynamicGuard.validateChatAccess(7) } answers { }
        val passedOuter = CountDownLatch(1)
        val allow42 = AtomicBoolean(true)
        every { dynamicGuard.validateChatAccess(42) } answers {
            if (passedOuter.count > 0L) {
                passedOuter.countDown()
                return@answers
            }
            if (!allow42.get()) throw ChatNotAllowedException(42)
        }
        val jobs = service(dynamicGuard)
        accounts.withAccount("default") { jobs.create(7) }
        val scopeDir = Files.list(root.resolve("exports")).use { it.findFirst().orElseThrow() }
        val before = Files.list(scopeDir).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".json") }.count()
        }
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val holder = executor.submit {
                DurableFiles.locked(scopeDir) {
                    held.countDown()
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                }
            }
            assertTrue(held.await(5, TimeUnit.SECONDS))
            val creating = executor.submit<Result<ExportJobResult>> {
                runCatching { accounts.withAccount("default") { jobs.create(42) } }
            }
            assertTrue(passedOuter.await(5, TimeUnit.SECONDS))
            allow42.set(false)
            release.countDown()
            val outcome = creating.get(5, TimeUnit.SECONDS)
            assertIs<ChatNotAllowedException>(outcome.exceptionOrNull())
            val after = Files.list(scopeDir).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".json") }.count()
            }
            assertEquals(before, after, "A job must not be saved after access is revoked")
            holder.get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `stale resume commit says the fetch ran and status must be checked`() {
        val bothInFetch = CountDownLatch(2)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val clientOne = mockk<TelegramClientService>()
        val clientTwo = mockk<TelegramClientService>()
        every { clientOne.getHistory(42, 0, 0, 100) } answers {
            bothInFetch.countDown()
            assertTrue(releaseFirst.await(10, TimeUnit.SECONDS))
            listOf(message(300), message(200))
        }
        every { clientTwo.getHistory(42, 0, 0, 100) } answers {
            bothInFetch.countDown()
            assertTrue(releaseSecond.await(10, TimeUnit.SECONDS))
            listOf(message(999))
        }
        val processOne = service(c = clientOne)
        val processTwo = service(c = clientTwo)
        val resolver = mockk<EntityResolverService>()
        every { resolver.resolve(42L) } returns 42L
        val tool = ExportJobTool(processTwo, resolver, mapper, SimpleMeterRegistry())
        val id = accounts.withAccount("default") { processOne.create(42).job.jobId }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<Result<ExportJobResult>> {
                runCatching { accounts.withAccount("default") { processOne.operate(id, "resume") } }
            }
            val second = executor.submit<Result<McpSchema.CallToolResult>> {
                runCatching {
                    accounts.withAccount("default") {
                        tool.executeChecked(mockk(), mapOf("action" to "resume", "job_id" to id))
                    }
                }
            }
            assertTrue(bothInFetch.await(5, TimeUnit.SECONDS))
            releaseFirst.countDown()
            assertEquals(1, first.get(5, TimeUnit.SECONDS).getOrThrow().job.pages)
            releaseSecond.countDown()
            val result = second.get(5, TimeUnit.SECONDS).getOrThrow()
            assertTrue(result.isError == true)
            val envelope = result.structuredContent() as Map<*, *>
            val error = (envelope["data"] as Map<*, *>)["error"] as Map<*, *>
            val nextAction = error["next_action"].toString()
            assertEquals(ToolError.TELEGRAM_BUSY, error["code"])
            assertEquals(true, error["retryable"])
            assertTrue("fetched" in nextAction.lowercase(), nextAction)
            assertTrue("status" in nextAction.lowercase(), nextAction)
            assertFalse("not sent" in nextAction.lowercase(), nextAction)
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `post-fetch commit lock timeout reports history was fetched and nothing was saved`() {
        val inFetch = CountDownLatch(1)
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val postFetchStart = java.util.concurrent.atomic.AtomicLong(-1L)
        every { client.getHistory(42, 0, 0, 100) } answers {
            inFetch.countDown()
            assertTrue(lockHeld.await(5, TimeUnit.SECONDS), "external store.lock was not acquired during fetch")
            postFetchStart.set(System.nanoTime())
            listOf(message(300))
        }
        val jobs = service()
        val resolver = mockk<EntityResolverService>()
        every { resolver.resolve(42L) } returns 42L
        val tool = ExportJobTool(jobs, resolver, mapper, SimpleMeterRegistry())
        val id = accounts.withAccount("default") { jobs.create(42).job.jobId }
        val scopeDir = Files.list(root.resolve("exports")).use { it.findFirst().orElseThrow() }
        val lockFile = scopeDir.resolve("store.lock")
        val previousClock = ToolCallDeadline.nanoTime
        val executor = Executors.newSingleThreadExecutor()
        try {
            val holder = executor.submit {
                assertTrue(inFetch.await(5, TimeUnit.SECONDS))
                FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
                    ch.lock().use {
                        lockHeld.countDown()
                        assertTrue(releaseLock.await(10, TimeUnit.SECONDS))
                    }
                }
            }
            ToolCallDeadline.nanoTime = {
                val started = postFetchStart.get()
                if (started < 0L) 0L else System.nanoTime() - started
            }
            val result = ToolCallDeadline.run(Duration.ofMillis(80)) {
                accounts.withAccount("default") {
                    tool.executeChecked(mockk(), mapOf("action" to "resume", "job_id" to id))
                }
            }
            releaseLock.countDown()
            holder.get(5, TimeUnit.SECONDS)

            assertTrue(result.isError == true)
            val envelope = result.structuredContent() as Map<*, *>
            val error = (envelope["data"] as Map<*, *>)["error"] as Map<*, *>
            val nextAction = error["next_action"].toString()
            val errorMessage = error["message"].toString()
            assertEquals(ToolError.TELEGRAM_TIMEOUT, error["code"])
            assertEquals(true, error["retryable"])
            assertEquals(1L, (error["retry_after_seconds"] as Number).toLong())
            assertTrue("fetched" in nextAction.lowercase(), nextAction)
            assertTrue("nothing was saved" in nextAction.lowercase(), nextAction)
            assertTrue("status" in nextAction.lowercase(), nextAction)
            assertFalse("not sent" in nextAction.lowercase(), nextAction)
            assertFalse("not sent" in errorMessage.lowercase(), errorMessage)
            assertEquals(0, accounts.withAccount("default") { jobs.operate(id, "status").job.pages })
            assertFalse(Files.exists(scopeDir.resolve("$id-0.page")))
            assertEquals(0, jobs.activeResumeCount())
        } finally {
            ToolCallDeadline.nanoTime = previousClock
            releaseLock.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun `post-fetch commit lock cancellation reports history was fetched and nothing was saved`() {
        val cancelKey = "export-post-fetch-lock-cancel"
        val inFetch = CountDownLatch(1)
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        every { client.getHistory(42, 0, 0, 100) } answers {
            inFetch.countDown()
            assertTrue(lockHeld.await(5, TimeUnit.SECONDS), "external store.lock was not acquired during fetch")
            McpCallCancellation.cancel(cancelKey)
            listOf(message(300))
        }
        val jobs = service()
        val resolver = mockk<EntityResolverService>()
        every { resolver.resolve(42L) } returns 42L
        val tool = ExportJobTool(jobs, resolver, mapper, SimpleMeterRegistry())
        val id = accounts.withAccount("default") { jobs.create(42).job.jobId }
        val scopeDir = Files.list(root.resolve("exports")).use { it.findFirst().orElseThrow() }
        val lockFile = scopeDir.resolve("store.lock")
        val executor = Executors.newSingleThreadExecutor()
        try {
            val holder = executor.submit {
                assertTrue(inFetch.await(5, TimeUnit.SECONDS))
                FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
                    ch.lock().use {
                        lockHeld.countDown()
                        assertTrue(releaseLock.await(10, TimeUnit.SECONDS))
                    }
                }
            }
            val flag = McpCallCancellation.bind(cancelKey)
            val result = try {
                accounts.withAccount("default") {
                    tool.executeChecked(mockk(), mapOf("action" to "resume", "job_id" to id))
                }
            } finally {
                McpCallCancellation.release(cancelKey, flag)
            }
            releaseLock.countDown()
            holder.get(5, TimeUnit.SECONDS)

            assertTrue(result.isError == true)
            val envelope = result.structuredContent() as Map<*, *>
            val error = (envelope["data"] as Map<*, *>)["error"] as Map<*, *>
            val nextAction = error["next_action"].toString()
            val errorMessage = error["message"].toString()
            assertEquals(ToolError.TELEGRAM_TIMEOUT, error["code"])
            assertEquals(true, error["retryable"])
            assertEquals(null, error["retry_after_seconds"])
            assertTrue("fetched" in nextAction.lowercase(), nextAction)
            assertTrue("cancelled" in nextAction.lowercase(), nextAction)
            assertTrue("nothing was saved" in nextAction.lowercase(), nextAction)
            assertTrue("status" in nextAction.lowercase(), nextAction)
            assertFalse("before dispatch" in nextAction.lowercase(), nextAction)
            assertFalse("not sent" in nextAction.lowercase(), nextAction)
            assertFalse("not sent" in errorMessage.lowercase(), errorMessage)
            assertEquals(0, accounts.withAccount("default") { jobs.operate(id, "status").job.pages })
            assertFalse(Files.exists(scopeDir.resolve("$id-0.page")))
            assertEquals(0, jobs.activeResumeCount())
        } finally {
            releaseLock.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private fun <T> withClient(identity: String, block: () -> T): T {
        val previous = SecurityContextHolder.getContext().authentication
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(identity, null)
        return try {
            block()
        } finally {
            SecurityContextHolder.getContext().authentication = previous
        }
    }
}

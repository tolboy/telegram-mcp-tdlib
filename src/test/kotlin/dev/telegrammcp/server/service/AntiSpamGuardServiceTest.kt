package dev.telegrammcp.server.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.TelegramAccountContext
import dev.telegrammcp.server.client.TelegramAccountRegistry
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.config.AntiSpamProperties
import dev.telegrammcp.server.config.AntiSpamProperties.RuleProps
import dev.telegrammcp.server.config.McpSecurityProperties
import dev.telegrammcp.server.config.ServerModeProperties
import dev.telegrammcp.server.exception.AntiSpamException
import dev.telegrammcp.server.exception.ConfirmationRequiredException
import dev.telegrammcp.server.exception.ReadOnlyModeException
import dev.telegrammcp.server.exception.TelegramApiException
import dev.telegrammcp.server.model.ParseMode
import dev.telegrammcp.server.model.ScheduledMessage
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.tool.executeChecked
import dev.telegrammcp.server.tool.message.EditMessageTool
import dev.telegrammcp.server.tool.message.InlineButtonTokens
import dev.telegrammcp.server.tool.message.PressInlineButtonTool
import dev.telegrammcp.server.tool.message.ScheduleMessageTool
import dev.telegrammcp.server.tool.message.SendMessageTool
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AntiSpamGuardServiceTest {

    private fun newGuard(
        rules: Map<String, RuleProps> = emptyMap(),
        internalChatIds: List<Long> = emptyList(),
        enabled: Boolean = true,
    ): AntiSpamGuardService {
        val props = AntiSpamProperties(
            enabled = enabled,
            rules = rules,
            internalChatIds = internalChatIds,
            overridesFile = null,
        )
        return AntiSpamGuardService(
            props,
            SimpleMeterRegistry(),
            AntiSpamPolicyService(props),
        )
    }

    @Test
    fun `disabled guard never throws`() {
        val guard = newGuard(enabled = false)
        repeat(100) {
            assertDoesNotThrow { guard.check("create_channel", emptyMap()) }
        }
    }

    @Test
    fun `built-in create_channel rule blocks the second call within a minute`() {
        val guard = newGuard()
        assertDoesNotThrow {
            guard.check("create_channel", mapOf("title" to "first"))
        }
        val ex = assertThrows<AntiSpamException> {
            guard.check("create_channel", mapOf("title" to "second"))
        }
        assertTrue(ex.message.contains("rate limit"))
    }

    @Test
    fun `external send_message rule applies tighter cap than built-in default`() {
        val guard = newGuard()
        // External chat (not in internalChatIds): default ext cap is 6/min.
        repeat(6) {
            guard.check("send_message", mapOf("chat_id" to 12345L, "text" to "msg-$it"))
        }
        assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 12345L, "text" to "msg-7"))
        }
    }

    @Test
    fun `internal chat gets the looser limit`() {
        val guard = newGuard(internalChatIds = listOf(99L))
        // Internal cap for send_message is 30/min — well above 6.
        repeat(20) {
            guard.check("send_message", mapOf("chat_id" to 99L, "text" to "msg-$it"))
        }
    }

    @Test
    fun `rate limits are isolated between account labels`() {
        val props = AntiSpamProperties(overridesFile = null)
        val registry = TelegramAccountRegistry().also {
            it.register(TelegramAccountRegistry.AccountHandle("work", mockk<TelegramClientService>(relaxed = true)))
            it.register(TelegramAccountRegistry.AccountHandle("personal", mockk<TelegramClientService>(relaxed = true)))
        }
        val context = TelegramAccountContext(registry)
        val guard = AntiSpamGuardService(props, SimpleMeterRegistry(), AntiSpamPolicyService(props), context)

        context.withAccount("work") {
            repeat(6) { guard.check("send_message", mapOf("chat_id" to 77L, "text" to "work-$it")) }
            assertThrows<AntiSpamException> { guard.check("send_message", mapOf("chat_id" to 77L, "text" to "work-7")) }
        }
        context.withAccount("personal") {
            assertDoesNotThrow { guard.check("send_message", mapOf("chat_id" to 77L, "text" to "personal")) }
        }
    }

    @Test
    fun `register_internal_chat is exempt from anti-spam`() {
        val guard = newGuard()
        repeat(50) {
            guard.check("register_internal_chat", mapOf("chat_id" to 1L))
        }
    }

    @Test
    fun `read tools are exempt`() {
        val guard = newGuard()
        repeat(500) {
            guard.check("get_history", mapOf("chat_id" to 12345L))
            guard.check("wait_for_changes", mapOf("chat_id" to 12345L, "timeout_seconds" to 0))
            guard.check("list_chats", emptyMap())
        }
    }

    @Test
    fun `duplicate text within window is blocked`() {
        val guard = newGuard()
        guard.check("send_message", mapOf("chat_id" to 1L, "text" to "hello"))
        val ex = assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 1L, "text" to "hello"))
        }
        assertTrue(ex.message.contains("duplicate") || ex.message.contains("rate limit"))
    }

    @Test
    fun `bypass disables checks for the current thread`() {
        val guard = newGuard()
        guard.withBypass {
            repeat(50) {
                guard.check("create_channel", mapOf("title" to "n-$it"))
            }
        }
    }

    @Test
    fun `throttled events are queued for digest notifier`() {
        val guard = newGuard()
        guard.check("create_channel", mapOf("title" to "first"))
        runCatching { guard.check("create_channel", mapOf("title" to "second")) }
        runCatching { guard.check("create_channel", mapOf("title" to "third")) }

        val events = guard.popPendingEvents(maxEvents = 10)
        assertEquals(2, events.size)
        assertTrue(events.all { it.toolName == "create_channel" })
    }

    @Test
    fun `register and isInternalChat round trip`() {
        val guard = newGuard()
        guard.registerInternalChat(42L)
        assertTrue(guard.isInternalChat(42L))
        assertTrue(42L in guard.internalChatIds())
    }

    @Test
    fun `custom rule from configuration overrides built-in`() {
        val guard = newGuard(
            rules = mapOf(
                "send_message" to RuleProps(maxOps = 1, windowMs = 60_000L),
            ),
        )
        guard.check("send_message", mapOf("chat_id" to 1L, "text" to "first"))
        assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 1L, "text" to "second"))
        }
    }

    @Test
    fun `schedule_message enforces external rate limit and duplicate detection`() {
        val guard = newGuard()
        repeat(6) {
            guard.check("schedule_message", mapOf("chat_id" to 555L, "text" to "scheduled-$it"))
        }
        val rateEx = assertThrows<AntiSpamException> {
            guard.check("schedule_message", mapOf("chat_id" to 555L, "text" to "scheduled-7"))
        }
        assertTrue(rateEx.message.contains("rate limit"))
        assertTrue((rateEx.retryAfterMs ?: 0L) > 0L)

        // Duplicate text on a different chat is rejected within the dedup window.
        guard.check("schedule_message", mapOf("chat_id" to 556L, "text" to "same-text"))
        val dupEx = assertThrows<AntiSpamException> {
            guard.check("schedule_message", mapOf("chat_id" to 556L, "text" to "same-text"))
        }
        assertTrue(dupEx.message.contains("duplicate"))
    }

    @Test
    fun `reschedule_message enforces per-chat external limit`() {
        val guard = newGuard()
        repeat(6) {
            guard.check("reschedule_message", mapOf("chat_id" to 666L, "message_id" to (it + 1)))
        }
        val ex = assertThrows<AntiSpamException> {
            guard.check("reschedule_message", mapOf("chat_id" to 666L, "message_id" to 7))
        }
        assertTrue(ex.message.contains("rate limit"))
    }

    @Test
    fun `numeric and padded chat spellings share one window and duplicate key`() {
        val guard = newGuard()
        val spellings: List<Any> = listOf(123, 123L, "123", " 123 ", "0123", " 00123 ")
        spellings.forEachIndexed { i, chatId ->
            guard.check("send_message", mapOf("chat_id" to chatId, "text" to "msg-$i"))
        }
        assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to "000123", "text" to "msg-overflow"))
        }

        // Duplicate detection must also see numeric and padded spellings as the same chat.
        guard.check("send_message", mapOf("chat_id" to 456, "text" to "dup-body"))
        val dupEx = assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to " 0456 ", "text" to "dup-body"))
        }
        assertTrue(dupEx.message.contains("duplicate"))
    }

    @Test
    fun `concurrent calls racing at the window limit admit exactly maxOps`() {
        repeat(5) { round ->
            val guard = newGuard(
                rules = mapOf(
                    "send_message" to RuleProps(maxOps = 6, windowMs = 60_000L, keyField = "chat_id"),
                ),
            )
            val threads = 24
            val ready = CountDownLatch(threads)
            val start = CountDownLatch(1)
            val admitted = AtomicInteger(0)
            val rejected = AtomicInteger(0)
            val pool = Executors.newFixedThreadPool(threads)
            try {
                val futures = (0 until threads).map { i ->
                    pool.submit {
                        ready.countDown()
                        start.await()
                        try {
                            guard.check("send_message", mapOf("chat_id" to 900L + round, "text" to "msg-$i"))
                            admitted.incrementAndGet()
                        } catch (_: AntiSpamException) {
                            rejected.incrementAndGet()
                        }
                    }
                }
                ready.await()
                start.countDown()
                futures.forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            assertEquals(6, admitted.get(), "round $round admitted more/fewer than maxOps")
            assertEquals(threads - 6, rejected.get(), "round $round rejection count mismatch")
        }
    }

    @Test
    fun `concurrent identical messages admit exactly one`() {
        repeat(5) { round ->
            val guard = newGuard()
            val threads = 24
            val ready = CountDownLatch(threads)
            val start = CountDownLatch(1)
            val admitted = AtomicInteger(0)
            val rejected = AtomicInteger(0)
            val pool = Executors.newFixedThreadPool(threads)
            try {
                val futures = (0 until threads).map {
                    pool.submit {
                        ready.countDown()
                        start.await()
                        try {
                            guard.check("send_message", mapOf("chat_id" to 1000L + round, "text" to "same-payload"))
                            admitted.incrementAndGet()
                        } catch (_: AntiSpamException) {
                            rejected.incrementAndGet()
                        }
                    }
                }
                ready.await()
                start.countDown()
                futures.forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            assertEquals(1, admitted.get(), "round $round admitted duplicate messages")
            assertEquals(threads - 1, rejected.get(), "round $round duplicate rejection count mismatch")
        }
    }

    @Test
    fun `concurrent calls racing at the daily cap admit exactly dailyMax`() {
        repeat(5) { round ->
            val guard = newGuard(
                rules = mapOf(
                    "create_topic" to RuleProps(maxOps = 100, windowMs = 60_000L, keyField = "chat_id", dailyMax = 5),
                ),
            )
            val threads = 24
            val ready = CountDownLatch(threads)
            val start = CountDownLatch(1)
            val admitted = AtomicInteger(0)
            val rejected = AtomicInteger(0)
            val pool = Executors.newFixedThreadPool(threads)
            try {
                val futures = (0 until threads).map { i ->
                    pool.submit {
                        ready.countDown()
                        start.await()
                        try {
                            guard.check("create_topic", mapOf("chat_id" to 2000L + i))
                            admitted.incrementAndGet()
                        } catch (_: AntiSpamException) {
                            rejected.incrementAndGet()
                        }
                    }
                }
                ready.await()
                start.countDown()
                futures.forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            assertEquals(5, admitted.get(), "round $round exceeded dailyMax")
            assertEquals(threads - 5, rejected.get(), "round $round daily rejection count mismatch")
        }
    }

    @Test
    fun `all chat spellings including username phone and self share one window and duplicate key`() {
        val client = mockk<TelegramClientService>()
        every { client.resolveUsername("Alice") } returns 123L
        every { client.resolvePhone("+15551234567") } returns 123L
        every { client.resolveSelfChat() } returns 123L
        val resolver = EntityResolverService(client)
        val props = AntiSpamProperties(overridesFile = null)
        val guard = AntiSpamGuardService(
            props = props,
            meterRegistry = SimpleMeterRegistry(),
            policy = AntiSpamPolicyService(props),
            entityResolver = resolver,
        )

        val spellings: List<Any> = listOf(123, " 123 ", "0123", "@Alice", "alice", "+15551234567")
        spellings.forEachIndexed { idx, chat ->
            guard.check("send_message", mapOf("chat_id" to chat, "text" to "distinct-$idx"))
        }
        // Seventh spelling ("self") resolves to the same chat 123 and hits the 6/min external cap.
        val rateEx = assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to "self", "text" to "distinct-7"))
        }
        assertTrue(rateEx.message.contains("rate limit"))
        assertTrue((rateEx.retryAfterMs ?: 0L) > 0L)

        // Forward destination (to_chat_id) also merges numeric, padded, and username spellings.
        every { client.resolveUsername("Fwd_Target") } returns 888L
        val forwardSpellings: List<Any> = listOf(888, " 888 ", "0888", "@Fwd_Target", "fwd_target")
        forwardSpellings.forEach { target ->
            guard.check("forward_message", mapOf("from_chat_id" to 1L, "to_chat_id" to target, "message_ids" to listOf(1)))
        }
        assertThrows<AntiSpamException> {
            guard.check("forward_message", mapOf("from_chat_id" to 1L, "to_chat_id" to 888L, "message_ids" to listOf(2)))
        }

        // Duplicate detection also merges numeric, username, phone, and self spellings.
        every { client.resolveUsername("Dup_Target") } returns 789L
        guard.check("send_message", mapOf("chat_id" to 789, "text" to "same-body"))
        val dupEx = assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to "@Dup_Target", "text" to "same-body"))
        }
        assertTrue(dupEx.message.contains("duplicate"))
    }

    @Test
    fun `internal chat addressed by username uses internal limit and shares window with numeric id`() {
        val client = mockk<TelegramClientService>()
        every { client.resolveUsername("ops_admin") } returns 99L
        val resolver = EntityResolverService(client)
        val props = AntiSpamProperties(internalChatIds = listOf(99L), overridesFile = null)
        val guard = AntiSpamGuardService(
            props = props,
            meterRegistry = SimpleMeterRegistry(),
            policy = AntiSpamPolicyService(props),
            entityResolver = resolver,
        )

        // 15 calls by username + 15 calls by numeric id = 30 internal allowance.
        repeat(15) {
            guard.check("send_message", mapOf("chat_id" to "@ops_admin", "text" to "user-$it"))
        }
        repeat(15) {
            guard.check("send_message", mapOf("chat_id" to " 099 ", "text" to "num-$it"))
        }
        val ex = assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to "ops_admin", "text" to "overflow"))
        }
        assertTrue(ex.message.contains("rate limit 30 ops"))
        assertFalse(ex.message.contains("(external)"))
    }

    @Test
    fun `read-only and confirmation checks run before any Telegram entity lookup`() {
        val client = mockk<TelegramClientService>()
        val resolver = EntityResolverService(client)
        val antiSpamProps = AntiSpamProperties(overridesFile = null)
        val antiSpam = AntiSpamGuardService(
            props = antiSpamProps,
            meterRegistry = SimpleMeterRegistry(),
            policy = AntiSpamPolicyService(antiSpamProps),
            entityResolver = resolver,
        )

        val readOnlyGuard = OperationGuardService(ServerModeProperties(readOnly = true), antiSpam)
        assertThrows<ReadOnlyModeException> {
            readOnlyGuard.checkPermission("send_message", mapOf("chat_id" to "@some_target", "text" to "hi"))
        }

        val confirmGuard = OperationGuardService(
            ServerModeProperties(
                readOnly = false,
                confirmation = ServerModeProperties.ConfirmationProps(enabled = true),
            ),
            antiSpam,
        )
        assertThrows<ConfirmationRequiredException> {
            confirmGuard.checkPermission("delete_message", mapOf("chat_id" to "@some_target", "message_id" to 1))
        }

        verify(exactly = 0) { client.resolveUsername(any()) }
        verify(exactly = 0) { client.resolvePhone(any()) }
        verify(exactly = 0) { client.resolveSelfChat() }
    }

    @Test
    fun `rejected calls do not charge the daily cap or window quota`() {
        val clock = MutableClock(Instant.parse("2026-12-26T12:00:00Z"))
        val props = AntiSpamProperties(
            overridesFile = null,
            rules = mapOf(
                "send_message" to RuleProps(
                    maxOps = 2,
                    windowMs = 60_000L,
                    keyField = "chat_id",
                    dedupTextField = "text",
                    dedupWindowMs = 60_000L,
                    dailyMax = 3,
                ),
            ),
        )
        val guard = AntiSpamGuardService(
            props = props,
            meterRegistry = SimpleMeterRegistry(),
            policy = AntiSpamPolicyService(props),
            clock = clock,
        )

        // 1st admitted (daily=1, window=1).
        guard.check("send_message", mapOf("chat_id" to 42L, "text" to "hello"))
        // Duplicate rejected -> must not charge daily cap or window!
        repeat(5) {
            assertThrows<AntiSpamException> {
                guard.check("send_message", mapOf("chat_id" to 42L, "text" to "hello"))
            }
        }
        // 2nd admitted (daily=2, window=2).
        guard.check("send_message", mapOf("chat_id" to 42L, "text" to "second"))
        // Window full -> rejected calls must not charge daily cap!
        repeat(5) {
            assertThrows<AntiSpamException> {
                guard.check("send_message", mapOf("chat_id" to 42L, "text" to "third-$it"))
            }
        }
        // Advance past window -> 3rd admitted (daily=3), proving none of the 10 rejections charged dailyMax.
        clock.advance(Duration.ofSeconds(61))
        assertDoesNotThrow {
            guard.check("send_message", mapOf("chat_id" to 42L, "text" to "third-allowed"))
        }
        // 4th hits daily cap.
        val dailyEx = assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 42L, "text" to "fourth-blocked"))
        }
        assertTrue(dailyEx.message.contains("daily limit 3/day reached"))
        assertEquals(null, dailyEx.retryAfterMs)
    }

    @Test
    fun `idle windows dedup entries and stale daily counters are evicted`() {
        val clock = MutableClock(Instant.parse("2026-12-26T23:55:00Z"))
        val props = AntiSpamProperties(overridesFile = null)
        val guard = AntiSpamGuardService(
            props = props,
            meterRegistry = SimpleMeterRegistry(),
            policy = AntiSpamPolicyService(props),
            clock = clock,
            sweepIntervalMs = 60_000L,
        )

        repeat(50) { i ->
            guard.check("send_message", mapOf("chat_id" to (1000L + i), "text" to "msg-$i"))
        }
        guard.check("create_topic", mapOf("chat_id" to 2000L))
        assertEquals(51, guard.trackedWindowCount())
        assertEquals(50, guard.trackedDedupCount())
        assertEquals(1, guard.trackedDailyCounterCount())

        // Advance past the 60s window & dedup window, still same UTC day.
        clock.advance(Duration.ofSeconds(65))
        guard.check("send_message", mapOf("chat_id" to 9999L, "text" to "fresh"))
        assertEquals(1, guard.trackedWindowCount())
        assertEquals(1, guard.trackedDedupCount())
        // create_topic still has an active daily counter for today, so it stays until UTC rollover.
        assertEquals(1, guard.trackedDailyCounterCount())

        // Advance past UTC midnight -> daily counter rolls over and idle state is completely evicted.
        clock.advance(Duration.ofMinutes(10))
        guard.evictIdle()
        assertEquals(0, guard.trackedWindowCount())
        assertEquals(0, guard.trackedDedupCount())
        assertEquals(0, guard.trackedDailyCounterCount())
        assertEquals(0, guard.trackedAccountCount())
    }

    @Test
    fun `bounded capacity never evicts an active limit`() {
        val clock = MutableClock(Instant.parse("2026-12-26T12:00:00Z"))
        val props = AntiSpamProperties(overridesFile = null)
        val guard = AntiSpamGuardService(
            props = props,
            meterRegistry = SimpleMeterRegistry(),
            policy = AntiSpamPolicyService(props),
            clock = clock,
            maxActiveWindowsPerTool = 4,
            maxActiveDedupPerTool = 16,
        )

        // Exhaust external limit on target chat 100.
        repeat(6) {
            guard.check("send_message", mapOf("chat_id" to 100L, "text" to "a-$it"))
        }
        assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 100L, "text" to "a-7"))
        }

        // Fill remaining 3 active slots with other chats.
        for (chat in 101L..103L) {
            guard.check("send_message", mapOf("chat_id" to chat, "text" to "other-$chat"))
        }
        assertEquals(4, guard.trackedWindowCount())

        // Flooding additional distinct chats fails closed without evicting chat 100.
        for (chat in 104L..110L) {
            val capEx = assertThrows<AntiSpamException> {
                guard.check("send_message", mapOf("chat_id" to chat, "text" to "flood-$chat"))
            }
            assertTrue((capEx.retryAfterMs ?: 0L) > 0L)
        }
        assertEquals(4, guard.trackedWindowCount())

        // Target chat 100 must STILL be blocked!
        assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 100L, "text" to "still-blocked"))
        }

        // Once the window expires, idle slots are evicted and new chats succeed again.
        clock.advance(Duration.ofSeconds(61))
        assertDoesNotThrow {
            guard.check("send_message", mapOf("chat_id" to 200L, "text" to "after-expiry"))
        }
        assertEquals(1, guard.trackedWindowCount())
    }

    @Test
    fun `blocked calls addressed by username or phone do not log the username or phone`() {
        val client = mockk<TelegramClientService>()
        every { client.resolveUsername("secret_handle") } returns 505L
        every { client.resolvePhone("+15559876543") } returns 505L
        val resolver = EntityResolverService(client)
        val props = AntiSpamProperties(overridesFile = null)
        val guard = AntiSpamGuardService(
            props = props,
            meterRegistry = SimpleMeterRegistry(),
            policy = AntiSpamPolicyService(props),
            entityResolver = resolver,
        )

        val logger = LoggerFactory.getLogger(AntiSpamGuardService::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            guard.check("send_message", mapOf("chat_id" to "@secret_handle", "text" to "dup"))
            assertThrows<AntiSpamException> {
                guard.check("send_message", mapOf("chat_id" to "@secret_handle", "text" to "dup"))
            }
            assertThrows<AntiSpamException> {
                guard.check("send_message", mapOf("chat_id" to "+15559876543", "text" to "dup"))
            }
            val logs = appender.list.joinToString("\n") { it.formattedMessage }
            assertFalse(logs.contains("secret_handle"), "username leaked into logs: $logs")
            assertFalse(logs.contains("15559876543"), "phone number leaked into logs: $logs")
            val events = guard.popPendingEvents(10)
            assertEquals(2, events.size)
            assertTrue(events.all { it.chatId == 505L })
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `keyed send and schedule replay do not charge quota while new sends share resolved chat window`(
        @TempDir tempDir: Path,
    ) {
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val client = mockk<TelegramClientService>()
        every { client.resolveUsername("alias_chat") } returns 42L
        every { client.sendMessage(42L, any(), ParseMode.PLAIN, null, null) } answers {
            TelegramMessage(100, 42L, "chat", "me", text = secondArg(), date = Instant.now())
        }
        every { client.scheduleMessage(42L, any(), any(), any(), any(), any()) } answers {
            ScheduledMessage(TelegramMessage(101, 42L, "chat", "me", text = secondArg(), date = Instant.now()))
        }

        val registry = TelegramAccountRegistry().also {
            it.register(TelegramAccountRegistry.AccountHandle("work", client))
        }
        val accountContext = TelegramAccountContext(registry)
        val resolver = EntityResolverService(client, accountContext)
        val antiSpamProps = AntiSpamProperties(
            overridesFile = null,
            rules = mapOf(
                "send_message" to RuleProps(maxOps = 2, maxOpsExternal = 2, windowMs = 60_000L, windowMsExternal = 60_000L, keyField = "chat_id"),
                "schedule_message" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 60_000L, windowMsExternal = 60_000L, keyField = "chat_id"),
            ),
        )
        val antiSpam = AntiSpamGuardService(
            props = antiSpamProps,
            meterRegistry = SimpleMeterRegistry(),
            policy = AntiSpamPolicyService(antiSpamProps),
            accountContext = accountContext,
            entityResolver = resolver,
        )
        val opGuard = OperationGuardService(ServerModeProperties(readOnly = false), antiSpam)
        val sendOps = SendOperationService(
            accountContext,
            mockk { every { applicationDataDirectory } returns tempDir },
            mapper,
        )
        val sendTool = SendMessageTool(
            client, resolver, mockk(relaxed = true), opGuard, mockk(relaxed = true), mapper, SimpleMeterRegistry(), sendOps,
        )
        val scheduleTool = ScheduleMessageTool(
            client, resolver, mockk(relaxed = true), opGuard, mockk(relaxed = true), mapper, SimpleMeterRegistry(), sendOps,
        )
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)

        accountContext.withAccount("work") {
            val first = mapOf<String, Any>("chat_id" to "@alias_chat", "text" to "one", "idempotency_key" to "k1")
            assertFalse(sendTool.executeChecked(exchange, first).isError)
            // Replaying the same receipt (even 5 times, even with numeric spelling) charges 0 quota.
            repeat(5) {
                val replay = sendTool.executeChecked(exchange, first + ("chat_id" to " 042 "))
                assertFalse(replay.isError)
            }
            // Second distinct keyed send uses the second slot of chat 42 (via numeric spelling).
            assertFalse(
                sendTool.executeChecked(
                    exchange,
                    mapOf("chat_id" to 42, "text" to "two", "idempotency_key" to "k2"),
                ).isError,
            )
            // Third distinct send to the same chat hits the limit.
            assertTrue(
                sendTool.executeChecked(
                    exchange,
                    mapOf("chat_id" to "042", "text" to "three", "idempotency_key" to "k3"),
                ).isError,
            )

            // Same for schedule_message: replay does not charge quota, new send hits 1/min.
            val future = Instant.now().plusSeconds(600).epochSecond
            val sched1 = mapOf<String, Any>(
                "chat_id" to "@alias_chat", "text" to "later-1", "send_at" to future, "idempotency_key" to "s1",
            )
            assertFalse(scheduleTool.executeChecked(exchange, sched1).isError)
            assertFalse(scheduleTool.executeChecked(exchange, sched1).isError)
            assertTrue(
                scheduleTool.executeChecked(
                    exchange,
                    mapOf("chat_id" to 42, "text" to "later-2", "send_at" to future, "idempotency_key" to "s2"),
                ).isError,
            )
        }
    }

    private fun clockedGuard(
        clock: Clock,
        rules: Map<String, RuleProps> = emptyMap(),
        internalChatIds: List<Long> = emptyList(),
        entityResolver: EntityResolverService? = null,
        maxActiveWindowsPerTool: Int = AntiSpamGuardService.DEFAULT_MAX_ACTIVE_WINDOWS_PER_TOOL,
    ): AntiSpamGuardService {
        val props = AntiSpamProperties(rules = rules, internalChatIds = internalChatIds, overridesFile = null)
        return AntiSpamGuardService(
            props = props,
            meterRegistry = SimpleMeterRegistry(),
            policy = AntiSpamPolicyService(props),
            entityResolver = entityResolver,
            clock = clock,
            maxActiveWindowsPerTool = maxActiveWindowsPerTool,
        )
    }

    @Test
    fun `an undeclared chat argument cannot select a second window for a tool without a destination`() {
        val client = mockk<TelegramClientService>()
        every { client.resolveUsername("ops_admin") } returns 99L
        val clock = MutableClock(Instant.parse("2026-12-26T12:00:00Z"))
        for (extra in listOf("chat_id" to "@ops_admin", "chat_id" to 99L, "to_chat_id" to 99L)) {
            val guard = clockedGuard(clock, internalChatIds = listOf(99L), entityResolver = EntityResolverService(client))
            guard.check("create_channel", mapOf("title" to "first", "confirmed" to true))
            assertThrows<AntiSpamException>("undeclared $extra opened another window") {
                guard.check("create_channel", mapOf("title" to "second", "confirmed" to true, extra))
            }
        }

        // The same holds when an operator scopes such a tool by a field it does not have.
        val keyed = clockedGuard(
            clock,
            rules = mapOf("create_channel" to RuleProps(maxOps = 1, windowMs = 60_000L, keyField = "chat_id")),
        )
        keyed.check("create_channel", mapOf("title" to "first", "chat_id" to 1L))
        assertThrows<AntiSpamException> {
            keyed.check("create_channel", mapOf("title" to "second", "chat_id" to 2L))
        }

        // forward_message only has to_chat_id; an extra chat_id must not make an external target internal.
        val forward = clockedGuard(
            clock,
            rules = mapOf("forward_message" to RuleProps(maxOps = 30, maxOpsExternal = 1, windowMs = 60_000L)),
            internalChatIds = listOf(99L),
        )
        forward.check("forward_message", mapOf("from_chat_id" to 1L, "to_chat_id" to 5L, "message_ids" to listOf(1)))
        assertThrows<AntiSpamException> {
            forward.check(
                "forward_message",
                mapOf("from_chat_id" to 1L, "to_chat_id" to 5L, "message_ids" to listOf(2), "chat_id" to 99L),
            )
        }
    }

    @Test
    fun `neither a stale sweep nor a clock rollback reopens a newer day's allowance`() {
        val clock = MutableClock(Instant.parse("2026-12-27T00:00:01Z"))
        val guard = clockedGuard(
            clock,
            rules = mapOf("create_topic" to RuleProps(maxOps = 5, windowMs = 1_000L, keyField = "chat_id", dailyMax = 1)),
        )
        guard.check("create_topic", mapOf("chat_id" to 1L))

        // A sweep that read the clock before midnight, or a clock set back, sees yesterday's date.
        clock.advance(Duration.ofSeconds(-2))
        guard.evictIdle()
        assertEquals(1, guard.trackedDailyCounterCount(), "A sweep for an older day dropped the newer day's count")
        assertThrows<AntiSpamException> { guard.check("create_topic", mapOf("chat_id" to 2L)) }

        clock.advance(Duration.ofMinutes(5))
        val blocked = assertThrows<AntiSpamException> { guard.check("create_topic", mapOf("chat_id" to 3L)) }
        assertTrue(blocked.message.contains("daily limit 1/day"), blocked.message)

        // The next real day still starts from zero.
        clock.advance(Duration.ofDays(1))
        assertDoesNotThrow { guard.check("create_topic", mapOf("chat_id" to 4L)) }
    }

    @Test
    fun `sends counted while the clock is behind still belong to the newer day`() {
        val clock = MutableClock(Instant.parse("2026-12-27T00:00:01Z"))
        val guard = clockedGuard(
            clock,
            rules = mapOf("create_topic" to RuleProps(maxOps = 5, windowMs = 1_000L, keyField = "chat_id", dailyMax = 2)),
        )
        guard.check("create_topic", mapOf("chat_id" to 1L))
        clock.advance(Duration.ofSeconds(-2))
        guard.check("create_topic", mapOf("chat_id" to 2L))
        clock.advance(Duration.ofSeconds(4))
        assertThrows<AntiSpamException> { guard.check("create_topic", mapOf("chat_id" to 3L)) }
    }

    @Test
    fun `a chat that already has a window is admitted at capacity while a new chat is refused`() {
        val clock = MutableClock(Instant.parse("2026-12-26T12:00:00Z"))
        val guard = clockedGuard(
            clock,
            rules = mapOf(
                "edit_message" to RuleProps(
                    maxOps = 1, windowMs = 1_000L,
                    maxOpsExternal = 1, windowMsExternal = 60_000L,
                    keyField = "chat_id",
                ),
            ),
            internalChatIds = listOf(99L),
            maxActiveWindowsPerTool = 2,
        )
        guard.check("edit_message", mapOf("chat_id" to 99L))
        guard.check("edit_message", mapOf("chat_id" to 500L))

        clock.advance(Duration.ofSeconds(2))
        assertDoesNotThrow { guard.check("edit_message", mapOf("chat_id" to 99L)) }
        assertEquals(2, guard.trackedWindowCount())
        val refused = assertThrows<AntiSpamException> { guard.check("edit_message", mapOf("chat_id" to 501L)) }
        assertTrue(refused.message.contains("capacity"), refused.message)
    }

    @Test
    fun `a custom key that is not the destination keeps separate internal and external windows`() {
        val clock = MutableClock(Instant.parse("2026-12-26T12:00:00Z"))
        val guard = clockedGuard(
            clock,
            rules = mapOf(
                "forward_message" to RuleProps(
                    maxOps = 10, windowMs = 1_000L,
                    maxOpsExternal = 2, windowMsExternal = 60_000L,
                    keyField = "from_chat_id",
                ),
            ),
            internalChatIds = listOf(99L),
        )
        fun forward(to: Long, id: Int) = guard.check(
            "forward_message",
            mapOf("from_chat_id" to 1L, "to_chat_id" to to, "message_ids" to listOf(id)),
        )
        forward(500L, 1)
        forward(501L, 2)
        clock.advance(Duration.ofSeconds(2))
        forward(99L, 3)
        val blocked = assertThrows<AntiSpamException> { forward(502L, 4) }
        assertTrue(blocked.message.contains("rate limit"), blocked.message)
    }

    @Test
    fun `an expired internal window frees its capacity slot without evicting a live external window`() {
        val clock = MutableClock(Instant.parse("2026-12-26T12:00:00Z"))
        val guard = clockedGuard(
            clock,
            rules = mapOf(
                "edit_message" to RuleProps(
                    maxOps = 1, windowMs = 1_000L,
                    maxOpsExternal = 1, windowMsExternal = 60_000L,
                    keyField = "chat_id",
                ),
            ),
            internalChatIds = listOf(99L),
            maxActiveWindowsPerTool = 2,
        )
        guard.check("edit_message", mapOf("chat_id" to 99L))
        guard.check("edit_message", mapOf("chat_id" to 500L))
        clock.advance(Duration.ofSeconds(2))
        assertDoesNotThrow { guard.check("edit_message", mapOf("chat_id" to 501L)) }
        val stillLive = assertThrows<AntiSpamException> { guard.check("edit_message", mapOf("chat_id" to 502L)) }
        assertTrue(stillLive.message.contains("rate limit") || stillLive.message.contains("capacity"), stillLive.message)
    }

    @Test
    fun `edit_message admits and edits the single chat it resolved`() {
        var lookups = 0
        val resolver = mockk<EntityResolverService>()
        every { resolver.resolve(any<Any>()) } answers {
            lookups += 1
            if (lookups == 1) 111L else 222L
        }
        val guard = clockedGuard(
            MutableClock(Instant.parse("2026-12-26T12:00:00Z")),
            rules = mapOf("edit_message" to RuleProps(maxOps = 1, windowMs = 60_000L, keyField = "chat_id")),
            entityResolver = resolver,
        )
        val client = mockk<TelegramClientService>()
        every { client.editMessage(any(), any(), any(), any()) } returns
            TelegramMessage(1, 111L, "chat", "me", text = "x", date = Instant.EPOCH)
        val tool = EditMessageTool(
            client, resolver, mockk(relaxed = true),
            OperationGuardService(ServerModeProperties(readOnly = false), guard),
            mockk(relaxed = true), jacksonObjectMapper().findAndRegisterModules(), SimpleMeterRegistry(),
        )
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)
        assertFalse(tool.executeChecked(exchange, mapOf("chat_id" to "@moving_chat", "message_id" to 1, "text" to "x")).isError)
        assertEquals(1, lookups)
        verify { client.editMessage(111L, 1L, "x", ParseMode.PLAIN) }
        assertThrows<AntiSpamException> { guard.check("edit_message", mapOf("chat_id" to 111L, "message_id" to 2, "text" to "y")) }
        assertDoesNotThrow { guard.check("edit_message", mapOf("chat_id" to 222L, "message_id" to 2, "text" to "y")) }
    }

    @Test
    fun `a failed lookup started by the guard never puts the identifier into any log`() {
        val client = mockk<TelegramClientService>()
        every { client.resolveUsername(any()) } throws TelegramApiException(400, "USERNAME_NOT_OCCUPIED")
        every { client.resolvePhone(any()) } throws TelegramApiException(404, "Not Found")
        val resolver = EntityResolverService(client)
        val guard = clockedGuard(MutableClock(Instant.parse("2026-12-26T12:00:00Z")), entityResolver = resolver)
        val opGuard = OperationGuardService(ServerModeProperties(readOnly = false), guard)
        val guardrails = mockk<GuardrailService>(relaxed = true)
        val audit = mockk<AuditService>(relaxed = true)
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val press = PressInlineButtonTool(
            client, resolver, guardrails, opGuard, audit, mapper, SimpleMeterRegistry(),
            InlineButtonTokens(), McpSecurityProperties(),
        )
        val edit = EditMessageTool(client, resolver, guardrails, opGuard, audit, mapper, SimpleMeterRegistry())

        val logger = LoggerFactory.getLogger("dev.telegrammcp") as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            // The handler rejects this token by itself; the guard must not look the chat up first.
            val pressed = press.executeChecked(
                exchange, mapOf("chat_id" to "@secret_handle", "message_id" to 1, "button_token" to "not a token"),
            )
            assertTrue(pressed.isError)
            verify(exactly = 0) { client.resolveUsername(any()) }

            for (chat in listOf("@secret_handle", "+15559876543", "+1555bad9876543")) {
                val edited = edit.executeChecked(exchange, mapOf("chat_id" to chat, "message_id" to 1, "text" to "x"))
                assertTrue(edited.isError)
                assertTrue((edited.content.first() as McpSchema.TextContent).text().contains("chat_id"))
            }
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
        val logs = appender.list.joinToString("\n") { event ->
            event.formattedMessage + "\n" +
                generateSequence(event.throwableProxy) { it.cause }.joinToString("\n") { "${it.className}: ${it.message}" }
        }
        assertTrue(appender.list.any { it.throwableProxy != null }, "The handler failure path was not exercised")
        for (secret in listOf("secret_handle", "9876543")) {
            assertFalse(logs.contains(secret), "identifier leaked into logs: $logs")
        }
    }

    private class MutableClock(private var current: Instant) : Clock() {
        fun advance(duration: Duration) {
            current = current.plus(duration)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current
    }
}

package dev.telegrammcp.server.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.McpCallCancellation
import dev.telegrammcp.server.client.TelegramAccountContext
import dev.telegrammcp.server.client.TelegramAccountRegistry
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.client.ToolCallDeadline
import dev.telegrammcp.server.config.AntiSpamProperties
import dev.telegrammcp.server.config.AntiSpamProperties.RuleProps
import dev.telegrammcp.server.config.ServerModeProperties
import dev.telegrammcp.server.exception.AntiSpamException
import dev.telegrammcp.server.exception.FileSecurityException
import dev.telegrammcp.server.exception.InvalidToolInputException
import dev.telegrammcp.server.exception.SendOutcomeUnknownException
import dev.telegrammcp.server.exception.TelegramApiException
import dev.telegrammcp.server.exception.TelegramTimeoutException
import dev.telegrammcp.server.model.EntityIdentifier
import dev.telegrammcp.server.model.ParseMode
import dev.telegrammcp.server.model.ScheduledMessage
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.tool.executeChecked
import dev.telegrammcp.server.tool.media.SendAlbumTool
import dev.telegrammcp.server.tool.media.SendFileTool
import dev.telegrammcp.server.tool.message.CreatePollTool
import dev.telegrammcp.server.tool.message.ForwardMessageTool
import dev.telegrammcp.server.tool.message.ReplyToMessageTool
import dev.telegrammcp.server.tool.message.RescheduleMessageTool
import dev.telegrammcp.server.tool.message.ScheduleMessageTool
import dev.telegrammcp.server.tool.message.SendLocationTool
import dev.telegrammcp.server.tool.message.SendMessageTool
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AntiSpamGlobalDailySendCapTest {

    @TempDir
    lateinit var tempDir: Path

    private val mapper = jacksonObjectMapper().findAndRegisterModules()

    private fun fakePaths(root: Path = tempDir): PlatformPaths = mockk {
        every { applicationDataDirectory } returns root
    }

    private fun newGuard(
        cap: Int,
        clock: Clock = MutableClock(Instant.parse("2026-12-26T18:30:00Z")),
        internalChatIds: List<Long> = emptyList(),
        rules: Map<String, RuleProps> = emptyMap(),
        accountContext: TelegramAccountContext? = null,
        root: Path = tempDir,
        policyOut: ((AntiSpamPolicyService) -> Unit)? = null,
    ): AntiSpamGuardService {
        val props = AntiSpamProperties(
            enabled = true,
            internalChatIds = internalChatIds,
            globalDailySendCap = cap,
            rules = rules,
            overridesFile = null,
        )
        val policy = AntiSpamPolicyService(props)
        policyOut?.invoke(policy)
        return AntiSpamGuardService(
            props = props,
            meterRegistry = SimpleMeterRegistry(),
            policy = policy,
            accountContext = accountContext,
            entityResolver = null,
            platformPaths = fakePaths(root),
            clock = clock,
        )
    }

    @Test
    fun `cap is off by default and creates no state directory or file`() {
        val props = AntiSpamProperties(overridesFile = null)
        assertEquals(0, props.globalDailySendCap)

        val guard = newGuard(cap = 0)
        repeat(20) { i ->
            guard.check("send_message", mapOf("chat_id" to (1000L + i), "text" to "msg-$i"))
        }

        val storeDir = tempDir.resolve(AntiSpamDailySendStore.DIRECTORY_NAME)
        assertFalse(Files.exists(storeDir), "cap=0 must not create any store directory or file")
    }

    @Test
    fun `negative globalDailySendCap is rejected at startup`() {
        val ex = assertThrows<IllegalArgumentException> {
            AntiSpamProperties(globalDailySendCap = -1, overridesFile = null)
        }
        assertTrue(ex.message.orEmpty().contains("global-daily-send-cap"))
    }

    @Test
    fun `disabled guard with positive globalDailySendCap logs one startup warning and stays inactive`() {
        val logger = LoggerFactory.getLogger(AntiSpamGuardService::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val disabledWithCap = AntiSpamProperties(enabled = false, globalDailySendCap = 5, overridesFile = null)
            val guard = AntiSpamGuardService(
                props = disabledWithCap,
                meterRegistry = SimpleMeterRegistry(),
                policy = AntiSpamPolicyService(disabledWithCap),
                platformPaths = fakePaths(),
            )
            repeat(10) { i ->
                assertDoesNotThrow {
                    guard.check("send_message", mapOf("chat_id" to (100L + i), "text" to "msg-$i"))
                }
            }
            assertFalse(Files.exists(tempDir.resolve(AntiSpamDailySendStore.DIRECTORY_NAME)))

            val warnings = appender.list.filter { it.level == Level.WARN }
            assertEquals(1, warnings.size, "Expected exactly one startup WARN, got: ${warnings.map { it.formattedMessage }}")
            val message = warnings.single().formattedMessage
            assertTrue(message.contains("anti-spam.enabled=false"), message)
            assertTrue(message.contains("global-daily-send-cap=5"), message)

            // No warning when cap is 0 or when the guard is enabled.
            appender.list.clear()
            val disabledNoCap = AntiSpamProperties(enabled = false, globalDailySendCap = 0, overridesFile = null)
            AntiSpamGuardService(disabledNoCap, SimpleMeterRegistry(), AntiSpamPolicyService(disabledNoCap))
            val enabledWithCap = AntiSpamProperties(enabled = true, globalDailySendCap = 5, overridesFile = null)
            AntiSpamGuardService(
                enabledWithCap,
                SimpleMeterRegistry(),
                AntiSpamPolicyService(enabledWithCap),
                platformPaths = fakePaths(),
            )
            assertTrue(appender.list.none { it.level == Level.WARN })
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `sends across many external and internal chats hit the cap with retry-after to next UTC midnight`() {
        // 2026-12-26T23:55:00Z -> 5 minutes (300_000 ms) until 2026-12-27T00:00:00Z.
        val clock = MutableClock(Instant.parse("2026-12-26T23:55:00Z"))
        val guard = newGuard(cap = 5, clock = clock, internalChatIds = listOf(99L))

        // 3 sends to distinct external chats + 2 sends to internal chat = 5.
        guard.check("send_message", mapOf("chat_id" to 101L, "text" to "e1"))
        guard.check("send_message", mapOf("chat_id" to 102L, "text" to "e2"))
        guard.check("send_message", mapOf("chat_id" to 103L, "text" to "e3"))
        guard.check("send_message", mapOf("chat_id" to 99L, "text" to "i1"))
        guard.check("send_message", mapOf("chat_id" to 99L, "text" to "i2"))

        // Next send to an external chat is blocked.
        val extEx = assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 104L, "text" to "e4"))
        }
        assertTrue(extEx.message.contains("account-wide daily send cap"))
        assertEquals(300_000L, extEx.retryAfterMs)

        // Internal chat is ALSO blocked by the account-wide cap.
        val intEx = assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 99L, "text" to "i3"))
        }
        assertTrue(intEx.message.contains("account-wide daily send cap"))
        assertEquals(300_000L, intEx.retryAfterMs)

        // Server's own notifier bypass stays exempt.
        assertDoesNotThrow {
            guard.withBypass {
                guard.check("send_message", mapOf("chat_id" to 99L, "text" to "anti-spam digest"))
            }
        }

        // Verify persisted JSON contains strictly date and count.
        val stateFile = AntiSpamDailySendStore(fakePaths()).stateFileFor("default")
        assertTrue(Files.isRegularFile(stateFile))
        val node = mapper.readTree(Files.readString(stateFile)) as ObjectNode
        assertEquals(setOf("date", "count"), node.fieldNames().asSequence().toSet())
        assertEquals("2026-12-26", node["date"].asText())
        assertEquals(5L, node["count"].asLong())
    }

    @Test
    fun `mixed outgoing tools share the cap while non-send write tools are not counted`() {
        val guard = newGuard(cap = 13)

        guard.check("send_message", mapOf("chat_id" to 1L, "text" to "m1"))
        guard.check("reply_to_message", mapOf("chat_id" to 2L, "message_id" to 1, "text" to "m2"))
        guard.check("send_file", mapOf("chat_id" to 3L, "file_path" to "a.txt"))
        guard.check("send_voice", mapOf("chat_id" to 4L, "file_path" to "a.ogg"))
        guard.check("send_sticker", mapOf("chat_id" to 5L, "file_path" to "a.webp"))
        guard.check("send_location", mapOf("chat_id" to 6L, "latitude" to 0.0, "longitude" to 0.0))
        guard.check("send_venue", mapOf("chat_id" to 7L, "title" to "t", "address" to "a"))
        guard.check("send_contact", mapOf("chat_id" to 8L, "phone_number" to "+15551234567", "first_name" to "A"))
        guard.check("create_poll", mapOf("chat_id" to 9L, "question" to "q", "options" to listOf("a", "b")))
        guard.check("schedule_message", mapOf("chat_id" to 10L, "text" to "later", "send_at" to 9_999_999))
        guard.check("forward_message", mapOf("from_chat_id" to 1L, "to_chat_id" to 11L, "message_ids" to listOf(1)))
        guard.check(
            "send_album",
            mapOf("chat_id" to 12L, "items" to listOf(mapOf("file_path" to "a.jpg"), mapOf("file_path" to "b.jpg"))),
        )

        // 14th outgoing message via any send tool is rejected.
        assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 13L, "text" to "overflow"))
        }

        // Non-send write tools are NOT counted and continue to work.
        assertDoesNotThrow {
            guard.check("edit_message", mapOf("chat_id" to 1L, "message_id" to 1, "text" to "edited"))
            guard.check("send_reaction", mapOf("chat_id" to 1L, "message_id" to 1, "emoji" to "👍"))
            guard.check("remove_reaction", mapOf("chat_id" to 1L, "message_id" to 1, "emoji" to "👍"))
            guard.check("save_draft", mapOf("chat_id" to 1L, "text" to "draft"))
            guard.check("clear_draft", mapOf("chat_id" to 1L))
            guard.check("send_chat_action", mapOf("chat_id" to 1L, "action" to "typing"))
            guard.check("reschedule_message", mapOf("chat_id" to 10L, "message_id" to 1, "send_at" to 9_999_999))
            guard.check("cancel_scheduled_message", mapOf("chat_id" to 10L, "message_id" to 1))
        }
    }

    @Test
    fun `forwarding N messages or sending an N-item album costs N and rejects whole call when insufficient`() {
        val guard = newGuard(cap = 5)

        // Forward 3 messages -> count = 3 (remaining = 2).
        guard.check("forward_message", mapOf("from_chat_id" to 1L, "to_chat_id" to 2L, "message_ids" to listOf(10, 11, 12)))

        // Album of 3 items requires 3 > remaining 2 -> whole call rejected, nothing charged.
        val albumEx = assertThrows<AntiSpamException> {
            guard.check(
                "send_album",
                mapOf("chat_id" to 3L, "items" to listOf(mapOf("a" to 1), mapOf("a" to 2), mapOf("a" to 3))),
            )
        }
        assertTrue(albumEx.message.contains("account-wide daily send cap"))
        assertTrue(albumEx.message.contains("3 messages"))
        assertTrue(albumEx.message.contains("2 remaining"))

        // Forward of 4 messages also rejected, nothing charged.
        assertThrows<AntiSpamException> {
            guard.check("forward_message", mapOf("from_chat_id" to 1L, "to_chat_id" to 4L, "message_ids" to listOf(1, 2, 3, 4)))
        }

        // Remaining allowance is still 2 -> 2-item album succeeds (count = 5).
        assertDoesNotThrow {
            guard.check(
                "send_album",
                mapOf("chat_id" to 3L, "items" to listOf(mapOf("a" to 1), mapOf("a" to 2))),
            )
        }

        // Next 1-message send is rejected.
        assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 5L, "text" to "one-too-many"))
        }
    }

    @Test
    fun `runtime overrides cannot raise or disable the account-wide daily cap`() {
        lateinit var policy: AntiSpamPolicyService
        val guard = newGuard(cap = 2) { policy = it }
        policy.setOverride("send_message", RuleProps(maxOps = 60, maxOpsExternal = 60, dailyMax = 500, exempt = true))

        guard.check("send_message", mapOf("chat_id" to 1L, "text" to "one"))
        guard.check("send_message", mapOf("chat_id" to 2L, "text" to "two"))
        assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 3L, "text" to "three"))
        }
    }

    @Test
    fun `two accounts have isolated account-wide caps and separate persisted state`() {
        val registry = TelegramAccountRegistry().also {
            it.register(TelegramAccountRegistry.AccountHandle("work", mockk<TelegramClientService>(relaxed = true)))
            it.register(TelegramAccountRegistry.AccountHandle("personal", mockk<TelegramClientService>(relaxed = true)))
        }
        val context = TelegramAccountContext(registry)
        val guard = newGuard(cap = 2, accountContext = context)

        context.withAccount("work") {
            guard.check("send_message", mapOf("chat_id" to 10L, "text" to "w1"))
            guard.check("send_message", mapOf("chat_id" to 11L, "text" to "w2"))
            assertThrows<AntiSpamException> {
                guard.check("send_message", mapOf("chat_id" to 12L, "text" to "w3"))
            }
        }

        context.withAccount("personal") {
            assertDoesNotThrow {
                guard.check("send_message", mapOf("chat_id" to 10L, "text" to "p1"))
                guard.check("send_message", mapOf("chat_id" to 11L, "text" to "p2"))
            }
            assertThrows<AntiSpamException> {
                guard.check("send_message", mapOf("chat_id" to 12L, "text" to "p3"))
            }
        }
    }

    @Test
    fun `persisted daily count survives restart and resets on UTC day rollover`() {
        val clock = MutableClock(Instant.parse("2026-12-26T23:50:00Z"))
        val beforeRestart = newGuard(cap = 3, clock = clock)
        beforeRestart.check("send_message", mapOf("chat_id" to 1L, "text" to "a"))
        beforeRestart.check("send_message", mapOf("chat_id" to 2L, "text" to "b"))

        // Simulate server restart with a brand-new AntiSpamGuardService instance.
        val afterRestart = newGuard(cap = 3, clock = clock)
        assertDoesNotThrow {
            afterRestart.check("send_message", mapOf("chat_id" to 3L, "text" to "c"))
        }
        assertThrows<AntiSpamException> {
            afterRestart.check("send_message", mapOf("chat_id" to 4L, "text" to "d"))
        }

        // Advance past UTC midnight -> count rolls over cleanly to 0 for the new day.
        clock.advance(Duration.ofMinutes(15))
        assertDoesNotThrow {
            afterRestart.check("send_message", mapOf("chat_id" to 4L, "text" to "new-day-1"))
            afterRestart.check("send_message", mapOf("chat_id" to 5L, "text" to "new-day-2"))
            afterRestart.check("send_message", mapOf("chat_id" to 6L, "text" to "new-day-3"))
        }
        assertThrows<AntiSpamException> {
            afterRestart.check("send_message", mapOf("chat_id" to 7L, "text" to "new-day-4"))
        }
    }

    @Test
    fun `corrupt state and save failures reject sends instead of resetting to zero`() {
        val clock = MutableClock(Instant.parse("2026-12-26T12:00:00Z"))
        val guard = newGuard(cap = 5, clock = clock)
        guard.check("send_message", mapOf("chat_id" to 1L, "text" to "initial"))

        val stateFile = AntiSpamDailySendStore(fakePaths()).stateFileFor("default")
        val corruptPayloads = listOf(
            "{not-json",
            "",
            """{"date":"2026-12-26"}""",
            """{"date":"2026-12-26","count":-1}""",
            """{"date":"2026-12-26","count":1,"extra":true}""",
            """{"date":"2099-01-01","count":1}""",
            // Ambiguous: a lenient parser would read these as a lower count.
            """{"date":"2026-12-26","count":5,"count":0}""",
            """{"date":"2099-01-01","date":"2026-12-26","count":0}""",
            """{"date":"2026-12-26","count":0}{"date":"2026-12-26","count":5}""",
            """{"date":"2026-12-26","count":0} garbage""",
        )
        for (payload in corruptPayloads) {
            Files.writeString(stateFile, payload)
            val ex = assertThrows<AntiSpamException>("expected rejection for payload: $payload") {
                guard.check("send_message", mapOf("chat_id" to 2L, "text" to "blocked-$payload"))
            }
            assertTrue(ex.message.contains("account-wide daily send cap state"))
            assertEquals(null, ex.retryAfterMs)
            assertEquals(payload, Files.readString(stateFile), "A rejected state file must stay as evidence")
        }

        // Restore valid state (count = 1), then simulate disk write failure -> must reject and NOT consume window quota.
        Files.writeString(stateFile, """{"date":"2026-12-26","count":1}""")
        val strictGuard = newGuard(
            cap = 5,
            clock = clock,
            rules = mapOf("send_message" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 60_000L, keyField = "chat_id")),
        )
        mockkObject(DurableFiles)
        try {
            every { DurableFiles.write(any(), any()) } throws IOException("disk full")
            val ex = assertThrows<AntiSpamException> {
                strictGuard.check("send_message", mapOf("chat_id" to 42L, "text" to "save-fail"))
            }
            assertTrue(ex.message.contains("account-wide daily send cap state"))
        } finally {
            unmockkObject(DurableFiles)
        }

        // After disk recovers, chat 42's 1/min window must still be available (failed save consumed no quota).
        assertDoesNotThrow {
            strictGuard.check("send_message", mapOf("chat_id" to 42L, "text" to "after-recovery"))
        }
    }

    @Test
    fun `concurrent sends racing at the account-wide cap admit exactly the cap`() {
        val guard = newGuard(cap = 7)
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
                        guard.check("send_message", mapOf("chat_id" to (5000L + i), "text" to "concurrent-$i"))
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
        assertEquals(7, admitted.get())
        assertEquals(threads - 7, rejected.get())

        val stateFile = AntiSpamDailySendStore(fakePaths()).stateFileFor("default")
        val node = mapper.readTree(Files.readString(stateFile)) as ObjectNode
        assertEquals(7L, node["count"].asLong())
    }

    @Test
    fun `keyed send replay does not charge the cap and failed or unknown sends stay charged`() {
        val client = mockk<TelegramClientService>()
        val registry = TelegramAccountRegistry().also {
            it.register(TelegramAccountRegistry.AccountHandle("work", client))
        }
        val accountContext = TelegramAccountContext(registry)
        val resolver = EntityResolverService(client, accountContext)
        val clock = MutableClock(Instant.parse("2026-12-26T15:00:00Z"))
        val guard = newGuard(cap = 3, clock = clock, accountContext = accountContext)
        val opGuard = OperationGuardService(ServerModeProperties(readOnly = false), guard)
        val sendOps = SendOperationService(accountContext, fakePaths(), mapper)
        val tool = SendMessageTool(
            client, resolver, mockk(relaxed = true), opGuard, mockk(relaxed = true), mapper, SimpleMeterRegistry(), sendOps,
        )
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)

        every { client.sendMessage(10L, "ok", ParseMode.PLAIN, null, null) } returns
            TelegramMessage(1, 10L, "chat", "me", text = "ok", date = clock.instant())
        every { client.sendMessage(20L, "unknown", ParseMode.PLAIN, null, null) } throws
            SendOutcomeUnknownException(20L, cause = java.util.concurrent.TimeoutException())
        every { client.sendMessage(30L, "failed", ParseMode.PLAIN, null, null) } throws
            TelegramApiException(500, "INTERNAL")

        accountContext.withAccount("work") {
            // 1. Keyed send succeeds (count = 1); replaying it 5 times charges nothing.
            val args1 = mapOf<String, Any>("chat_id" to 10, "text" to "ok", "idempotency_key" to "k1")
            assertFalse(tool.executeChecked(exchange, args1).isError)
            repeat(5) {
                val replay = tool.executeChecked(exchange, args1)
                assertFalse(replay.isError)
            }

            // 2. Admitted send whose outcome is UNKNOWN stays charged (count = 2); replaying UNKNOWN charges nothing.
            val args2 = mapOf<String, Any>("chat_id" to 20, "text" to "unknown", "idempotency_key" to "k2")
            assertTrue(tool.executeChecked(exchange, args2).isError)
            assertFalse(tool.executeChecked(exchange, args2).isError) // returns UNKNOWN receipt

            // 3. Admitted send that fails after admission stays charged (count = 3, no refund).
            assertTrue(tool.executeChecked(exchange, mapOf("chat_id" to 30, "text" to "failed")).isError)

            // 4. Cap (3) is now exhausted -> 4th distinct send is blocked before calling Telegram!
            val blocked = tool.executeChecked(exchange, mapOf("chat_id" to 40, "text" to "fourth"))
            assertTrue(blocked.isError)
            verify(exactly = 0) { client.sendMessage(40L, any(), any(), any(), any()) }
        }
    }

    @Test
    fun `spring startup rejects negative cap and wires EntityResolverService and PlatformPaths when enabled`() {
        val failingRunner = ApplicationContextRunner()
            .withUserConfiguration(TestAntiSpamConfig::class.java)
            .withPropertyValues(
                "anti-spam.global-daily-send-cap=-1",
                "anti-spam.overrides-file=",
            )
        failingRunner.run { context ->
            assertTrue(context.startupFailure != null, "Negative global-daily-send-cap must fail Spring startup")
        }

        val client = mockk<TelegramClientService>()
        every { client.resolveUsername("spring_chat") } returns 777L
        val wiringRunner = ApplicationContextRunner()
            .withUserConfiguration(TestAntiSpamConfig::class.java)
            .withBean(TelegramClientService::class.java, { client })
            .withBean(PlatformPaths::class.java, { fakePaths() })
            .withBean(io.micrometer.core.instrument.MeterRegistry::class.java, { SimpleMeterRegistry() })
            .withBean(EntityResolverService::class.java)
            .withBean(AntiSpamPolicyService::class.java)
            .withBean(AntiSpamGuardService::class.java)
            .withPropertyValues(
                "anti-spam.global-daily-send-cap=2",
                "anti-spam.overrides-file=",
            )
        wiringRunner.run { context ->
            assertEquals(null, context.startupFailure)
            val guard = context.getBean(AntiSpamGuardService::class.java)
            guard.check("send_message", mapOf("chat_id" to "@spring_chat", "text" to "one"))
            guard.check("send_message", mapOf("chat_id" to 777, "text" to "two"))
            // Third call hits global cap = 2, proving PlatformPaths was injected.
            val capEx = assertThrows<AntiSpamException> {
                guard.check("send_message", mapOf("chat_id" to 888, "text" to "three"))
            }
            assertTrue(capEx.message.contains("account-wide daily send cap"))
            // Username resolved through injected EntityResolverService.
            verify(exactly = 1) { client.resolveUsername("spring_chat") }
        }
    }

    @Test
    fun `slow storage on one account never blocks a hash-colliding account or idle sweep`() {
        // "c0" and "an" are valid lowercase account labels with identical String.hashCode() (3117),
        // forcing the same ConcurrentHashMap bin.
        assertEquals("c0".hashCode(), "an".hashCode())
        val registry = TelegramAccountRegistry().also {
            it.register(TelegramAccountRegistry.AccountHandle("c0", mockk<TelegramClientService>(relaxed = true)))
            it.register(TelegramAccountRegistry.AccountHandle("an", mockk<TelegramClientService>(relaxed = true)))
        }
        val context = TelegramAccountContext(registry)
        val guard = newGuard(cap = 5, accountContext = context)
        val slowAccountFile = AntiSpamDailySendStore(fakePaths()).stateFileFor("c0")

        val enteredWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        mockkObject(DurableFiles)
        try {
            every { DurableFiles.write(any(), any()) } answers {
                val path = firstArg<Path>()
                if (path == slowAccountFile) {
                    enteredWrite.countDown()
                    assertTrue(releaseWrite.await(10, TimeUnit.SECONDS))
                }
                callOriginal()
            }

            val slowFuture = pool.submit {
                context.withAccount("c0") {
                    guard.check("send_message", mapOf("chat_id" to 1L, "text" to "slow"))
                }
            }
            assertTrue(enteredWrite.await(5, TimeUnit.SECONDS))

            // Unrelated account "an" (same CHM hash bin) and evictIdle() must complete immediately while "c0" is stuck.
            val fastDone = CountDownLatch(1)
            val fastFuture = pool.submit {
                context.withAccount("an") {
                    guard.check("send_message", mapOf("chat_id" to 2L, "text" to "fast"))
                }
                guard.evictIdle()
                fastDone.countDown()
            }
            assertTrue(
                fastDone.await(2, TimeUnit.SECONDS),
                "Unrelated account in the same map bin was blocked by slow disk I/O on another account",
            )
            fastFuture.get(2, TimeUnit.SECONDS)

            releaseWrite.countDown()
            slowFuture.get(5, TimeUnit.SECONDS)
        } finally {
            releaseWrite.countDown()
            pool.shutdownNow()
            unmockkObject(DurableFiles)
        }
    }

    @Test
    fun `waiting on account admission lock honors tool deadline and MCP cancellation`() {
        val registry = TelegramAccountRegistry().also {
            it.register(TelegramAccountRegistry.AccountHandle("work", mockk<TelegramClientService>(relaxed = true)))
        }
        val context = TelegramAccountContext(registry)
        val guard = newGuard(cap = 5, accountContext = context)

        val enteredWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)
        mockkObject(DurableFiles)
        try {
            every { DurableFiles.write(any(), any()) } answers {
                enteredWrite.countDown()
                assertTrue(releaseWrite.await(10, TimeUnit.SECONDS))
                callOriginal()
            }

            val holderFuture = pool.submit {
                context.withAccount("work") {
                    guard.check("send_message", mapOf("chat_id" to 1L, "text" to "holder"))
                }
            }
            assertTrue(enteredWrite.await(5, TimeUnit.SECONDS))

            // 1. Caller waiting on the same account with a short ToolCallDeadline must fail fast with TOOL_DEADLINE.
            val deadlineError = AtomicReference<Throwable?>()
            val deadlineFuture = pool.submit {
                context.withAccount("work") {
                    ToolCallDeadline.run(Duration.ofMillis(120)) {
                        try {
                            guard.check("send_message", mapOf("chat_id" to 2L, "text" to "deadline-waiter"))
                        } catch (error: Throwable) {
                            deadlineError.set(error)
                        }
                    }
                }
            }
            deadlineFuture.get(3, TimeUnit.SECONDS)
            val timeout = deadlineError.get() as? TelegramTimeoutException
            assertTrue(timeout != null, "Expected TelegramTimeoutException on deadline expiry, got: ${deadlineError.get()}")
            assertEquals(TelegramTimeoutException.Reason.TOOL_DEADLINE, timeout.reason)
            assertFalse(timeout.requestSent)

            // 2. Caller waiting on the same account must abort promptly on MCP cancellation.
            val cancelError = AtomicReference<Throwable?>()
            val cancelStarted = CountDownLatch(1)
            val cancelKey = "anti-spam-cancel-test"
            val cancelFuture = pool.submit {
                McpCallCancellation.bind(cancelKey)
                try {
                    context.withAccount("work") {
                        cancelStarted.countDown()
                        try {
                            guard.check("send_message", mapOf("chat_id" to 3L, "text" to "cancel-waiter"))
                        } catch (error: Throwable) {
                            cancelError.set(error)
                        }
                    }
                } finally {
                    McpCallCancellation.unbind()
                }
            }
            assertTrue(cancelStarted.await(5, TimeUnit.SECONDS))
            McpCallCancellation.cancel(cancelKey)
            cancelFuture.get(3, TimeUnit.SECONDS)
            val cancelled = cancelError.get() as? TelegramTimeoutException
            assertTrue(cancelled != null, "Expected TelegramTimeoutException on cancellation, got: ${cancelError.get()}")
            assertEquals(TelegramTimeoutException.Reason.LOCAL_CANCEL, cancelled.reason)
            assertFalse(cancelled.requestSent)

            releaseWrite.countDown()
            holderFuture.get(5, TimeUnit.SECONDS)
        } finally {
            releaseWrite.countDown()
            pool.shutdownNow()
            unmockkObject(DurableFiles)
        }
    }

    @Test
    fun `window timestamp and UTC day are read after store lock wait and timeout leaves buckets intact`() {
        val clock = MutableClock(Instant.parse("2026-12-26T23:59:59Z"))
        val guard = newGuard(
            cap = 5,
            clock = clock,
            rules = mapOf(
                "send_message" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 1_000L, windowMsExternal = 1_000L, keyField = "chat_id"),
            ),
        )

        // Seed chat 77 at 23:59:59Z -> occupies 1/1 in its 1s window.
        guard.check("send_message", mapOf("chat_id" to 77L, "text" to "seed"))

        // Simulate waiting 2s on store.lock across UTC midnight (to 2026-12-27T00:00:01Z) for chat 88.
        val advanced = AtomicBoolean(false)
        mockkObject(DurableFiles)
        try {
            every { DurableFiles.locked(any(), any<() -> Any>()) } answers {
                if (advanced.compareAndSet(false, true)) {
                    clock.advance(Duration.ofSeconds(2))
                }
                callOriginal()
            }
            every { DurableFiles.lockedPrepared(any(), any<() -> Any>()) } answers {
                if (advanced.compareAndSet(false, true)) {
                    clock.advance(Duration.ofSeconds(2))
                }
                callOriginal()
            }
            guard.check("send_message", mapOf("chat_id" to 88L, "text" to "after-wait"))
        } finally {
            unmockkObject(DurableFiles)
        }

        // The persisted record must use the post-wait UTC date (2026-12-27, count=1 after rollover).
        val stateFile = AntiSpamDailySendStore(fakePaths()).stateFileFor("default")
        val node = mapper.readTree(Files.readString(stateFile)) as ObjectNode
        assertEquals("2026-12-27", node["date"].asText())
        assertEquals(1L, node["count"].asLong())

        // And the window timestamp for chat 88 must be 00:00:01Z (post-wait), so an immediate second call hits maxOps=1!
        assertThrows<AntiSpamException>("Post-wait timestamp must still enforce the 1s sliding window") {
            guard.check("send_message", mapOf("chat_id" to 88L, "text" to "second-immediate"))
        }

        // Now verify a deadline exception while waiting on store.lock does NOT mutate/prune existing buckets.
        val windowsBeforeTimeout = guard.trackedWindowCount()
        assertEquals(2, windowsBeforeTimeout)
        mockkObject(DurableFiles)
        try {
            val deadlineEx = TelegramTimeoutException(
                "state-store", TelegramTimeoutException.Reason.TOOL_DEADLINE,
                requestSent = false, retryable = true, waitedMillis = 50,
            )
            every { DurableFiles.locked(any(), any<() -> Any>()) } throws deadlineEx
            every { DurableFiles.lockedPrepared(any(), any<() -> Any>()) } throws deadlineEx
            assertThrows<TelegramTimeoutException> {
                guard.check("send_message", mapOf("chat_id" to 99L, "text" to "timed-out"))
            }
        } finally {
            unmockkObject(DurableFiles)
        }
        assertEquals(windowsBeforeTimeout, guard.trackedWindowCount())
        // Chat 88's active window is still intact after the timeout on chat 99.
        assertThrows<AntiSpamException> {
            guard.check("send_message", mapOf("chat_id" to 88L, "text" to "still-rate-limited"))
        }
    }

    @Test
    fun `read-only and confirmation checks on send tools still run before any Telegram lookup`() {
        val client = mockk<TelegramClientService>()
        val resolver = EntityResolverService(client)
        val guard = newGuard(cap = 5)
        val readOnlyGuard = OperationGuardService(ServerModeProperties(readOnly = true), guard)
        val guardrails = mockk<GuardrailService>(relaxed = true)
        val audit = mockk<AuditService>(relaxed = true)
        val metrics = SimpleMeterRegistry()
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)

        val sendTool = SendMessageTool(
            client, resolver, guardrails, readOnlyGuard, audit, mapper, metrics,
            SendOperationService(mockk { every { currentAccount() } returns "default" }, fakePaths(), mapper),
        )
        val forwardTool = ForwardMessageTool(client, resolver, guardrails, readOnlyGuard, audit, mapper, metrics)
        val scheduleTool = ScheduleMessageTool(client, resolver, guardrails, readOnlyGuard, audit, mapper, metrics)
        val pollTool = CreatePollTool(client, resolver, guardrails, readOnlyGuard, audit, mapper, metrics)

        assertTrue(sendTool.executeChecked(exchange, mapOf("chat_id" to "@never_lookup", "text" to "hi")).isError)
        assertTrue(forwardTool.executeChecked(exchange, mapOf("from_chat_id" to "@src_chat", "to_chat_id" to "@dst_chat", "message_ids" to listOf(1))).isError)
        assertTrue(scheduleTool.executeChecked(exchange, mapOf("chat_id" to "@never_lookup", "text" to "hi", "send_at" to Instant.now().plusSeconds(600).epochSecond)).isError)
        assertTrue(pollTool.executeChecked(exchange, mapOf("chat_id" to "@never_lookup", "question" to "Q?", "options" to listOf("A", "B"))).isError)

        verify(exactly = 0) { client.resolveUsername(any()) }
        verify(exactly = 0) { client.resolvePhone(any()) }
        verify(exactly = 0) { client.resolveSelfChat() }
    }

    @Test
    fun `malformed unkeyed and keyed calls across send tools charge neither daily cap nor windows`() {
        val client = mockk<TelegramClientService>()
        val registry = TelegramAccountRegistry().also {
            it.register(TelegramAccountRegistry.AccountHandle("work", client))
        }
        val accountContext = TelegramAccountContext(registry)
        val resolver = EntityResolverService(client, accountContext)
        val clock = MutableClock(Instant.parse("2026-12-26T12:00:00Z"))
        val guard = newGuard(
            cap = 2,
            clock = clock,
            accountContext = accountContext,
            rules = mapOf(
                "forward_message" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 60_000L, windowMsExternal = 60_000L, keyField = "to_chat_id"),
                "send_album" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 60_000L, windowMsExternal = 60_000L, keyField = "chat_id"),
                "send_message" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 60_000L, windowMsExternal = 60_000L, keyField = "chat_id"),
                "reply_to_message" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 60_000L, windowMsExternal = 60_000L, keyField = "chat_id"),
                "schedule_message" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 60_000L, windowMsExternal = 60_000L, keyField = "chat_id"),
                "send_file" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 60_000L, windowMsExternal = 60_000L, keyField = "chat_id"),
                "send_location" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 60_000L, windowMsExternal = 60_000L, keyField = "chat_id"),
                "create_poll" to RuleProps(maxOps = 1, maxOpsExternal = 1, windowMs = 60_000L, windowMsExternal = 60_000L, keyField = "chat_id"),
            ),
        )
        val opGuard = OperationGuardService(ServerModeProperties(readOnly = false), guard)
        val guardrails = mockk<GuardrailService>(relaxed = true)
        val audit = mockk<AuditService>(relaxed = true)
        val metrics = SimpleMeterRegistry()
        val sendOps = SendOperationService(accountContext, fakePaths(), mapper)
        val files = mockk<FileSecurityService>()
        every { files.validateForUpload(any()) } throws FileSecurityException("outside allowed roots")

        val forwardTool = ForwardMessageTool(client, resolver, guardrails, opGuard, audit, mapper, metrics, sendOps)
        val albumTool = SendAlbumTool(client, resolver, guardrails, files, opGuard, audit, mapper, metrics, sendOps)
        val sendTool = SendMessageTool(client, resolver, guardrails, opGuard, audit, mapper, metrics, sendOps)
        val replyTool = ReplyToMessageTool(client, resolver, guardrails, opGuard, audit, mapper, metrics, sendOps)
        val scheduleTool = ScheduleMessageTool(client, resolver, guardrails, opGuard, audit, mapper, metrics, sendOps)
        val fileTool = SendFileTool(client, resolver, guardrails, files, opGuard, audit, mapper, metrics, sendOps)
        val locationTool = SendLocationTool(client, resolver, guardrails, opGuard, audit, mapper, metrics, sendOps)
        val pollTool = CreatePollTool(client, resolver, guardrails, opGuard, audit, mapper, metrics)
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)

        val okMsg = TelegramMessage(1, 42L, "chat", "me", text = "ok", date = clock.instant())
        every { client.forwardMessages(1L, 42L, listOf(10L)) } returns listOf(okMsg)
        every { client.sendMessage(42L, "real", ParseMode.PLAIN, null, null) } returns okMsg

        accountContext.withAccount("work") {
            // Malformed unkeyed AND keyed calls across send tools:
            assertTrue(forwardTool.executeChecked(exchange, mapOf("from_chat_id" to 1, "to_chat_id" to 42, "message_ids" to List(1000) { 0 })).isError)
            assertTrue(forwardTool.executeChecked(exchange, mapOf("from_chat_id" to 1, "to_chat_id" to 42, "message_ids" to emptyList<Int>())).isError)
            assertTrue(forwardTool.executeChecked(exchange, mapOf("from_chat_id" to 1, "to_chat_id" to 42, "message_ids" to listOf(1, 1))).isError)
            assertTrue(albumTool.executeChecked(exchange, mapOf("chat_id" to 42, "items" to List(1000) { mapOf("file_path" to "/a.jpg", "type" to "photo") })).isError)
            assertTrue(albumTool.executeChecked(exchange, mapOf("chat_id" to 42, "items" to listOf(mapOf("file_path" to "/a.jpg", "type" to "photo")))).isError)
            assertTrue(sendTool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "   ")).isError)
            assertTrue(sendTool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "x".repeat(4097))).isError)
            assertTrue(sendTool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "hi", "parse_mode" to "xml")).isError)
            for (thread in listOf(2_147_483_648L, 0, -1)) {
                val badThread = mapOf<String, Any>("chat_id" to 42, "text" to "real", "message_thread_id" to thread)
                assertTrue(sendTool.executeChecked(exchange, badThread).isError)
                assertTrue(sendTool.executeChecked(exchange, badThread + ("idempotency_key" to "bad-thread")).isError)
            }
            assertTrue(replyTool.executeChecked(exchange, mapOf("chat_id" to 42, "message_id" to 5, "text" to "  ")).isError)
            assertTrue(scheduleTool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "hi", "send_at" to 1)).isError)
            assertTrue(scheduleTool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "hi", "send_at" to 1, "idempotency_key" to "past-new-key")).isError)
            assertTrue(fileTool.executeChecked(exchange, mapOf("chat_id" to 42, "file_path" to "/etc/passwd")).isError)
            assertTrue(locationTool.executeChecked(exchange, mapOf("chat_id" to 42, "latitude" to 91, "longitude" to 0)).isError)
            assertTrue(pollTool.executeChecked(exchange, mapOf("chat_id" to 42, "question" to "Q?", "options" to listOf("only-one"))).isError)

            // Zero windows and zero daily-cap files should have been created by any malformed call!
            assertEquals(0, guard.trackedWindowCount(), "Malformed calls must not charge sliding windows")
            assertFalse(
                Files.exists(AntiSpamDailySendStore(fakePaths()).stateFileFor("work")),
                "Malformed calls must not charge or create the persisted daily cap",
            )

            // Direct guard calls with invalid forward_message / send_album sizes must also reject without charging.
            assertThrows<InvalidToolInputException> {
                guard.check("forward_message", mapOf("from_chat_id" to 1, "to_chat_id" to 42, "message_ids" to List(1000) { 0 }))
            }
            assertThrows<InvalidToolInputException> {
                guard.check("send_album", mapOf("chat_id" to 42, "items" to listOf(mapOf("file_path" to "/a.jpg"))))
            }
            assertEquals(0, guard.trackedWindowCount())

            // Both valid sends (1 forward + 1 message = cap of 2) now succeed cleanly!
            assertFalse(forwardTool.executeChecked(exchange, mapOf("from_chat_id" to 1, "to_chat_id" to 42, "message_ids" to listOf(10))).isError)
            // Reuses the key of the malformed thread calls: they must not have left a reservation behind.
            val corrected = sendTool.executeChecked(
                exchange, mapOf("chat_id" to 42, "text" to "real", "idempotency_key" to "bad-thread"),
            )
            assertFalse(corrected.isError)
            verify(exactly = 1) { client.sendMessage(42L, "real", ParseMode.PLAIN, null, null) }
        }
    }

    @Test
    fun `invalid reschedule input does not spend its rate limit`() {
        val client = mockk<TelegramClientService>()
        val guard = newGuard(
            cap = 0,
            rules = mapOf("reschedule_message" to RuleProps(maxOps = 1, windowMs = 60_000L, keyField = "chat_id")),
        )
        val tool = RescheduleMessageTool(
            client, EntityResolverService(client), mockk(relaxed = true),
            OperationGuardService(ServerModeProperties(readOnly = false), guard), mockk(relaxed = true), mapper, SimpleMeterRegistry(),
        )
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)
        val sendAt = Instant.now().plusSeconds(3600).epochSecond
        val valid = mapOf<String, Any>("chat_id" to 42, "message_id" to 7, "send_at" to sendAt)
        every { client.rescheduleMessage(42L, 7L, sendAt.toInt(), 0) } returns
            ScheduledMessage(TelegramMessage(8, 42L, "chat", "me", text = "x", date = Instant.EPOCH))

        for (bad in listOf("message_id" to 0, "send_at" to 1, "repeat_period_seconds" to -1)) {
            assertTrue(tool.executeChecked(exchange, valid + bad).isError)
        }
        assertEquals(0, guard.trackedWindowCount())
        assertFalse(tool.executeChecked(exchange, valid).isError)
        assertTrue(tool.executeChecked(exchange, valid).isError)
    }

    @Test
    fun `the per-tool daily counter uses the same UTC day as the account cap`() {
        val clock = MutableClock(Instant.parse("2026-12-26T23:59:59Z"))
        val guard = newGuard(
            cap = 1,
            clock = clock,
            rules = mapOf(
                "send_message" to RuleProps(maxOps = 30, windowMs = 60_000L, keyField = "chat_id", dailyMax = 1),
                "create_poll" to RuleProps(maxOps = 30, windowMs = 60_000L, keyField = "chat_id", dailyMax = 30),
            ),
        )
        mockkObject(DurableFiles)
        try {
            every { DurableFiles.write(any(), any()) } answers {
                callOriginal()
                clock.advance(Duration.ofSeconds(2))
            }
            guard.check("send_message", mapOf("chat_id" to 1L, "text" to "first"))
            assertDoesNotThrow { guard.check("send_message", mapOf("chat_id" to 2L, "text" to "second")) }
            val poll = assertThrows<AntiSpamException> {
                guard.check("create_poll", mapOf("chat_id" to 3L, "question" to "Q?", "options" to listOf("a", "b")))
            }
            assertTrue(poll.message.contains("account-wide daily send cap"), poll.message)
        } finally {
            unmockkObject(DurableFiles)
        }
    }

    @Test
    fun `a schedule that expires while waiting for quota is not sent and stays counted`() {
        val clock = MutableClock(Instant.parse("2026-12-27T12:00:00Z"))
        val guard = newGuard(
            cap = 5,
            clock = clock,
            rules = mapOf(
                "schedule_message" to RuleProps(maxOps = 1, windowMs = 60_000L, keyField = "chat_id"),
                "reschedule_message" to RuleProps(maxOps = 1, windowMs = 60_000L, keyField = "chat_id"),
                "send_message" to RuleProps(maxOps = 30, windowMs = 60_000L, keyField = "chat_id"),
            ),
        )
        val client = mockk<TelegramClientService>(relaxed = true)
        val resolver = EntityResolverService(client)
        val opGuard = spyk(OperationGuardService(ServerModeProperties(readOnly = false), guard))
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val metrics = SimpleMeterRegistry()
        val rails = mockk<GuardrailService>(relaxed = true)
        val audit = mockk<AuditService>(relaxed = true)
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)
        val sendOps = SendOperationService(
            mockk { every { currentAccount() } returns "default" }, fakePaths(), mapper,
        )
        val schedule = ScheduleMessageTool(client, resolver, rails, opGuard, audit, mapper, metrics, sendOps).apply {
            this.clock = clock
        }
        val reschedule = RescheduleMessageTool(client, resolver, rails, opGuard, audit, mapper, metrics).apply {
            this.clock = clock
        }
        val minLead = dev.telegrammcp.server.tool.message.ScheduledMessageInputs.MIN_LEAD_TIME_SECONDS
        mockkObject(DurableFiles)
        try {
            // Advance clock by 20s during admission so a send_at 25s ahead drops to 5s remaining
            // (still in the future, but below Telegram's immediate-send threshold / minimum lead time).
            every { DurableFiles.write(any(), any()) } answers {
                callOriginal()
                clock.advance(Duration.ofSeconds(minLead))
            }
            for (keyed in listOf(false, true)) {
                val chat = if (keyed) 43 else 42
                val sendAt = clock.instant().plusSeconds(minLead + 5).epochSecond
                val arguments = buildMap {
                    put("chat_id", chat)
                    put("text", "later-$keyed")
                    put("send_at", sendAt)
                    if (keyed) put("idempotency_key", "sched-$keyed")
                }
                val expired = schedule.executeChecked(exchange, arguments)
                assertTrue(expired.isError, "keyed=$keyed")
                val errorText = (expired.content.first() as McpSchema.TextContent).text()
                assertTrue(errorText.contains("send_at") && errorText.contains("$minLead seconds"), errorText)
                if (keyed) {
                    assertEquals(
                        "REJECTED",
                        sendOps.status("sched-$keyed", chat.toLong())["status"],
                        "local pre-dispatch schedule refusal must record REJECTED, not UNKNOWN",
                    )
                    // Per journal rules, a changed send_at under the same key is still a conflict.
                    val conflict = schedule.executeChecked(
                        exchange,
                        arguments + ("send_at" to clock.instant().plusSeconds(3600).epochSecond),
                    )
                    assertTrue(conflict.isError)
                    val conflictData = (conflict.structuredContent() as Map<*, *>)["data"] as Map<*, *>
                    assertEquals("IDEMPOTENCY_CONFLICT", (conflictData["error"] as Map<*, *>)["code"])
                }
                val later = schedule.executeChecked(
                    exchange,
                    mapOf("chat_id" to chat, "text" to "later-$keyed-2", "send_at" to clock.instant().plusSeconds(3600).epochSecond),
                )
                assertTrue(later.isError, "keyed=$keyed should stay counted")
                assertTrue(
                    (later.content.first() as McpSchema.TextContent).text().contains("rate limit"),
                    (later.content.first() as McpSchema.TextContent).text(),
                )
            }
            verify(exactly = 0) { client.scheduleMessage(any(), any(), any(), any(), any(), any()) }

            // Same for reschedule_message: passes first check at +25s, drops to +5s during quota wait.
            var advanceOnReschedule = true
            every { opGuard.checkPermission("reschedule_message", any()) } answers {
                callOriginal()
                if (advanceOnReschedule) {
                    advanceOnReschedule = false
                    clock.advance(Duration.ofSeconds(minLead))
                }
            }
            val sendAt = clock.instant().plusSeconds(minLead + 5).epochSecond
            val moved = reschedule.executeChecked(
                exchange, mapOf("chat_id" to 42, "message_id" to 7, "send_at" to sendAt),
            )
            assertTrue(moved.isError)
            val movedText = (moved.content.first() as McpSchema.TextContent).text()
            assertTrue(movedText.contains("send_at") && movedText.contains("$minLead seconds"), movedText)
            verify(exactly = 0) { client.rescheduleMessage(any(), any(), any(), any()) }
            val again = reschedule.executeChecked(
                exchange,
                mapOf("chat_id" to 42, "message_id" to 7, "send_at" to clock.instant().plusSeconds(3600).epochSecond),
            )
            assertTrue((again.content.first() as McpSchema.TextContent).text().contains("rate limit"), (again.content.first() as McpSchema.TextContent).text())
        } finally {
            unmockkObject(DurableFiles)
        }
    }

    @Test
    fun `an unkeyed send_message lookup does not log the username or phone`(
        @TempDir directory: Path,
    ) {
        val client = mockk<TelegramClientService>()
        every { client.resolveUsername(any()) } throws TelegramApiException(400, "USERNAME_NOT_OCCUPIED")
        every { client.resolvePhone(any()) } throws TelegramApiException(404, "Not Found")
        every { client.sendMessage(any(), any(), any(), any(), any()) } returns
            TelegramMessage(1, 42L, "chat", "me", text = "ok", date = Instant.EPOCH)
        val resolver = EntityResolverService(client)
        val guard = newGuard(
            cap = 0,
            rules = mapOf("send_message" to RuleProps(maxOps = 30, windowMs = 60_000L, keyField = "chat_id", dailyMax = 1)),
            root = directory,
        )
        val tool = SendMessageTool(
            client, resolver, mockk(relaxed = true),
            OperationGuardService(ServerModeProperties(readOnly = false), guard),
            mockk(relaxed = true), mapper, SimpleMeterRegistry(),
            SendOperationService(mockk { every { currentAccount() } returns "default" }, fakePaths(directory), mapper),
        )
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)
        val logger = LoggerFactory.getLogger("dev.telegrammcp") as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            assertFalse(tool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "ok")).isError)
            for (chat in listOf("@secret_handle", "+15559876543")) {
                val failed = tool.executeChecked(exchange, mapOf("chat_id" to chat, "text" to "next"))
                assertTrue(failed.isError)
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
        for (secret in listOf("secret_handle", "15559876543")) {
            assertFalse(logs.contains(secret), "identifier leaked into logs: $logs")
        }
    }

    @Test
    fun `a slow counter write cannot age the send out of its rate and duplicate windows`() {
        val start = Instant.parse("2026-12-26T12:00:00Z")
        val clock = MutableClock(start)
        val guard = newGuard(
            cap = 9,
            clock = clock,
            rules = mapOf(
                "send_message" to RuleProps(maxOps = 1, windowMs = 1_000L, keyField = "chat_id"),
                "reply_to_message" to RuleProps(
                    maxOps = 9, windowMs = 1_000L, keyField = "chat_id", dedupTextField = "text", dedupWindowMs = 1_000L,
                ),
            ),
        )
        mockkObject(DurableFiles)
        try {
            every { DurableFiles.write(any(), any()) } answers {
                callOriginal()
                clock.advance(Duration.ofSeconds(2))
            }
            guard.check("send_message", mapOf("chat_id" to 1L, "text" to "first"))
            val rate = assertThrows<AntiSpamException> {
                guard.check("send_message", mapOf("chat_id" to 1L, "text" to "second"))
            }
            assertTrue(rate.message.contains("rate limit"), rate.message)

            guard.check("reply_to_message", mapOf("chat_id" to 1L, "message_id" to 1, "text" to "same"))
            val duplicate = assertThrows<AntiSpamException> {
                guard.check("reply_to_message", mapOf("chat_id" to 1L, "message_id" to 1, "text" to "same"))
            }
            assertTrue(duplicate.message.contains("duplicate"), duplicate.message)
        } finally {
            unmockkObject(DurableFiles)
        }
    }

    /**
     * An alias can move between the handler's lookup and admission (cache expiry
     * during staging or a lock wait). The chat that gets the message is the one to charge.
     */
    @Test
    fun `admission charges the chat that receives the send even when the alias moves`() {
        val limitedChat = 100L
        val movedChat = 200L
        val source = Files.writeString(Files.createDirectories(tempDir.resolve("uploads")).resolve("a.txt"), "bytes")
        val sent = TelegramMessage(1, limitedChat, "chat", "me", text = "ok", date = Instant.EPOCH)
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)
        val sendAt = Instant.now().plusSeconds(3600).epochSecond
        val alias = "@moving_chat"
        val oncePerChat = RuleProps(maxOps = 1, windowMs = 60_000L, keyField = "chat_id")

        val inputs: Map<String, Map<String, Any>> = mapOf(
            "send_message" to mapOf("chat_id" to alias, "text" to "hi"),
            "reply_to_message" to mapOf("chat_id" to alias, "message_id" to 5, "text" to "hi"),
            "create_poll" to mapOf("chat_id" to alias, "question" to "Q?", "options" to listOf("a", "b")),
            "schedule_message" to mapOf("chat_id" to alias, "text" to "hi", "send_at" to sendAt),
            "send_location" to mapOf("chat_id" to alias, "latitude" to 1, "longitude" to 1),
            "send_file" to mapOf("chat_id" to alias, "file_path" to source.toString()),
            "forward_message" to mapOf("from_chat_id" to 7, "to_chat_id" to alias, "message_ids" to listOf(10)),
        )
        for ((name, input) in inputs) for (keyed in listOf(false, true)) {
            if (keyed && name == "create_poll") continue // no idempotency_key support
            val client = mockk<TelegramClientService>()
            every { client.sendMessage(any(), any(), any(), any(), any()) } returns sent
            every { client.replyToMessage(any(), any(), any(), any()) } returns sent.copy(replyToMessageId = 5)
            every { client.sendPoll(any(), any(), any(), any(), any()) } returns sent
            every { client.scheduleMessage(any(), any(), any(), any(), any(), any()) } returns ScheduledMessage(sent)
            every { client.sendLocation(any(), any(), any(), any()) } returns sent
            every { client.sendFile(any(), any(), any(), any(), any()) } returns sent
            every { client.forwardMessages(any(), any(), any()) } returns listOf(sent)

            var aliasLookups = 0
            val resolver = mockk<EntityResolverService>()
            fun answer(raw: Any?): Long = when (raw) {
                is Number -> raw.toLong()
                is EntityIdentifier.NumericId -> raw.id
                else -> if (aliasLookups++ == 0) limitedChat else movedChat
            }
            every { resolver.resolve(any<Any>()) } answers { answer(firstArg()) }
            every { resolver.resolve(any<EntityIdentifier>()) } answers { answer(firstArg()) }

            val props = AntiSpamProperties(
                rules = inputs.keys.associateWith { tool ->
                    if (tool == "forward_message") oncePerChat.copy(keyField = "to_chat_id") else oncePerChat
                },
                overridesFile = null,
            )
            val guard = AntiSpamGuardService(
                props = props,
                meterRegistry = SimpleMeterRegistry(),
                policy = AntiSpamPolicyService(props),
                entityResolver = resolver,
            )
            val opGuard = OperationGuardService(ServerModeProperties(readOnly = false), guard)
            val root = tempDir.resolve("$name-$keyed")
            val sendOps = SendOperationService(mockk { every { currentAccount() } returns "default" }, fakePaths(root), mapper)
            val files = FileSecurityService(
                ServerModeProperties(
                    fileSecurity = ServerModeProperties.FileSecurityProps(
                        allowedRoots = listOf(source.parent.toString()), maxFileSizeBytes = 1024,
                    ),
                ),
                mockk {
                    every { applicationDataDirectory } returns root
                    every { resolveApplicationPath(any(), any()) } answers { Path.of(firstArg<String>()).toAbsolutePath().normalize() }
                },
            )
            val rails = mockk<GuardrailService>(relaxed = true)
            val audit = mockk<AuditService>(relaxed = true)
            val metrics = SimpleMeterRegistry()
            val tool = when (name) {
                "send_message" -> SendMessageTool(client, resolver, rails, opGuard, audit, mapper, metrics, sendOps)
                "reply_to_message" -> ReplyToMessageTool(client, resolver, rails, opGuard, audit, mapper, metrics, sendOps)
                "create_poll" -> CreatePollTool(client, resolver, rails, opGuard, audit, mapper, metrics)
                "schedule_message" -> ScheduleMessageTool(client, resolver, rails, opGuard, audit, mapper, metrics, sendOps)
                "send_location" -> SendLocationTool(client, resolver, rails, opGuard, audit, mapper, metrics, sendOps)
                "send_file" -> SendFileTool(client, resolver, rails, files, opGuard, audit, mapper, metrics, sendOps)
                else -> ForwardMessageTool(client, resolver, rails, opGuard, audit, mapper, metrics, sendOps)
            }
            val arguments = if (keyed) input + ("idempotency_key" to "key-1") else input

            assertFalse(tool.executeChecked(exchange, arguments).isError, "$name keyed=$keyed first send")
            assertEquals(1, aliasLookups, "$name keyed=$keyed looked the destination up more than once")

            // The same chat is now at its limit; a second send that still targets it must be refused.
            aliasLookups = 0
            val secondArguments = if (keyed) input + ("idempotency_key" to "key-2") else input
            val second = tool.executeChecked(exchange, secondArguments)
            assertTrue(second.isError, "$name keyed=$keyed charged another chat than the one it sends to")
        }
    }

    @Test
    fun `an unconfirmed send handler call is refused before any lookup or charge`() {
        val client = mockk<TelegramClientService>()
        val guard = newGuard(cap = 5)
        val opGuard = OperationGuardService(
            ServerModeProperties(
                readOnly = false,
                confirmation = ServerModeProperties.ConfirmationProps(enabled = true, destructiveTools = listOf("send_message")),
            ),
            guard,
        )
        val tool = SendMessageTool(
            client, EntityResolverService(client), mockk(relaxed = true), opGuard, mockk(relaxed = true), mapper, SimpleMeterRegistry(),
            SendOperationService(mockk { every { currentAccount() } returns "default" }, fakePaths(), mapper),
        )
        val exchange = mockk<McpSyncServerExchange>(relaxed = true)
        val input = mapOf<String, Any>("chat_id" to "@never_lookup", "text" to "hi")

        for (arguments in listOf(input, input + ("confirmed" to false), input + ("idempotency_key" to "k1"))) {
            val result = tool.executeChecked(exchange, arguments)
            assertTrue(result.isError)
            val text = (result.content.first() as McpSchema.TextContent).text()
            assertTrue(text.contains("requires caller acknowledgement"), text)
        }
        verify(exactly = 0) { client.resolveUsername(any()) }
        assertEquals(0, guard.trackedWindowCount())
        assertFalse(Files.exists(AntiSpamDailySendStore(fakePaths()).stateFileFor("default")))

        // The same call goes through once confirmed, so the refusal above came from confirmation alone.
        every { client.resolveUsername("never_lookup") } returns 42L
        every { client.sendMessage(42L, "hi", ParseMode.PLAIN, null, null) } returns
            TelegramMessage(1, 42L, "chat", "me", text = "hi", date = Instant.EPOCH)
        assertFalse(tool.executeChecked(exchange, input + ("confirmed" to true)).isError)
        verify(exactly = 1) { client.resolveUsername("never_lookup") }
    }

    @Test
    fun `a charge is reported only after the counter's directory entries are synced`() {
        val clock = MutableClock(Instant.parse("2026-12-26T12:00:00Z"))
        val synced = mutableListOf<Path>()
        lateinit var stateFile: Path
        val countsAtSync = mutableListOf<Boolean>()
        val store = AntiSpamDailySendStore(fakePaths()) { directory ->
            synced.add(directory)
            countsAtSync.add(Files.exists(stateFile))
        }
        stateFile = store.stateFileFor("default")

        store.tryConsume("default", clock, cost = 1, cap = 5)
        assertEquals(listOf(tempDir, store.rootDirectory, stateFile.parent), synced)
        assertEquals(listOf(false, false, true), countsAtSync.toList(), "the new count must exist before its directory is synced")

        // Later charges only sync the directory that changed.
        synced.clear()
        store.tryConsume("default", clock, cost = 1, cap = 5)
        assertEquals(listOf(stateFile.parent), synced)

        // A failed sync leaves the count in doubt, so the send must not be admitted.
        val failing = AntiSpamDailySendStore(fakePaths()) { throw IOException("sync failed") }
        assertThrows<AntiSpamDailySendStore.DailySendStoreException> { failing.tryConsume("default", clock, cost = 1, cap = 5) }
    }

    @Configuration
    @EnableConfigurationProperties(AntiSpamProperties::class)
    open class TestAntiSpamConfig

    private class MutableClock(private var current: Instant) : Clock() {
        fun advance(duration: Duration) {
            current = current.plus(duration)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current
    }
}

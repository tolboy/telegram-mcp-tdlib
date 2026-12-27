package dev.telegrammcp.server.client

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.config.TdLibProperties
import dev.telegrammcp.server.exception.InvalidToolInputException
import dev.telegrammcp.server.exception.TelegramApiException
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.tool.executeChecked
import dev.telegrammcp.server.tool.message.RescheduleMessageTool
import dev.telegrammcp.server.tool.message.ScheduleMessageTool
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.ratelimiter.RateLimiter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.modelcontextprotocol.spec.McpSchema
import it.tdlight.client.GenericResultHandler
import it.tdlight.client.GenericUpdateHandler
import it.tdlight.client.Result
import it.tdlight.client.SimpleTelegramClient
import it.tdlight.client.SimpleTelegramClientBuilder
import it.tdlight.jni.TdApi
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TelegramTimeTest {
    private val start = Instant.parse("2026-12-27T12:00:00Z")
    private var local = start
    private var nanos = 0L
    private val time = TelegramTime().apply {
        localClock = InstantSource { local }
        nanoTime = { nanos }
    }
    private val factory = TdLibClientServiceFactory(TelegramConnectionStates(), SimpleMeterRegistry(), time)
    private val logger = LoggerFactory.getLogger(TelegramTime::class.java) as Logger
    private val logs = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun captureLogs() {
        logs.start()
        logger.addAppender(logs)
    }

    @AfterEach
    fun releaseLogs() {
        logger.detachAppender(logs)
    }

    private fun warnings() = logs.list.filter { it.level == Level.WARN }.map { it.formattedMessage }

    /** A client as TDLib drives it: it reports Telegram time cut to whole seconds, and its connection state. */
    private class FakeClient(
        private val option: GenericUpdateHandler<TdApi.UpdateOption>,
        private val connection: List<GenericUpdateHandler<TdApi.UpdateConnectionState>>,
    ) {
        fun report(time: Instant) =
            option.onUpdate(TdApi.UpdateOption("unix_time", TdApi.OptionValueInteger(time.epochSecond)))

        fun state(state: TdApi.ConnectionState) = connection.forEach { it.onUpdate(TdApi.UpdateConnectionState(state)) }
    }

    private fun attach(account: String): FakeClient {
        val builder = mockk<SimpleTelegramClientBuilder>(relaxed = true)
        val option = slot<GenericUpdateHandler<TdApi.UpdateOption>>()
        val connection = mutableListOf<GenericUpdateHandler<TdApi.UpdateConnectionState>>()
        every { builder.addUpdateHandler(TdApi.UpdateOption::class.java, capture(option)) } returns Unit
        every { builder.addUpdateHandler(TdApi.UpdateConnectionState::class.java, capture(connection)) } returns Unit
        factory.attach(builder, account)
        return FakeClient(option.captured, connection)
    }

    /** A client that has heard from Telegram, which says it is [time]. */
    private fun connected(account: String, time: Instant): FakeClient = attach(account).apply {
        report(time)
        state(TdApi.ConnectionStateReady())
    }

    private fun pass(duration: Duration) {
        local += duration
        nanos += duration.toNanos()
    }

    private fun now(account: String): Instant = time.source { account }.instant()

    private val sent = mutableListOf<TdApi.Function<*>>()

    /** A live service of [account] whose client records requests and answers with [respond], by default an error. */
    private fun service(
        account: String, respond: (TdApi.Function<*>) -> TdApi.Object = { TdApi.Error(400, "stop") },
    ): TdLibClientService {
        val client = mockk<SimpleTelegramClient>()
        every { client.send(any<TdApi.Function<TdApi.Object>>(), any<GenericResultHandler<TdApi.Object>>()) } answers {
            sent += firstArg<TdApi.Function<*>>()
            secondArg<GenericResultHandler<TdApi.Object>>().onResult(Result.of(respond(firstArg())))
        }
        return factory.create(
            account, client, RateLimiter.ofDefaults(account), CircuitBreaker.ofDefaults(account), TdLibProperties.Requests(), account,
        )
    }

    private fun Instant.plusLead(seconds: Long) = plusSeconds(seconds).epochSecond.toInt()

    private val registry = TelegramAccountRegistry()
    private val context = TelegramAccountContext(registry)

    /** Whether schedule_message and reschedule_message refuse [sendAt] for its lead time, for a call to [account]. */
    private fun toolsRefuse(account: String, sendAt: Int): List<Boolean> {
        if (!registry.has(account)) registry.register(TelegramAccountRegistry.AccountHandle(account, service(account)))
        val telegram = AccountRoutingTelegramClientService(registry, context).proxy
        val resolver = mockk<EntityResolverService> { every { resolve(any<Any>()) } returns 42L }
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val tools = listOf(
            ScheduleMessageTool(
                telegram, resolver, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mapper,
                SimpleMeterRegistry(), null, time, context,
            ),
            RescheduleMessageTool(
                telegram, resolver, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mapper,
                SimpleMeterRegistry(), time, context,
            ),
        )
        val arguments = mapOf<String, Any>("chat_id" to 42, "message_id" to 7, "text" to "x", "send_at" to sendAt)
        return context.withAccount(account) {
            tools.map { tool ->
                val result = tool.executeChecked(mockk(relaxed = true), arguments)
                val text = (result.content.first() as McpSchema.TextContent).text()
                assertTrue(result.isError, text)
                text.contains("at least 20 seconds")
            }
        }
    }

    /** The tools and the check before dispatch refuse [sendAt], and nothing reaches the client. */
    private fun assertRefused(account: String, sendAt: Int) {
        assertEquals(listOf(true, true), toolsRefuse(account, sendAt))
        val refused = assertFailsWith<InvalidToolInputException> { service(account).scheduleMessage(42, "x", sendAt) }
        assertTrue(refused.preWriteValidationFailed)
        assertEquals(emptyList(), sent)
    }

    private fun assertDispatched(account: String, sendAt: Int) {
        assertEquals(listOf(false, false), toolsRefuse(account, sendAt))
        // A send that reaches the client fails with the client's own error.
        assertFailsWith<TelegramApiException> { service(account).scheduleMessage(42, "x", sendAt) }
        assertEquals(2, sent.count { it is TdApi.SendMessage })
        sent.clear()
    }

    @Test
    fun `each account is checked by the later of Telegram's and the local clock`() {
        connected("lagging", start.plusSeconds(30))
        connected("fast", start.minusSeconds(30))
        // 35 s by the lagging local clock are only 5 s for Telegram, which would send at once.
        assertRefused("lagging", start.plusLead(35))
        assertRefused("lagging", start.plusLead(49))
        assertDispatched("lagging", start.plusLead(50))
        // A fast local clock and an unknown Telegram time behave as with the local clock alone.
        for (account in listOf("fast", "unknown")) {
            assertRefused(account, start.plusLead(19))
            assertDispatched(account, start.plusLead(20))
        }
    }

    @Test
    fun `a value delivered late does not relax the check`() {
        val client = attach("work")
        pass(Duration.ofSeconds(30))
        client.report(start)
        client.state(TdApi.ConnectionStateReady())
        assertRefused("work", start.plusLead(35))
    }

    @Test
    fun `a connection reported before the corrected value does not relax the check`() {
        val client = attach("work")
        client.report(start.minusSeconds(60))
        client.state(TdApi.ConnectionStateReady())
        assertRefused("work", start.plusLead(5))
        client.report(start)
        assertRefused("work", start.plusLead(5))
    }

    @Test
    fun `an account released between read and edit is checked by the local clock`() {
        connected("work", start.plusSeconds(30))
        val service = service("work") { request ->
            when (request) {
                is TdApi.GetChatScheduledMessages -> {
                    pass(Duration.ofSeconds(12))
                    factory.release("work")
                    TdApi.Messages(1, arrayOf(TdApi.Message().apply {
                        id = 7
                        chatId = 42
                        senderId = TdApi.MessageSenderChat(42)
                        content = TdApi.MessageText(TdApi.FormattedText("planned", emptyArray()), null, null)
                    }))
                }
                is TdApi.GetChat -> TdApi.Chat().apply { id = 42; title = "chat" }
                else -> TdApi.Ok()
            }
        }
        assertFailsWith<InvalidToolInputException> { service.rescheduleMessage(42, 7, start.plusLead(31), 0) }
        assertTrue(sent.any { it is TdApi.GetChatScheduledMessages })
        assertTrue(sent.none { it is TdApi.EditMessageSchedulingState })
    }

    @Test
    fun `sleep neither relaxes the check nor makes a correct clock look ahead`() {
        val client = connected("work", start)
        // System.nanoTime stopped during the sleep, the local clock did not.
        local += Duration.ofHours(8)
        client.state(TdApi.ConnectionStateConnecting())
        assertRefused("work", local.plusLead(19))
        client.state(TdApi.ConnectionStateUpdating())
        client.state(TdApi.ConnectionStateReady())
        assertRefused("work", local.plusLead(19))
        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `an estimate from before Telegram answered neither relaxes the check nor warns`() {
        // The local clock was 60 s fast on the last run and is correct now; TDLib still subtracts the 60 s.
        val client = attach("work")
        client.report(start.minusSeconds(60))
        client.state(TdApi.ConnectionStateConnecting())
        assertRefused("work", start.plusLead(5))

        client.report(start)
        client.state(TdApi.ConnectionStateUpdating())
        assertEquals(start, now("work"))
        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `a lagging clock is covered before and after Telegram answered`() {
        val client = attach("work")
        client.report(start.plusSeconds(30)) // from the difference saved on the last run
        for (state in listOf(TdApi.ConnectionStateWaitingForNetwork(), TdApi.ConnectionStateConnectingToProxy(), TdApi.ConnectionStateConnecting())) {
            client.state(state)
            assertEquals(start.plusSeconds(30), now("work"))
        }
        assertEquals(emptyList(), warnings())

        // TDLib sends no second value when the first one was right within half a second.
        client.state(TdApi.ConnectionStateUpdating())
        assertEquals(start.plusSeconds(30), now("work"))
        assertEquals(1, warnings().size)

        // Offline, and the local clock is set back further while the server runs.
        client.state(TdApi.ConnectionStateConnecting())
        local = start.minusSeconds(60)
        assertEquals(start.plusSeconds(30), now("work"))
        assertEquals(2, warnings().size)
    }

    @Test
    fun `a replaced or closed client leaves no time behind and does not confirm the new one`() {
        val old = connected("work", start.plusSeconds(3))
        assertEquals(start.plusSeconds(3), now("work"))

        val fresh = attach("work")
        assertEquals(local, now("work"))
        old.report(start.plusSeconds(30))
        old.state(TdApi.ConnectionStateReady())
        assertEquals(local, now("work"), "a late report of the old client must be ignored")
        fresh.report(start.plusSeconds(30))
        old.state(TdApi.ConnectionStateReady())
        now("work")
        assertEquals(emptyList(), warnings(), "only the new client's own connection confirms its time")
        fresh.state(TdApi.ConnectionStateReady())
        assertEquals(start.plusSeconds(30), now("work"))
        assertEquals(1, warnings().size)

        factory.release("work")
        fresh.report(start.plusSeconds(60))
        assertEquals(local, now("work"))
        assertEquals(1, warnings().size, "a closed client must not warn")
    }

    @Test
    fun `other options do not change the time`() {
        val builder = mockk<SimpleTelegramClientBuilder>(relaxed = true)
        val handler = slot<GenericUpdateHandler<TdApi.UpdateOption>>()
        every { builder.addUpdateHandler(TdApi.UpdateOption::class.java, capture(handler)) } returns Unit
        time.attach(builder, "work")
        handler.captured.onUpdate(TdApi.UpdateOption("my_id", TdApi.OptionValueInteger(7)))
        handler.captured.onUpdate(TdApi.UpdateOption("unix_time", TdApi.OptionValueEmpty()))
        assertEquals(local, now("work"))
    }

    @Test
    fun `the warning starts at 5 seconds and never because of rounding`() {
        // Telegram's true time is up to 1 s after the reported one, so a clock that is ahead
        // is known to be 5 s ahead only when it is 6 s ahead of the reported value.
        fun warnsAt(offsetMillis: Long): Boolean {
            logs.list.clear()
            local = start.plusMillis(offsetMillis)
            connected("work", start)
            return warnings().isNotEmpty()
        }
        assertEquals(listOf(false, true), listOf(-4_999L, -5_000L).map(::warnsAt))
        assertEquals(listOf(false, true), listOf(5_999L, 6_000L).map(::warnsAt))
        // True difference 4.9 s, reported as 5.8 s because Telegram's 0.9 s were cut off.
        local = start.plusMillis(900 + 4_900)
        logs.list.clear()
        connected("work", start.plusMillis(900))
        now("work")
        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `one warning per account until the clocks agree again or the difference changes a lot`() {
        val work = connected("work", start.plusSeconds(30))
        work.report(start.plusSeconds(30))
        repeat(3) { now("work"); pass(Duration.ofMinutes(1)) }
        assertEquals(1, warnings().size)
        assertTrue(warnings().single().contains("at least 30 seconds behind Telegram time (account 'work')"), warnings().single())
        assertTrue(warnings().single().contains("NTP"))

        connected("home", local.minusSeconds(31))
        assertEquals(2, warnings().size)
        assertTrue(warnings().last().contains("at least 30 seconds ahead of Telegram time (account 'home')"), warnings().last())

        local = local.plusSeconds(5) // 25 s behind: no big change
        now("work")
        assertEquals(2, warnings().size)
        local = local.minusSeconds(40) // 65 s behind
        now("work")
        assertEquals(3, warnings().size)
        local = local.plusSeconds(60) // 5 s behind, not surely below the limit
        now("work")
        local = local.plusSeconds(3) // 2 s behind: agree again
        now("work")
        val before = warnings().size
        local = local.minusSeconds(4) // 6 s behind
        now("work")
        now("work")
        assertEquals(before + 1, warnings().size)
    }
}

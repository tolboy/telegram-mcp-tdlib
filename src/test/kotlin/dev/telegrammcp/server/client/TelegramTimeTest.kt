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
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TelegramTimeTest {
    private val start = Instant.parse("2026-12-27T12:00:00Z")
    private var local = start
    private var nanos = 0L
    private val time = TelegramTime().apply {
        localClock = InstantSource { local }
        monotonicNanos = { nanos }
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

    /** Builds a client for [account]; the result reports Telegram time to it as TDLib would, cut to whole seconds. */
    private fun attach(account: String): (Instant) -> Unit {
        val builder = mockk<SimpleTelegramClientBuilder>(relaxed = true)
        val handler = slot<GenericUpdateHandler<TdApi.UpdateOption>>()
        every { builder.addUpdateHandler(TdApi.UpdateOption::class.java, capture(handler)) } returns Unit
        factory.attach(builder, account)
        return { handler.captured.onUpdate(TdApi.UpdateOption("unix_time", TdApi.OptionValueInteger(it.epochSecond))) }
    }

    private fun pass(duration: Duration) {
        local += duration
        nanos += duration.toNanos()
    }

    private fun now(account: String): Instant = time.source { account }.instant()

    /** A live service of [account] whose client records requests and refuses them all. */
    private fun service(account: String, sent: MutableList<TdApi.Function<*>>): TdLibClientService {
        val client = mockk<SimpleTelegramClient>()
        every { client.send(any<TdApi.Function<TdApi.Object>>(), any<GenericResultHandler<TdApi.Object>>()) } answers {
            sent += firstArg<TdApi.Function<*>>()
            secondArg<GenericResultHandler<TdApi.Object>>().onResult(Result.of(TdApi.Error(400, "stop")))
        }
        return factory.create(
            account, client, RateLimiter.ofDefaults(account), CircuitBreaker.ofDefaults(account), TdLibProperties.Requests(), account,
        )
    }

    private fun Instant.plusLead(seconds: Long) = plusSeconds(seconds).epochSecond.toInt()

    @Test
    fun `the check before dispatch uses the time of the sending account`() {
        val sent = mutableListOf<TdApi.Function<*>>()
        attach("lagging")(start.plusSeconds(30))
        attach("fast")(start.minusSeconds(30))
        val lagging = service("lagging", sent)
        val fast = service("fast", sent)
        val unknown = service("unknown", sent)

        // 35 s by the local clock are only 5 s for Telegram, which would send at once.
        val refused = assertFailsWith<InvalidToolInputException> { lagging.scheduleMessage(42, "x", start.plusLead(35)) }
        assertTrue(refused.preWriteValidationFailed)
        assertFailsWith<InvalidToolInputException> { fast.scheduleMessage(42, "x", start.plusLead(-11)) }
        assertFailsWith<InvalidToolInputException> { unknown.scheduleMessage(42, "x", start.plusLead(19)) }
        assertEquals(0, sent.size)

        // A send that reaches the client fails with the client's own error.
        assertFailsWith<TelegramApiException> { lagging.scheduleMessage(42, "x", start.plusLead(50)) }
        assertFailsWith<TelegramApiException> { fast.scheduleMessage(42, "x", start.plusLead(-10)) }
        assertFailsWith<TelegramApiException> { unknown.scheduleMessage(42, "x", start.plusLead(20)) }
        assertEquals(3, sent.count { it is TdApi.SendMessage })
    }

    @Test
    fun `the tools use the time of the account selected for the call`() {
        val registry = TelegramAccountRegistry()
        val context = TelegramAccountContext(registry)
        val telegram = AccountRoutingTelegramClientService(registry, context).proxy
        val sent = mutableListOf<TdApi.Function<*>>()
        attach("lagging")(start.plusSeconds(30))
        attach("fast")(start.minusSeconds(30))
        for (label in listOf("lagging", "fast", "unknown")) {
            registry.register(TelegramAccountRegistry.AccountHandle(label, service(label, sent)))
        }
        val resolver = mockk<EntityResolverService> { every { resolve(any<Any>()) } returns 42L }
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val schedule = ScheduleMessageTool(
            telegram, resolver, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mapper,
            SimpleMeterRegistry(), null, time, context,
        )
        val reschedule = RescheduleMessageTool(
            telegram, resolver, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mapper,
            SimpleMeterRegistry(), time, context,
        )
        fun refusedForLeadTime(label: String, lead: Long): List<Boolean> = context.withAccount(label) {
            listOf(schedule, reschedule).map { tool ->
                val arguments = mapOf<String, Any>(
                    "chat_id" to 42, "message_id" to 7, "text" to "x", "send_at" to start.plusLead(lead),
                )
                val result = tool.executeChecked(mockk(relaxed = true), arguments)
                val text = (result.content.first() as McpSchema.TextContent).text()
                assertTrue(result.isError, text)
                text.contains("at least 20 seconds")
            }
        }

        assertEquals(listOf(true, true), refusedForLeadTime("lagging", 49))
        assertEquals(listOf(true, true), refusedForLeadTime("fast", -11))
        assertEquals(listOf(true, true), refusedForLeadTime("unknown", 19))
        assertEquals(0, sent.size, "a refusal comes before any request")
        assertEquals(listOf(false, false), refusedForLeadTime("lagging", 50))
        assertEquals(listOf(false, false), refusedForLeadTime("fast", -10))
        assertEquals(listOf(false, false), refusedForLeadTime("unknown", 20))
    }

    @Test
    fun `a jump of the local clock does not move the time of an account`() {
        attach("work")(start)
        pass(Duration.ofSeconds(100))
        for (jump in listOf(30L, -60L)) {
            local = local.plusSeconds(jump)
            assertEquals(start.plusSeconds(100), now("work"))
        }
        assertEquals(local, now("unknown"))
    }

    @Test
    fun `time spent asleep counts although the local clock is still behind`() {
        attach("work")(start.plusSeconds(30))
        // The monotonic clock keeps counting during the sleep; the local one is wrong after it.
        nanos += Duration.ofHours(8).toNanos()
        assertEquals(start.plusSeconds(30).plus(Duration.ofHours(8)), now("work"))
    }

    @Test
    fun `a replaced or closed client leaves no time behind`() {
        val old = attach("work")
        old(start.plusSeconds(30))
        assertEquals(start.plusSeconds(30), now("work"))

        val fresh = attach("work")
        assertEquals(local, now("work"))
        old(start.plusSeconds(30))
        assertEquals(local, now("work"), "a late report of the old client must be ignored")
        fresh(start.minusSeconds(2))
        assertEquals(start.minusSeconds(2), now("work"))

        factory.release("work")
        fresh(start.minusSeconds(2))
        assertEquals(local, now("work"))
    }

    @Test
    fun `the local clock is used when the monotonic clock cannot be read`() {
        time.monotonicNanos = { null }
        attach("work")(start.plusSeconds(30))
        assertEquals(local, now("work"))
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
            attach("work")(start)
            now("work")
            return warnings().isNotEmpty()
        }
        assertEquals(listOf(false, true), listOf(-4_999L, -5_000L).map(::warnsAt))
        assertEquals(listOf(false, true), listOf(5_999L, 6_000L).map(::warnsAt))
        // True difference 4.9 s, reported as 5.8 s because Telegram's 0.9 s were cut off.
        local = start.plusMillis(900 + 4_900)
        logs.list.clear()
        attach("work")(start.plusMillis(900))
        now("work")
        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `one warning per account until the clocks agree again or the difference changes a lot`() {
        val work = attach("work")
        val home = attach("home")
        // The first value may stem from the last run, so it is not reported on its own.
        work(start.plusSeconds(30))
        assertEquals(emptyList(), warnings())
        work(start.plusSeconds(30))
        repeat(3) { now("work"); pass(Duration.ofMinutes(1)) }
        assertEquals(1, warnings().size)
        assertTrue(warnings().single().contains("at least 30 seconds behind Telegram time (account 'work')"), warnings().single())
        assertTrue(warnings().single().contains("NTP"))

        home(local.minusSeconds(31))
        now("home")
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

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC, OS.WINDOWS)
    fun `the suspend aware clock can be read and runs like the monotonic clock`() {
        val before = System.nanoTime()
        val first = assertNotNull(SuspendAwareClock.nanos())
        Thread.sleep(50)
        val elapsed = assertNotNull(SuspendAwareClock.nanos()) - first
        assertTrue(elapsed in 50_000_000L..(System.nanoTime() - before + 1_000_000), "elapsed $elapsed ns")
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `on Linux the clock counts from boot and includes sleep`() {
        val uptime = Files.readString(Path.of("/proc/uptime")).substringBefore(' ').toDouble()
        assertTrue(abs(assertNotNull(SuspendAwareClock.nanos()) / 1e9 - uptime) < 5)
    }
}

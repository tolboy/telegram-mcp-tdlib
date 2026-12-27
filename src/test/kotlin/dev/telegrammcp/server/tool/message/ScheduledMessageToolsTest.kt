package dev.telegrammcp.server.tool.message

import dev.telegrammcp.server.tool.executeChecked

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.ScheduleLeadTime
import dev.telegrammcp.server.client.TdLibClientService
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.client.ToolCallDeadline
import dev.telegrammcp.server.model.ParseMode
import dev.telegrammcp.server.model.ScheduledMessage
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.service.OperationGuardService
import dev.telegrammcp.server.service.SendOperationService
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.ratelimiter.RateLimiter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.server.McpSyncServerExchange
import it.tdlight.client.GenericResultHandler
import it.tdlight.client.Result as TdResult
import it.tdlight.client.SimpleTelegramClient
import it.tdlight.jni.TdApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScheduledMessageToolsTest {

    private val telegramClient = mockk<TelegramClientService>()
    private val entityResolver = mockk<EntityResolverService>()
    private val guardrails = mockk<GuardrailService>(relaxed = true)
    private val operationGuard = mockk<OperationGuardService>(relaxed = true)
    private val audit = mockk<AuditService>(relaxed = true)
    private val exchange = mockk<McpSyncServerExchange>(relaxed = true)
    private val mapper = jacksonObjectMapper().findAndRegisterModules()

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `explicit null notification flag does not become a normal notification`() {
        val tool = ScheduleMessageTool(telegramClient, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry())
        val future = Instant.now().plusSeconds(600)
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.scheduleMessage(any(), any(), any(), any(), any(), any()) } returns scheduled(42L)
        val arguments = mapOf(
            "chat_id" to 42,
            "text" to "planned",
            "send_at" to future.toString(),
            "disable_notification" to null,
        ) as Map<String, Any>
        val result = tool.executeChecked(exchange, arguments)
        assertTrue(result.isError)
        verify(exactly = 0) { telegramClient.scheduleMessage(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `schedules a future ISO instant with normal write safeguards`() {
        val tool = ScheduleMessageTool(telegramClient, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry())
        val future = Instant.now().plusSeconds(600)
        every { entityResolver.resolve(42 as Any) } returns 42L
        every {
            telegramClient.scheduleMessage(42L, "planned", future.epochSecond.toInt(), 0, false, ParseMode.PLAIN)
        } returns scheduled(42L)

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "planned", "send_at" to future.toString()))

        assertFalse(result.isError)
        verify { operationGuard.checkPermission("schedule_message", any()) }
        verify { guardrails.validateChatAccess(42L) }
        verify { guardrails.validateInput("planned") }
    }

    @Test
    fun `rejects a past scheduled time before Telegram is called`() {
        val tool = ScheduleMessageTool(telegramClient, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry())
        every { entityResolver.resolve(42 as Any) } returns 42L

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "planned", "send_at" to 1))

        assertTrue(result.isError)
        verify(exactly = 0) { telegramClient.scheduleMessage(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `rejects send_at below minimum lead time for schedule and reschedule before charging quota`(
        @TempDir tempDir: Path,
    ) {
        val now = Instant.parse("2026-12-27T12:00:00Z")
        val fixedClock = Clock.fixed(now, ZoneOffset.UTC)
        val sendOps = SendOperationService(
            mockk { every { currentAccount() } returns "default" },
            mockk { every { applicationDataDirectory } returns tempDir },
            mapper,
        )
        val scheduleTool = ScheduleMessageTool(
            telegramClient, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry(), sendOps,
        ).apply { clock = fixedClock }
        val rescheduleTool = RescheduleMessageTool(
            telegramClient, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry(),
        ).apply { clock = fixedClock }
        every { entityResolver.resolve(42 as Any) } returns 42L

        val minLead = ScheduleLeadTime.MIN_LEAD_TIME_SECONDS
        for (leadSeconds in listOf(5L, minLead - 1)) {
            val tooSoon = now.plusSeconds(leadSeconds).epochSecond
            val unkeyed = scheduleTool.executeChecked(
                exchange,
                mapOf("chat_id" to 42, "text" to "too-soon-$leadSeconds", "send_at" to tooSoon),
            )
            assertTrue(unkeyed.isError, "schedule_message $leadSeconds s ahead must be rejected")
            assertTrue((unkeyed.content.first() as McpSchema.TextContent).text().contains("$minLead seconds"))

            val key = "too-soon-$leadSeconds"
            val keyed = scheduleTool.executeChecked(
                exchange,
                mapOf("chat_id" to 42, "text" to "too-soon-$leadSeconds", "send_at" to tooSoon, "idempotency_key" to key),
            )
            assertTrue(keyed.isError, "keyed schedule_message $leadSeconds s ahead must be rejected")
            assertTrue((keyed.content.first() as McpSchema.TextContent).text().contains("$minLead seconds"))
            assertEquals("NOT_FOUND", sendOps.status(key, 42L)["status"], "pre-charge refusal must not reserve key")

            val moved = rescheduleTool.executeChecked(
                exchange,
                mapOf<String, Any>("chat_id" to 42, "message_id" to 7, "send_at" to tooSoon),
            )
            assertTrue(moved.isError, "reschedule_message $leadSeconds s ahead must be rejected")
            assertTrue((moved.content.first() as McpSchema.TextContent).text().contains("$minLead seconds"))
        }

        verify(exactly = 0) { operationGuard.checkPermission(any(), any()) }
        verify(exactly = 0) { telegramClient.scheduleMessage(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { telegramClient.rescheduleMessage(any(), any(), any(), any()) }

        // Exact boundary (20s) is accepted; sub-second truncation below 20.0s is still rejected.
        val exactBoundary = now.plusSeconds(minLead).epochSecond.toInt()
        every { telegramClient.scheduleMessage(42L, "exact", exactBoundary, 0, false, ParseMode.PLAIN) } returns scheduled(42L)
        every { telegramClient.rescheduleMessage(42L, 7L, exactBoundary, 0) } returns scheduled(42L, 9L)
        assertFalse(
            scheduleTool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "exact", "send_at" to exactBoundary)).isError,
        )
        assertFalse(
            rescheduleTool.executeChecked(exchange, mapOf("chat_id" to 42, "message_id" to 7, "send_at" to exactBoundary)).isError,
        )

        scheduleTool.clock = Clock.fixed(now.plusMillis(500), ZoneOffset.UTC)
        assertTrue(
            scheduleTool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "subsecond", "send_at" to exactBoundary)).isError,
            "19.5s remaining after epoch-second truncation must be rejected",
        )
    }

    @Test
    fun `schedule and reschedule schemas document minimum lead time and replays remain exempt`(
        @TempDir tempDir: Path,
    ) {
        val now = Instant.parse("2026-12-27T12:00:00Z")
        val fixedClock = Clock.fixed(now, ZoneOffset.UTC)
        val sendOps = SendOperationService(
            mockk { every { currentAccount() } returns "default" },
            mockk { every { applicationDataDirectory } returns tempDir },
            mapper,
        )
        val scheduleTool = ScheduleMessageTool(
            telegramClient, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry(), sendOps,
        ).apply { clock = fixedClock }
        val rescheduleTool = RescheduleMessageTool(
            telegramClient, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry(),
        ).apply { clock = fixedClock }

        val minLead = ScheduleLeadTime.MIN_LEAD_TIME_SECONDS
        assertEquals(20L, minLead)
        for (tool in listOf(scheduleTool, rescheduleTool)) {
            val props = tool.definition().inputSchema()["properties"] as Map<*, *>
            val sendAtSchema = props["send_at"] as Map<*, *>
            val description = sendAtSchema["description"]?.toString().orEmpty()
            assertTrue(
                description.contains("$minLead seconds"),
                "${tool.definition().name()} send_at description must mention $minLead seconds: $description",
            )
        }

        // Replaying a keyed schedule whose send_at is now only 5 seconds ahead stays exempt.
        every { entityResolver.resolve(42 as Any) } returns 42L
        val fiveSecondsAhead = now.plusSeconds(5).epochSecond.toInt()
        val replayArgs = mapOf<String, Any>(
            "chat_id" to 42, "text" to "already-scheduled", "send_at" to fiveSecondsAhead, "idempotency_key" to "replay-5s",
        )
        sendOps.execute(
            replayArgs, 42L, listOf("schedule_message", 42L, "already-scheduled", fiveSecondsAhead, 0, false, "PLAIN"),
            {}, scheduled = true,
        ) { scheduled(42L) }

        val replayed = scheduleTool.executeChecked(exchange, replayArgs)
        assertFalse(replayed.isError)
        val receipt = (replayed.structuredContent() as Map<*, *>)["data"] as Map<*, *>
        assertEquals(true, receipt["replayed"])
        assertEquals("SCHEDULED", receipt["status"])
        verify(exactly = 0) { operationGuard.checkPermission(any(), any()) }
        verify(exactly = 0) { telegramClient.scheduleMessage(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `cancelling a scheduled message requires the operation guard`() {
        val tool = CancelScheduledMessageTool(telegramClient, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry())
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.cancelScheduledMessage(42L, 7L) } returns true

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42, "message_id" to 7))

        assertFalse(result.isError)
        verify { operationGuard.checkPermission("cancel_scheduled_message", any()) }
        verify { telegramClient.cancelScheduledMessage(42L, 7L) }
    }

    @Test
    fun `rescheduling returns the replacement message id`() {
        val tool = RescheduleMessageTool(telegramClient, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry())
        val future = Instant.now().plusSeconds(600)
        every { entityResolver.resolve(42 as Any) } returns 42L
        every {
            telegramClient.rescheduleMessage(42L, 7L, future.epochSecond.toInt(), 0)
        } returns scheduled(42L, 9L)

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42, "message_id" to 7, "send_at" to future.toString()))
        val payload = mapper.readTree((result.content.first() as McpSchema.TextContent).text())

        assertFalse(result.isError)
        assertEquals(9L, payload["message_id"].asLong())
        assertEquals(7L, payload["previous_message_id"].asLong())
        verify { operationGuard.checkPermission("reschedule_message", any()) }
    }

    @Test
    fun `a schedule that expires in the rate limiter is refused before dispatch and recorded as not executed`(
        @TempDir tempDir: Path,
    ) {
        val sent = CopyOnWriteArrayList<TdApi.Function<*>>()
        val limiter = mockk<RateLimiter> { every { reservePermission() } returns Duration.ofMillis(1_100).toNanos() }
        val service = adapter(limiter) { request ->
            sent += request
            TdApi.Ok()
        }
        val sendOps = SendOperationService(
            mockk { every { currentAccount() } returns "default" },
            mockk { every { applicationDataDirectory } returns tempDir },
            mapper,
        )
        val now = Instant.now()
        // The tool's own checks see a frozen clock, so only the check at dispatch can refuse.
        val tool = ScheduleMessageTool(
            service, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry(), sendOps,
        ).apply { clock = Clock.fixed(now, ZoneOffset.UTC) }
        every { entityResolver.resolve(42 as Any) } returns 42L

        val result = tool.executeChecked(
            exchange,
            mapOf(
                "chat_id" to 42, "text" to "planned", "idempotency_key" to "limiter-wait",
                "send_at" to now.epochSecond + ScheduleLeadTime.MIN_LEAD_TIME_SECONDS + 1,
            ),
        )

        assertTrue(result.isError)
        assertLeadTimeError(result)
        assertEquals(emptyList(), sent.map { it.javaClass.simpleName })
        assertEquals("REJECTED", sendOps.status("limiter-wait", 42L)["status"])
    }

    @Test
    fun `opening the self chat first does not turn an undispatched schedule into an unknown outcome`(
        @TempDir tempDir: Path,
    ) {
        val sent = CopyOnWriteArrayList<TdApi.Function<*>>()
        val limiter = mockk<RateLimiter> {
            // Only the schedule itself waits, after the self chat was opened.
            every { reservePermission() } answers {
                if (sent.any { it is TdApi.CreatePrivateChat }) Duration.ofMillis(1_100).toNanos() else 0L
            }
        }
        val service = adapter(limiter) { request ->
            sent += request
            when (request) {
                is TdApi.GetMe -> TdApi.User().apply { id = 42 }
                is TdApi.CreatePrivateChat -> TdApi.Chat().apply { id = 42 }
                else -> TdApi.Ok()
            }
        }
        val sendOps = SendOperationService(
            mockk { every { currentAccount() } returns "default" },
            mockk { every { applicationDataDirectory } returns tempDir },
            mapper,
        )
        val now = Instant.now()
        val tool = ScheduleMessageTool(
            service, EntityResolverService(service), guardrails, operationGuard, audit, mapper, SimpleMeterRegistry(), sendOps,
        ).apply { clock = Clock.fixed(now, ZoneOffset.UTC) }

        val result = ToolCallDeadline.run {
            tool.executeChecked(
                exchange,
                mapOf(
                    "chat_id" to "self", "text" to "planned", "idempotency_key" to "self-wait",
                    "send_at" to now.epochSecond + ScheduleLeadTime.MIN_LEAD_TIME_SECONDS + 1,
                ),
            ).also { assertTrue(ToolCallDeadline.writeDispatched(), "opening the self chat counts as a write") }
        }

        assertTrue(result.isError)
        assertLeadTimeError(result)
        assertEquals(listOf("GetMe", "CreatePrivateChat"), sent.map { it.javaClass.simpleName })
        assertEquals("REJECTED", sendOps.status("self-wait", 42L)["status"])
    }

    @Test
    fun `a reschedule that expires while the scheduled messages are read is refused before the edit`() {
        val sent = CopyOnWriteArrayList<TdApi.Function<*>>()
        val service = adapter(RateLimiter.ofDefaults("reschedule-lead-time")) { request ->
            sent += request
            when (request) {
                is TdApi.GetChatScheduledMessages -> {
                    Thread.sleep(1_100)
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
        val now = Instant.now()
        val tool = RescheduleMessageTool(
            service, entityResolver, guardrails, operationGuard, audit, mapper, SimpleMeterRegistry(),
        ).apply { clock = Clock.fixed(now, ZoneOffset.UTC) }
        every { entityResolver.resolve(42 as Any) } returns 42L

        val result = tool.executeChecked(
            exchange,
            mapOf<String, Any>(
                "chat_id" to 42, "message_id" to 7,
                "send_at" to now.epochSecond + ScheduleLeadTime.MIN_LEAD_TIME_SECONDS + 1,
            ),
        )

        assertTrue(sent.any { it is TdApi.GetChatScheduledMessages })
        assertTrue(sent.none { it is TdApi.EditMessageSchedulingState }, "the expired edit must not reach TDLib")
        assertTrue(result.isError)
        assertLeadTimeError(result)
    }

    private fun assertLeadTimeError(result: McpSchema.CallToolResult) {
        val text = (result.content.first() as McpSchema.TextContent).text()
        assertTrue(text.contains("send_at must be at least ${ScheduleLeadTime.MIN_LEAD_TIME_SECONDS} seconds"), text)
    }

    /** The real TDLib adapter over a fake client that answers with [respond]; no Telegram session is involved. */
    private fun adapter(limiter: RateLimiter, respond: (TdApi.Function<*>) -> TdApi.Object): TdLibClientService {
        val client = mockk<SimpleTelegramClient>()
        every { client.send(any<TdApi.Function<TdApi.Object>>(), any<GenericResultHandler<TdApi.Object>>()) } answers {
            secondArg<GenericResultHandler<TdApi.Object>>().onResult(TdResult.of(respond(firstArg())))
        }
        return TdLibClientService(client, limiter, CircuitBreaker.ofDefaults("lead-time"), SimpleMeterRegistry())
    }

    private fun scheduled(chatId: Long, messageId: Long = 7L) = ScheduledMessage(
        message = TelegramMessage(
            messageId = messageId,
            chatId = chatId,
            chatTitle = null,
            senderName = "Me",
            text = "planned",
            date = Instant.now(),
        ),
        sendAt = Instant.now().plusSeconds(600),
    )
}

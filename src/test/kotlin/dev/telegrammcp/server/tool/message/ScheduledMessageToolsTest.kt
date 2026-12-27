package dev.telegrammcp.server.tool.message

import dev.telegrammcp.server.tool.executeChecked

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.model.ParseMode
import dev.telegrammcp.server.model.ScheduledMessage
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.service.OperationGuardService
import dev.telegrammcp.server.service.SendOperationService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.server.McpSyncServerExchange
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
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

        val minLead = ScheduledMessageInputs.MIN_LEAD_TIME_SECONDS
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

        // Exact boundary (15s) is accepted; sub-second truncation below 15.0s is still rejected.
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
            "14.5s remaining after epoch-second truncation must be rejected",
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

        val minLead = ScheduledMessageInputs.MIN_LEAD_TIME_SECONDS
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

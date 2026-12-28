package dev.telegrammcp.server.tool.message

import dev.telegrammcp.server.tool.executeChecked
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.exception.AntiSpamException
import dev.telegrammcp.server.model.ParseMode
import dev.telegrammcp.server.model.ReplyMarkupSpec
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.service.OperationGuardService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SendMessageToolTest {
    @org.junit.jupiter.api.io.TempDir
    lateinit var journalDirectory: java.nio.file.Path

    private lateinit var telegramClient: TelegramClientService
    private lateinit var entityResolver: EntityResolverService
    private lateinit var guardrailService: GuardrailService
    private lateinit var operationGuardService: OperationGuardService
    private lateinit var auditService: AuditService
    private lateinit var objectMapper: ObjectMapper
    private lateinit var tool: SendMessageTool
    private lateinit var exchange: McpSyncServerExchange

    @BeforeEach
    fun setUp() {
        telegramClient = mockk()
        entityResolver = mockk()
        guardrailService = mockk(relaxed = true)
        operationGuardService = mockk(relaxed = true)
        auditService = mockk(relaxed = true)
        objectMapper = jacksonObjectMapper().findAndRegisterModules()
        exchange = mockk(relaxed = true)

        tool = SendMessageTool(
            telegramClient = telegramClient,
            entityResolver = entityResolver,
            guardrailService = guardrailService,
            operationGuardService = operationGuardService,
            auditService = auditService,
            objectMapper = objectMapper,
            meterRegistry = SimpleMeterRegistry(),
            sendOperations = dev.telegrammcp.server.service.SendOperationService(
                mockk { every { currentAccount() } returns "work" },
                mockk { every { applicationDataDirectory } returns journalDirectory },
                objectMapper,
            ),
        )
    }

    @Test
    fun `uncertain keyed send is not dispatched again`() {
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.sendMessage(42L, "Hello", ParseMode.PLAIN, null, null) } throws
            dev.telegrammcp.server.exception.SendOutcomeUnknownException(42, cause = java.util.concurrent.TimeoutException())
        val args = mapOf("chat_id" to 42, "text" to "Hello", "idempotency_key" to "uncertain-key")
        assertTrue(tool.executeChecked(exchange, args).isError)
        val replay = tool.executeChecked(exchange, args)
        val data = (replay.structuredContent() as Map<*, *>)["data"] as Map<*, *>
        kotlin.test.assertEquals("UNKNOWN", data["status"])
        verify(exactly = 1) { telegramClient.sendMessage(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `keyed replay returns receipt without another send or anti-spam charge`() {
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.sendMessage(42L, "Hello", ParseMode.PLAIN, null, null) } returns
            TelegramMessage(messageId = 100, chatId = 42, chatTitle = "test", senderName = "me", text = "Hello", date = Instant.now())
        val args = mapOf("chat_id" to 42, "text" to "Hello", "idempotency_key" to "test-key")
        assertFalse(tool.executeChecked(exchange, args).isError)
        val replay = tool.executeChecked(exchange, args)
        assertFalse(replay.isError)
        val data = (replay.structuredContent() as Map<*, *>)["data"] as Map<*, *>
        kotlin.test.assertEquals("SENT", data["status"])
        kotlin.test.assertEquals(true, data["replayed"])
        verify(exactly = 1) { telegramClient.sendMessage(any(), any(), any(), any(), any()) }
        verify(exactly = 1) { operationGuardService.checkPermission("send_message", any()) }
        verify(exactly = 2) { operationGuardService.checkPolicy("send_message", any()) }
        verify(exactly = 2) { guardrailService.validateChatAccess(42L) }
    }

    @Test
    fun `keyed replay still obeys changed chat policy`() {
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.sendMessage(42L, "Hello", ParseMode.PLAIN, null, null) } returns
            TelegramMessage(messageId = 100, chatId = 42, chatTitle = "test", senderName = "me", text = "Hello", date = Instant.now())
        val args = mapOf("chat_id" to 42, "text" to "Hello", "idempotency_key" to "test-key")
        assertFalse(tool.executeChecked(exchange, args).isError)
        every { guardrailService.validateChatAccess(42L) } throws dev.telegrammcp.server.exception.ChatNotAllowedException(42)
        assertTrue(tool.executeChecked(exchange, args).isError)
        verify(exactly = 1) { telegramClient.sendMessage(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `unknown delivery outcome tells the caller not to resend`() {
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.sendMessage(42L, "Hello", ParseMode.PLAIN, null, null) } throws
            dev.telegrammcp.server.exception.SendOutcomeUnknownException(42L, 10L, java.util.concurrent.TimeoutException())

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "Hello"))

        assertTrue(result.isError)
        val envelope = result.structuredContent() as Map<*, *>
        val error = (envelope["data"] as Map<*, *>)["error"] as Map<*, *>
        kotlin.test.assertEquals("SEND_OUTCOME_UNKNOWN", error["code"])
        kotlin.test.assertEquals(false, error["retryable"])
        assertTrue(error["next_action"].toString().contains("do not automatically retry"))
        verify(exactly = 1) { telegramClient.sendMessage(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sends message with plain text`() {
        val sentMsg = TelegramMessage(
            messageId = 100, chatId = 42, chatTitle = "Test",
            senderName = "Bot", text = "Hello", date = Instant.now(),
        )
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.sendMessage(42L, "Hello", ParseMode.PLAIN, null, null) } returns sentMsg

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "Hello"))

        assertFalse(result.isError)
        verify { operationGuardService.checkPermission("send_message", any()) }
        verify { guardrailService.validateInput("Hello") }
        verify { guardrailService.validateChatAccess(42L) }
    }

    @Test
    fun `blocks send when anti-spam guard rejects the call`() {
        every { entityResolver.resolve(42 as Any) } returns 42L
        every {
            operationGuardService.checkPermission("send_message", any())
        } throws AntiSpamException("send_message", "rate limit 6 ops per 60s (external)", 1000L)

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "Hello"))

        assertTrue(result.isError)
        val text = (result.content.first() as McpSchema.TextContent).text()
        assertTrue(text.contains("rate limit"))
        verify(exactly = 0) { telegramClient.sendMessage(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sends message with HTML parse mode`() {
        val sentMsg = TelegramMessage(
            messageId = 101, chatId = 42, chatTitle = "Test",
            senderName = "Bot", text = "<b>Bold</b>", date = Instant.now(),
        )
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.sendMessage(42L, "<b>Bold</b>", ParseMode.HTML, null, null) } returns sentMsg

        val result = tool.executeChecked(
            exchange,
            mapOf("chat_id" to 42, "text" to "<b>Bold</b>", "parse_mode" to "html"),
        )

        assertFalse(result.isError)
    }

    @Test
    fun `sends message with reply keyboard`() {
        val sentMsg = TelegramMessage(
            messageId = 102, chatId = 42, chatTitle = "Test",
            senderName = "Bot", text = "Choose", date = Instant.now(),
        )
        val replyMarkup = ReplyMarkupSpec(
            type = ReplyMarkupSpec.Kind.SHOW_KEYBOARD,
            rows = listOf(listOf("Claude 4 Sonnet", "Grok 4"), listOf("Cancel")),
            oneTime = true,
            resize = true,
            placeholder = "Pick a model",
        )
        every { entityResolver.resolve(42 as Any) } returns 42L
        every {
            telegramClient.sendMessage(42L, "Choose", ParseMode.PLAIN, replyMarkup, null)
        } returns sentMsg

        val result = tool.executeChecked(
            exchange,
            mapOf(
                "chat_id" to 42,
                "text" to "Choose",
                "reply_markup" to mapOf(
                    "type" to "show_keyboard",
                    "rows" to listOf(
                        listOf("Claude 4 Sonnet", "Grok 4"),
                        listOf("Cancel"),
                    ),
                    "one_time" to true,
                    "resize" to true,
                    "placeholder" to "Pick a model",
                ),
            ),
        )

        assertFalse(result.isError)
    }

    @Test
    fun `sends message to forum topic thread`() {
        val sentMsg = TelegramMessage(
            messageId = 103, chatId = 42, chatTitle = "Forum",
            senderName = "Bot", text = "Threaded", date = Instant.now(),
            messageThreadId = 9001L,
        )
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.sendMessage(42L, "Threaded", ParseMode.PLAIN, null, 9001L) } returns sentMsg

        val result = tool.executeChecked(
            exchange,
            mapOf("chat_id" to 42, "text" to "Threaded", "message_thread_id" to 9001),
        )

        assertFalse(result.isError)
        verify { telegramClient.sendMessage(42L, "Threaded", ParseMode.PLAIN, null, 9001L) }
    }

    @Test
    fun `returns error when text is missing`() {
        every { entityResolver.resolve(42 as Any) } returns 42L

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42))

        assertTrue(result.isError)
        val text = (result.content.first() as McpSchema.TextContent).text()
        assertTrue(text.contains("text is required"))
    }

    @Test
    fun `returns error when text is blank`() {
        every { entityResolver.resolve(42 as Any) } returns 42L

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42, "text" to "  "))

        assertTrue(result.isError)
        val text = (result.content.first() as McpSchema.TextContent).text()
        assertTrue(text.contains("text must not be blank"))
    }

    @Test
    fun `returns error for invalid parse_mode`() {
        every { entityResolver.resolve(42 as Any) } returns 42L

        val result = tool.executeChecked(
            exchange,
            mapOf("chat_id" to 42, "text" to "test", "parse_mode" to "xml"),
        )

        assertTrue(result.isError)
        val text = (result.content.first() as McpSchema.TextContent).text()
        assertTrue(text.contains("parse_mode"))
    }

    @Test
    fun `returns error for reply keyboard without rows`() {
        every { entityResolver.resolve(42 as Any) } returns 42L

        val result = tool.executeChecked(
            exchange,
            mapOf(
                "chat_id" to 42,
                "text" to "Choose",
                "reply_markup" to mapOf("type" to "show_keyboard"),
            ),
        )

        assertTrue(result.isError)
        val text = (result.content.first() as McpSchema.TextContent).text()
        assertTrue(text.contains("reply_markup.rows is required"))
    }
}



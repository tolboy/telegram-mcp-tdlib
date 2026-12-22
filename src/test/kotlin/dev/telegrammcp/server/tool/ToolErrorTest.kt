package dev.telegrammcp.server.tool

import dev.telegrammcp.server.exception.AntiSpamException
import dev.telegrammcp.server.exception.ChatNotAllowedException
import dev.telegrammcp.server.exception.ApprovalDeniedException
import dev.telegrammcp.server.exception.TelegramApiException
import dev.telegrammcp.server.exception.TelegramFloodGateException
import io.modelcontextprotocol.spec.McpSchema
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToolErrorTest {
    @Test
    fun `policy failure keeps legacy text and adds structured recovery hints`() {
        val exception = ChatNotAllowedException(42)
        val result = ToolSupport.errorResult(exception)
        assertTrue(result.isError)
        assertEquals("Error: ${exception.message}", (result.content().single() as McpSchema.TextContent).text())
        val envelope = result.structuredContent() as Map<*, *>
        val error = (envelope["data"] as Map<*, *>)["error"] as Map<*, *>
        assertEquals("CHAT_FORBIDDEN", error["code"])
        assertEquals(false, error["retryable"])
        assertTrue(error["next_action"].toString().contains("do not bypass"))
    }

    @Test
    fun `a timed-out preview is not described as a write`() {
        val timeout = ToolError.from(dev.telegrammcp.server.exception.TelegramTimeoutException("FixTextWithAi",
            dev.telegrammcp.server.exception.TelegramTimeoutException.Reason.REQUEST_TIMEOUT, true, false, 30_000))
        assertFalse(timeout.retryable)
        assertTrue(timeout.next_action.orEmpty().contains("Nothing was posted"))
    }

    @Test
    fun `retry delay rounds up and unknown daily delays do not invite retries`() {
        val limited = ToolError.from(AntiSpamException("send_message", "window", 1001))
        assertEquals(2L, limited.retry_after_seconds)
        assertFalse(limited.retryable)
        assertFalse(ToolError.from(AntiSpamException("send_message", "daily cap")).retryable)
        assertFalse(ToolError.from(ApprovalDeniedException("delete_message", "declined")).retryable)
    }

    @Test
    fun `unknown failures never imply safe retries and normalize untrusted details`() {
        val result = ToolSupport.errorResult(IllegalStateException("failure\u202E"))
        val envelope = result.structuredContent() as Map<*, *>
        val error = (envelope["data"] as Map<*, *>)["error"] as Map<*, *>
        assertEquals("INTERNAL_ERROR", error["code"])
        assertEquals(false, error["retryable"])
        assertFalse(error["message"].toString().contains('\u202E'))
        assertTrue(error["message"].toString().contains("\\u202E"))
    }

    @Test
    fun `telegram flood waits map to TELEGRAM_FLOOD_WAIT with Telegram's delay`() {
        listOf(
            TelegramApiException(429, "Too Many Requests: retry after 42") to 42L,
            TelegramApiException(420, "FLOOD_WAIT_17") to 17L,
            TelegramApiException(420, "FLOOD_PREMIUM_WAIT_4") to 4L,
            TelegramApiException(420, "SLOWMODE_WAIT_9") to 9L,
        ).forEach { (exception, seconds) ->
            val error = ToolError.from(exception)
            assertEquals("TELEGRAM_FLOOD_WAIT", error.code, exception.message)
            assertEquals(seconds, error.retry_after_seconds, exception.message)
            assertTrue(error.retryable, "Telegram did not execute a flood-limited request")
            assertTrue(error.next_action.contains("retry_after_seconds"))
        }
        val gated = ToolError.from(TelegramFloodGateException("chat 5", 12))
        assertEquals("TELEGRAM_FLOOD_WAIT", gated.code)
        assertEquals(12L, gated.retry_after_seconds)
        assertTrue(gated.retryable)
    }

    @Test
    fun `local anti-spam limits keep RATE_LIMITED and stay non-retryable`() {
        val limited = ToolError.from(AntiSpamException("send_message", "window", 5000))
        assertEquals("RATE_LIMITED", limited.code)
        assertFalse(limited.retryable)
    }

    @Test
    fun `telegram errors map to stable codes by classified kind`() {
        fun code(errorCode: Int, message: String, read: Boolean = false) =
            ToolError.from(TelegramApiException(errorCode, message, readOnlyRequest = read))

        assertEquals("INVALID_INPUT", code(400, "MESSAGE_TOO_LONG").code)
        assertEquals("INVALID_INPUT", code(400, "File not found").code)
        assertEquals("ENTITY_NOT_FOUND", code(400, "Chat not found").code)
        assertEquals("ENTITY_NOT_FOUND", code(400, "USER_ID_INVALID").code)
        assertEquals("ENTITY_NOT_FOUND", code(400, "Wrong message identifier").code)
        assertEquals("ENTITY_NOT_FOUND", code(500, "Topic not found").code)
        assertEquals("ENTITY_NOT_FOUND", code(404, "Not Found").code)
        assertEquals("PERMISSION_DENIED", code(400, "Can't access the chat").code)
        assertEquals("PERMISSION_DENIED", code(400, "CHAT_ADMIN_REQUIRED").code)
        assertEquals("PERMISSION_DENIED", code(403, "CHAT_WRITE_FORBIDDEN").code)
        assertEquals("AUTH_REQUIRED", code(401, "Unauthorized").code)
        assertEquals("TELEGRAM_REQUEST_CANCELLED", code(500, "Request aborted").code)
        assertEquals("TELEGRAM_REQUEST_CANCELLED", code(406, "Request canceled").code)
        assertEquals("TELEGRAM_UNAVAILABLE", code(500, "WORKER_BUSY_TOO_LONG_RETRY").code)
        assertEquals("TELEGRAM_API_ERROR", code(500, "Receive invalid response").code)

        listOf(400 to "MESSAGE_TOO_LONG", 401 to "Unauthorized", 403 to "CHAT_WRITE_FORBIDDEN", 404 to "Not Found",
            500 to "Request aborted", 500 to "Receive invalid response").forEach { (c, m) ->
            val error = code(c, m, read = true)
            assertFalse(error.retryable, "$c $m must not invite an unchanged retry")
            assertEquals(null, error.retry_after_seconds)
        }
        assertTrue(code(500, "Timeout expired", read = true).retryable)
        assertFalse(code(500, "Timeout expired", read = false).retryable, "a failed write may have taken effect")
        assertTrue(code(403, "CHAT_WRITE_FORBIDDEN").message.contains("CHAT_WRITE_FORBIDDEN"))
    }

    @Test
    fun `PEER_FLOOD reports a spam restriction instead of a flood wait`() {
        val error = ToolError.from(TelegramApiException(400, "PEER_FLOOD"))
        assertEquals("PERMISSION_DENIED", error.code)
        assertFalse(error.retryable)
        assertEquals(null, error.retry_after_seconds)
        assertTrue("spam" in error.next_action, error.next_action)
        assertTrue("@SpamBot" in error.next_action, error.next_action)
        assertFalse("retry the unchanged call" in error.next_action)
    }

    @Test
    fun `newly classified access strings map to PERMISSION_DENIED and ENTITY_NOT_FOUND`() {
        listOf("Have no access to the chat", "Have no write access to the chat", "Have no access to the user",
            "Chat is not accessible", "User is inaccessible").forEach { message ->
            val error = ToolError.from(TelegramApiException(400, message))
            assertEquals("PERMISSION_DENIED", error.code, message)
            assertFalse(error.retryable, message)
        }
        assertEquals("ENTITY_NOT_FOUND", ToolError.from(TelegramApiException(400, "Invalid user identifier")).code)
    }

    @Test
    fun `telegram flood wait is rendered in the structured error envelope`() {
        val result = ToolSupport.errorResult(TelegramApiException(429, "Too Many Requests: retry after 30"))
        val envelope = result.structuredContent() as Map<*, *>
        val error = (envelope["data"] as Map<*, *>)["error"] as Map<*, *>
        assertEquals("TELEGRAM_FLOOD_WAIT", error["code"])
        assertEquals(30L, (error["retry_after_seconds"] as Number).toLong())
        assertEquals(true, error["retryable"])
    }

    private fun renderedError(exception: Exception): Map<*, *> {
        val data = (ToolSupport.errorResult(exception).structuredContent() as Map<*, *>)["data"]
        val validation = io.modelcontextprotocol.json.schema.jackson3.DefaultJsonSchemaValidator()
            .validate(ToolOutputSchemas.error, data)
        assertTrue(validation.valid(), validation.errorMessage())
        return (data as Map<*, *>)["error"] as Map<*, *>
    }

    @Test
    fun `partial delivery exposes structured message id lists`() {
        val error = renderedError(
            dev.telegrammcp.server.exception.ForwardPartiallyDeliveredException(
                9, listOf(11), listOf(13), 7, TelegramApiException(429, "Too Many Requests: retry after 7"),
                notForwardableMessageIds = listOf(12),
            ),
        )
        assertEquals(ToolError.PARTIAL_DELIVERY, error["code"])
        assertEquals(listOf(11), (error["delivered_message_ids"] as List<*>).map { (it as Number).toInt() })
        assertEquals(listOf(13), (error["unconfirmed_message_ids"] as List<*>).map { (it as Number).toInt() })
        assertEquals(listOf(12), (error["not_forwardable_message_ids"] as List<*>).map { (it as Number).toInt() })
        assertTrue("Do not retry not_forwardable_message_ids" in error["next_action"].toString())
    }

    @Test
    fun `other errors omit the message id lists`() {
        val error = renderedError(TelegramApiException(429, "Too Many Requests: retry after 30"))
        assertFalse("delivered_message_ids" in error)
        assertFalse("not_forwardable_message_ids" in error)
    }

    @Test
    fun `local timeouts say whether the request was sent and if a retry is safe`() {
        val reason = dev.telegrammcp.server.exception.TelegramTimeoutException.Reason.TOOL_DEADLINE
        val notSent = renderedError(dev.telegrammcp.server.exception.TelegramTimeoutException("GetChat", reason, false, true, 0))
        assertEquals(ToolError.TELEGRAM_TIMEOUT, notSent["code"])
        assertEquals(true, notSent["retryable"])
        assertEquals(1L, (notSent["retry_after_seconds"] as Number).toLong(), "nothing was sent")
        assertTrue("was not sent" in notSent["next_action"].toString())

        val read = renderedError(
            dev.telegrammcp.server.exception.TelegramTimeoutException("GetChat", reason, true, true, 0)
                .apply { retryAfterSeconds = 10 },
        )
        assertEquals(10L, (read["retry_after_seconds"] as Number).toLong(), "the scope's remaining local gate")

        val write = renderedError(dev.telegrammcp.server.exception.TelegramTimeoutException("PinChatMessage", reason, true, false, 0))
        assertEquals(false, write["retryable"])
        assertEquals(null, write["retry_after_seconds"])
        assertTrue("may still take effect" in write["next_action"].toString())
    }

    @Test
    fun `local cancellation never invents a timeout gate or automatic retry delay`() {
        for (sent in listOf(false, true)) {
            val error = dev.telegrammcp.server.exception.TelegramTimeoutException("GetChat",
                dev.telegrammcp.server.exception.TelegramTimeoutException.Reason.LOCAL_CANCEL, sent, true, 10)
            val rendered = renderedError(error)
            assertEquals(ToolError.TELEGRAM_TIMEOUT, rendered["code"])
            assertEquals(null, rendered["retry_after_seconds"])
            assertTrue("cancelled" in rendered["next_action"].toString())
            assertFalse("gated" in rendered["next_action"].toString())
        }
    }

    @Test
    fun `busy account is retryable and keyed sends get a status lookup hint`() {
        val busy = renderedError(dev.telegrammcp.server.exception.TelegramBusyException("telegram-work", 25, retryable = true))
        assertEquals(ToolError.TELEGRAM_BUSY, busy["code"])
        assertEquals(true, busy["retryable"])
        assertEquals(1L, (busy["retry_after_seconds"] as Number).toLong())
        val busyAfterWrite = renderedError(dev.telegrammcp.server.exception.TelegramBusyException("telegram-work", 25, retryable = false))
        assertEquals(false, busyAfterWrite["retryable"])
        assertEquals(null, busyAfterWrite["retry_after_seconds"], "no retry hint for a call that must not be retried")

        val unknown = renderedError(
            dev.telegrammcp.server.exception.SendOutcomeUnknownException(1, 2, java.util.concurrent.TimeoutException(), deadlineExceeded = true),
        )
        assertEquals("SEND_OUTCOME_UNKNOWN", unknown["code"])
        assertTrue("get_send_operation" in unknown["next_action"].toString())
        assertTrue("deadline" in unknown["message"].toString())
    }
}

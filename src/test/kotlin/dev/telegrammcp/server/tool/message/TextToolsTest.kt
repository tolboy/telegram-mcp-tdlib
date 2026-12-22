package dev.telegrammcp.server.tool.message

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.config.McpSecurityProperties
import dev.telegrammcp.server.config.McpToolProfile
import dev.telegrammcp.server.config.ServerModeProperties
import dev.telegrammcp.server.config.TelegramProperties
import dev.telegrammcp.server.model.*
import dev.telegrammcp.server.service.*
import dev.telegrammcp.server.tool.McpToolHandler
import dev.telegrammcp.server.tool.executeChecked
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.*
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import org.junit.jupiter.api.Test
import kotlin.test.*

class TextToolsTest {
    private val client = mockk<TelegramClientService>()
    private val resolver = mockk<EntityResolverService> {
        every { resolve(42) } returns 42
        every { resolve(77) } returns 77
    }
    private val exchange = mockk<McpSyncServerExchange>()
    private val guard = OperationGuardService(ServerModeProperties(readOnly = false), mockk(relaxed = true))
    private val mapper = jacksonObjectMapper()
    private val support = TextToolSupport(resolver, GuardrailService(
        McpSecurityProperties(), TelegramProperties(
            security = TelegramProperties.SecurityProperties(allowedChatIds = listOf(42)),
        )), mockk(relaxed = true), mapper, SimpleMeterRegistry())
    private val translate = TranslateMessageTool(client, support, guard)
    private val summarize = SummarizeMessageTool(client, support, guard)
    private val prepare = PrepareReplyTool(client, support, guard)
    private val rich = GetRichMessageTool(client, support)
    private val message = mapOf("chat_id" to 42, "message_id" to 8)
    private val reply = mapOf("chat_id" to 42, "text" to "hello", "action" to "fix")
    private val preview = TextPreview("result", listOf(TextSpan(0, 2, "Bold")))

    private fun McpToolHandler.call(args: Map<String, Any>, error: String? = null) {
        val result = executeChecked(exchange, args)
        val data = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(result.structuredContent()).path("data")
        if (error == null) {
            assertFalse(result.isError, data.toString())
            assertEquals(data, mapper.readTree((result.content.first() as McpSchema.TextContent).text()))
        } else {
            assertTrue(result.isError)
            assertEquals(error, data.path("error").path("code").asText())
        }
    }

    @Test
    fun `typed responses and preview-only transformations`() {
        every { client.prepareReply(42, "hello", ReplyTransform.Fix) } returns preview
        every { client.prepareReply(42, "hello", ReplyTransform.Translate("fr", "casual")) } returns preview
        every { client.prepareReply(42, "hello", ReplyTransform.Compose("polite", "", false)) } returns preview
        every { client.translateMessage(42, 8, "zh-CN", "neutral") } returns preview
        every { client.summarizeMessage(42, 8, "", "neutral") } returns preview
        every { client.getRichMessage(42, 8) } returns RichMessageText("content", false)
        every { client.listTextStyles() } returns TextStyles(true, listOf(TextStyle("polite", "Polite")))
        every { client.getTelegramCapabilities() } returns TelegramCapabilities(
            "user", true, "available_in_build", true, "available_in_build", "unsupported_in_build",
            "unsupported_in_build", "unsupported_in_build", "unsupported_in_build",
        )
        prepare.call(reply)
        prepare.call(reply + mapOf("action" to "translate", "tone" to "casual", "to_language_code" to "fr"))
        prepare.call(reply + mapOf("action" to "compose", "style_name" to "polite"))
        translate.call(message + ("to_language_code" to "zh-CN"))
        summarize.call(message)
        rich.call(message)
        ListTextStylesTool(client, support).call(emptyMap())
        TelegramCapabilitiesTool(client, support).call(emptyMap())
    }

    @Test
    fun `malformed or conflicting transformations do not reach Telegram`() {
        for (extra in listOf(
            mapOf("action" to "translate"), mapOf("tone" to "formal"), mapOf("text" to 33),
            mapOf("action" to "compose"), mapOf("text" to "x".repeat(4097)),
            mapOf("action" to "compose", "add_emojis" to "yes"), mapOf("parse_mode" to "xml"),
        )) prepare.call(reply + extra, "INVALID_INPUT")
        translate.call(message + ("to_language_code" to "not-a-language"), "INVALID_INPUT")
        summarize.call(message + ("tone" to "unknown"), "INVALID_INPUT")
        rich.call(message + ("message_id" to 1.25), "INVALID_INPUT")
        verify { client wasNot Called }
    }

    @Test
    fun `forbidden chats fail before sending text or fetching messages`() {
        val denied = message + ("chat_id" to 77)
        translate.call(denied + ("to_language_code" to "en"), "CHAT_FORBIDDEN")
        summarize.call(denied, "CHAT_FORBIDDEN")
        rich.call(denied, "CHAT_FORBIDDEN")
        prepare.call(reply + ("chat_id" to 77), "CHAT_FORBIDDEN")
        verify { client wasNot Called }
    }

    @Test
    fun `only a call that may reach Telegram uses the anti-spam quota`() {
        val antiSpam = mockk<AntiSpamGuardService>(relaxed = true)
        val charged = OperationGuardService(ServerModeProperties(readOnly = false), antiSpam)
        val calls = mapOf(
            TranslateMessageTool(client, support, charged) to message + ("to_language_code" to "en"),
            SummarizeMessageTool(client, support, charged) to message,
            PrepareReplyTool(client, support, charged) to reply,
        )
        every { client.translateMessage(42, 8, "en", "neutral") } returns preview
        every { client.summarizeMessage(42, 8, "", "neutral") } returns preview
        every { client.prepareReply(42, "hello", ReplyTransform.Fix) } returns preview
        for ((tool, args) in calls) {
            tool.call(args - "chat_id", "INVALID_INPUT")
            tool.call(args + ("chat_id" to 77), "CHAT_FORBIDDEN")
        }
        verify { antiSpam wasNot Called }
        for ((tool, args) in calls) tool.call(args)
        verify(exactly = 3) { antiSpam.check(any(), any()) }
    }

    @Test
    fun `the documented text limit holds when the operator allows longer input`() {
        fun prepareWith(limit: Int) = PrepareReplyTool(client, TextToolSupport(resolver, GuardrailService(
            McpSecurityProperties(guardrails = McpSecurityProperties.GuardrailProps(maxToolInputLength = limit)),
            TelegramProperties()), mockk(relaxed = true), mapper, SimpleMeterRegistry()), guard)
        val longest = "x".repeat(4096)
        every { client.prepareReply(42, longest, ReplyTransform.Fix) } returns preview
        prepareWith(10_000).call(reply + ("text" to longest))
        prepareWith(10_000).call(reply + ("text" to longest + "x"), "INVALID_INPUT")
        prepareWith(100).call(reply + ("text" to "x".repeat(101)), "INVALID_INPUT")
        verify(exactly = 1) { client.prepareReply(any(), any(), any(), any()) }
    }

    @Test
    fun `read-only blocks both discovery and direct invocation of quota tools`() {
        val locked = OperationGuardService(ServerModeProperties(readOnly = true), mockk(relaxed = true))
        val policy = ToolSurfacePolicy(McpSecurityProperties(toolProfile = McpToolProfile.INBOX))
        for (name in listOf("prepare_reply", "summarize_message", "translate_message")) {
            assertFalse(policy.isVisible(name, true))
            assertTrue(policy.isVisible(name, false))
            assertFalse(OperationGuardService.annotationsFor(name).readOnlyHint())
        }
        PrepareReplyTool(client, support, locked).call(reply, "READ_ONLY")
        SummarizeMessageTool(client, support, locked).call(message, "READ_ONLY")
        TranslateMessageTool(client, support, locked).call(message + ("to_language_code" to "ru"), "READ_ONLY")
        verify { client wasNot Called }
    }
}

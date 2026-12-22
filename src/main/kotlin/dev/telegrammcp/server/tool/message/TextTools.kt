package dev.telegrammcp.server.tool.message

import com.fasterxml.jackson.databind.ObjectMapper
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.model.ReplyTransform
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.service.OperationGuardService
import dev.telegrammcp.server.tool.McpToolHandler
import dev.telegrammcp.server.tool.ToolInputParsers
import dev.telegrammcp.server.tool.ToolNumbers
import dev.telegrammcp.server.tool.ToolSupport
import dev.telegrammcp.server.util.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import io.modelcontextprotocol.server.McpSyncServerExchange
import org.springframework.stereotype.Component

private object TextInputs {
    // Exact target identifiers from tdlight-api 4.0.565 TranslateText.toLanguageCode.
    private val languages = (
        "af sq am ar hy az eu be bn bs bg ca ceb zh-CN zh zh-Hans zh-TW zh-Hant co hr cs da nl en eo et " +
            "fi fr fy gl ka de el gu ht ha haw he iw hi hmn hu is ig id in ga it ja jv kn kk km rw ko " +
            "ku ky lo la lv lt lb mk mg ms ml mt mi mr mn my ne no ny or ps fa pl pt pt-BR pa ro ru sm gd sr " +
            "st sn sd si sk sl so es su sw sv tl tg ta tt te th tr tk uk ur ug uz vi cy xh yi ji yo zu"
        ).split(" ")
    private val tones = listOf("formal", "neutral", "casual")
    private val chat = mapOf("chat_id" to mapOf("type" to listOf("string", "integer"),
        "description" to "Target chat ID, @username, +phone or self. Secret chats are unsupported."))
    val message = chat + ("message_id" to mapOf("type" to "integer", "minimum" to 1))
    val translation = mapOf(
        "to_language_code" to mapOf("type" to "string", "enum" to languages),
        "tone" to mapOf("type" to "string", "enum" to tones, "description" to "Optional translation or summary tone, defaults to neutral"),
    )
    val reply = chat + translation + mapOf(
        "text" to mapOf("type" to "string", "minLength" to 1, "description" to "Text for Telegram to process (max 4096 characters)"),
        "parse_mode" to mapOf("type" to "string", "enum" to listOf("plain", "html", "markdown")),
        "action" to mapOf("type" to "string", "enum" to listOf("translate", "fix", "compose")),
        "style_name" to mapOf("type" to "string", "description" to "Exact name from list_text_styles, for compose"),
        "add_emojis" to mapOf("type" to "boolean", "description" to "Optional for compose, defaults to false"),
    )

    fun schema(fields: Map<String, Any> = emptyMap(), vararg required: String) =
        mapOf("type" to "object", "properties" to fields, "required" to required.toList(), "additionalProperties" to false)

    fun messageId(args: Map<String, Any>): Long =
        ToolNumbers.long(args["message_id"], "message_id").also { require(it > 0) { "message_id must be positive" } }

    fun language(args: Map<String, Any>, optional: Boolean = false): String {
        if (optional && "to_language_code" !in args) return ""
        val code = args["to_language_code"]
        require(code is String && code in languages) { "A supported to_language_code is required" }
        return code
    }

    fun tone(args: Map<String, Any>): String {
        if ("tone" !in args) return "neutral"
        val tone = args["tone"]
        require(tone is String && tone in tones) { "tone must be formal, neutral or casual" }
        return tone
    }

    fun transform(args: Map<String, Any>): ReplyTransform = when (args["action"]) {
        "translate" -> {
            require("style_name" !in args && "add_emojis" !in args) { "Only compose accepts style_name and add_emojis" }
            ReplyTransform.Translate(language(args), tone(args))
        }
        "fix" -> {
            require(listOf("style_name", "add_emojis", "tone", "to_language_code").none(args::containsKey)) {
                "fix accepts no translation or style options"
            }
            ReplyTransform.Fix
        }
        "compose" -> {
            require("tone" !in args) { "compose uses style_name instead of tone" }
            val style = args.getOrDefault("style_name", "")
            val emoji = args.getOrDefault("add_emojis", false)
            require(style is String && emoji is Boolean) { "Expected a string style_name and boolean add_emojis" }
            val target = language(args, optional = true)
            require(style.isNotBlank() || emoji || target.isNotEmpty()) { "Specify a style, translation or emojis" }
            ReplyTransform.Compose(style, target, emoji)
        }
        else -> throw IllegalArgumentException("action must be translate, fix or compose")
    }
}

@Component
class TextToolSupport(
    private val entityResolver: EntityResolverService,
    val guardrails: GuardrailService,
    private val audit: AuditService,
    private val mapper: ObjectMapper,
    private val metrics: MeterRegistry,
) {
    private val log = StructuredLogger.forClass<TextToolSupport>()

    fun chat(args: Map<String, Any>): Long {
        val id = entityResolver.resolve(requireNotNull(args["chat_id"]) { "chat_id is required" })
        guardrails.validateChatAccess(id)
        return id
    }

    fun run(tool: String, args: Map<String, Any>, block: () -> Any) =
        ToolSupport.execute(tool, args, mapper, metrics, log, "Telegram text operation failed", audit, block)
}

@Component
class TranslateMessageTool(
    private val telegramClient: TelegramClientService,
    private val support: TextToolSupport,
    private val operationGuardService: OperationGuardService,
) : McpToolHandler {
    companion object { const val TOOL_NAME = "translate_message" }

    override fun definition() = ToolSupport.definition(TOOL_NAME,
        "Translate one Telegram message or caption for preview. Requires a user account and quota permission.",
        TextInputs.schema(TextInputs.message + TextInputs.translation, "chat_id", "message_id", "to_language_code"))

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>) =
        support.run(TOOL_NAME, arguments) {
            val language = TextInputs.language(arguments)
            val tone = TextInputs.tone(arguments)
            val messageId = TextInputs.messageId(arguments)
            operationGuardService.checkPolicy(TOOL_NAME, arguments)
            val chatId = support.chat(arguments)
            // Also charges the anti-spam quota, so a refused chat costs nothing.
            operationGuardService.checkPermission(TOOL_NAME, arguments)
            telegramClient.translateMessage(chatId, messageId, language, tone)
        }
}

@Component
class SummarizeMessageTool(
    private val telegramClient: TelegramClientService,
    private val support: TextToolSupport,
    private val operationGuardService: OperationGuardService,
) : McpToolHandler {
    companion object { const val TOOL_NAME = "summarize_message" }

    override fun definition() = ToolSupport.definition(TOOL_NAME,
        "Get Telegram's summary of one eligible message. Omit to_language_code for the original language. Requires quota permission.",
        TextInputs.schema(TextInputs.message + TextInputs.translation, "chat_id", "message_id"))

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>) =
        support.run(TOOL_NAME, arguments) {
            val language = TextInputs.language(arguments, optional = true)
            val tone = TextInputs.tone(arguments)
            val messageId = TextInputs.messageId(arguments)
            operationGuardService.checkPolicy(TOOL_NAME, arguments)
            val chatId = support.chat(arguments)
            // Also charges the anti-spam quota, so a refused chat costs nothing.
            operationGuardService.checkPermission(TOOL_NAME, arguments)
            telegramClient.summarizeMessage(chatId, messageId, language, tone)
        }
}

@Component
class PrepareReplyTool(
    private val telegramClient: TelegramClientService,
    private val support: TextToolSupport,
    private val operationGuardService: OperationGuardService,
) : McpToolHandler {
    companion object {
        const val TOOL_NAME = "prepare_reply"
        private const val MAX_TEXT_LENGTH = 4096
    }

    override fun definition() = ToolSupport.definition(TOOL_NAME,
        "Send text to Telegram for a preview only. Translate with to_language_code and optional tone, fix mistakes, " +
            "or compose with style_name, to_language_code or add_emojis. May use quota. Never posts or saves a draft.",
        TextInputs.schema(TextInputs.reply, "chat_id", "text", "action"))

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>) =
        support.run(TOOL_NAME, arguments) {
            val text = arguments["text"]
            require(text is String && text.isNotBlank() && '\u0000' !in text) { "Non-empty text without NUL is required" }
            require(text.length <= MAX_TEXT_LENGTH) { "text must not exceed $MAX_TEXT_LENGTH characters" }
            // The operator may set a lower limit.
            support.guardrails.validateInput(text)
            val transform = TextInputs.transform(arguments)
            val parseMode = ToolInputParsers.parseMode(arguments)
            operationGuardService.checkPolicy(TOOL_NAME, arguments)
            val chatId = support.chat(arguments)
            // Also charges the anti-spam quota, so a refused chat costs nothing.
            operationGuardService.checkPermission(TOOL_NAME, arguments)
            telegramClient.prepareReply(chatId, text, transform, parseMode)
        }
}

@Component
class GetRichMessageTool(
    private val telegramClient: TelegramClientService,
    private val support: TextToolSupport,
) : McpToolHandler {
    companion object { const val TOOL_NAME = "get_rich_message" }

    override fun definition() = ToolSupport.definition(TOOL_NAME,
        "Fetch a full Telegram Rich Message as bounded plain text. Check incomplete for omitted blocks or truncation.",
        TextInputs.schema(TextInputs.message, "chat_id", "message_id"))

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>) =
        support.run(TOOL_NAME, arguments) {
            val messageId = TextInputs.messageId(arguments)
            telegramClient.getRichMessage(support.chat(arguments), messageId)
        }
}

@Component
class ListTextStylesTool(
    private val telegramClient: TelegramClientService,
    private val support: TextToolSupport,
) : McpToolHandler {
    companion object { const val TOOL_NAME = "list_text_styles" }

    override fun definition() = ToolSupport.definition(TOOL_NAME,
        "List style names for prepare_reply on this user account. initialized=false means the first update is pending.",
        TextInputs.schema())

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>) =
        support.run(TOOL_NAME, arguments) { telegramClient.listTextStyles() }
}

@Component
class TelegramCapabilitiesTool(
    private val telegramClient: TelegramClientService,
    private val support: TextToolSupport,
) : McpToolHandler {
    companion object { const val TOOL_NAME = "get_telegram_capabilities" }

    override fun definition() = ToolSupport.definition(TOOL_NAME,
        "Check account type, Premium status and features in this TDLight build. Server availability and quota may vary.",
        TextInputs.schema())

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>) =
        support.run(TOOL_NAME, arguments) { telegramClient.getTelegramCapabilities() }
}

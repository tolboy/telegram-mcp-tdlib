package dev.telegrammcp.server.client

import dev.telegrammcp.server.exception.TelegramFeatureException
import dev.telegrammcp.server.model.*
import it.tdlight.jni.TdApi

/**
 * TDLib opens a session by announcing an empty list and only then asks Telegram
 * for the styles, so an empty first update means "still loading". A list that
 * becomes empty later stays initialized.
 */
class TextStyleState {
    @Volatile private var current = TextStyles(false, emptyList())

    fun replace(update: TdApi.UpdateTextCompositionStyles) {
        val styles = update.styles.orEmpty().map { TextStyle(it.name, it.title) }
        current = TextStyles(current.initialized || styles.isNotEmpty(), styles)
    }

    fun snapshot(): TextStyles = current
}

internal class TdLibTextAdapter(
    private val support: TdLibClientSupport,
    private val styles: TextStyleState,
) {
    private fun <T : TdApi.Object> request(operation: String, function: TdApi.Function<T>): T =
        support.withResilience(operation) { support.send<T>(function) }

    private fun me() = request("getMe", TdApi.GetMe())

    fun capabilities(): TelegramCapabilities {
        val user = me()
        val bot = user.type is TdApi.UserTypeBot
        val userFeature = if (bot) "user_account_required" else "available_in_build"
        return TelegramCapabilities(
            accountType = if (bot) "bot" else "user",
            premium = user.isPremium,
            textProcessing = userFeature,
            textStylesInitialized = !bot && styles.snapshot().initialized,
            richMessageReading = userFeature,
            nativeWidgets = "unsupported_in_build",
            newsfeed = "unsupported_in_build",
            chatCompositionSettings = "unsupported_in_build",
            speechInFile = "unsupported_in_build",
        )
    }

    private fun requireUser() {
        if (me().type is TdApi.UserTypeBot) {
            throw TelegramFeatureException("USER_ACCOUNT_REQUIRED", "Select a Telegram user account for this operation")
        }
    }

    private fun checkChat(chatId: Long) {
        requireUser()
        val chat = request("getChat", TdApi.GetChat(chatId))
        if (chat.type == null || chat.type is TdApi.ChatTypeSecret) {
            throw TelegramFeatureException("CHAT_UNSUPPORTED", "Text processing requires a non-secret chat")
        }
    }

    fun listTextStyles(): TextStyles {
        requireUser()
        return styles.snapshot()
    }

    fun getRichMessage(chatId: Long, messageId: Long): RichMessageText {
        checkChat(chatId)
        val rich = request("getFullRichMessage", TdApi.GetFullRichMessage(chatId, messageId))
        return RichMessageRenderer.render(rich, RichMessageRenderer.FULL_LIMIT)
    }

    fun translateMessage(chatId: Long, messageId: Long, language: String, tone: String): TextPreview {
        checkChat(chatId)
        val message = request("getMessage", TdApi.GetMessage(chatId, messageId))
        val source = message.content
        if (source is TdApi.MessageRichMessage) {
            val rich = request("translateMessageRichMessage",
                TdApi.TranslateMessageRichMessage(chatId, messageId, language, tone))
            val result = RichMessageRenderer.render(rich, RichMessageRenderer.FULL_LIMIT)
            // TDLib translates the blocks it holds, so a partial source stays partial.
            return TextPreview(result.text, result.entities, incomplete = result.incomplete || source.message?.isFull != true)
        }
        return request("translateMessageText", TdApi.TranslateMessageText(chatId, messageId, language, tone)).preview()
    }

    fun summarizeMessage(chatId: Long, messageId: Long, language: String, tone: String): TextPreview {
        checkChat(chatId)
        val message = request("getMessage", TdApi.GetMessage(chatId, messageId))
        if (message.summaryLanguageCode.isNullOrEmpty()) {
            throw TelegramFeatureException("SUMMARY_UNAVAILABLE", "Telegram has no summary for this message")
        }
        return request("summarizeMessage", TdApi.SummarizeMessage(chatId, messageId, language, tone)).preview()
    }

    fun prepareReply(chatId: Long, text: String, transform: ReplyTransform, parseMode: ParseMode): TextPreview {
        checkChat(chatId)
        val input = if (parseMode == ParseMode.PLAIN) TdApi.FormattedText(text, emptyArray())
            else support.withResilience("parseTextEntities") { support.formatText(text, parseMode) }
        return when (transform) {
            is ReplyTransform.Translate ->
                request("translateText", TdApi.TranslateText(input, transform.language, transform.tone)).preview()
            ReplyTransform.Fix -> {
                val fixed = request("fixTextWithAi", TdApi.FixTextWithAi(input))
                fixed.text.preview(fixed.diffText)
            }
            is ReplyTransform.Compose -> {
                val snapshot = styles.snapshot()
                if (transform.style.isNotEmpty() && !snapshot.initialized) {
                    throw TelegramFeatureException("STYLES_UNAVAILABLE", "Telegram has not supplied text styles yet")
                }
                require(transform.style.isEmpty() || snapshot.styles.any { it.name == transform.style }) {
                    "Unknown style_name for this account. See list_text_styles"
                }
                request("composeTextWithAi",
                    TdApi.ComposeTextWithAi(input, transform.language, transform.style, transform.addEmojis)).preview()
            }
        }
    }

    private fun TdApi.FormattedText.preview(diff: TdApi.DiffText? = null) = TextPreview(
        text = text,
        entities = entities.orEmpty().map { entity ->
            val type = entity.type
            val value = when (type) {
                is TdApi.TextEntityTypeTextUrl -> type.url
                is TdApi.TextEntityTypePreCode -> type.language
                is TdApi.TextEntityTypeMentionName -> type.userId.toString()
                is TdApi.TextEntityTypeCustomEmoji -> type.customEmojiId.toString()
                is TdApi.TextEntityTypeMediaTimestamp -> type.mediaTimestamp.toString()
                is TdApi.TextEntityTypeDateTime -> type.unixTime.toString()
                else -> null
            }
            TextSpan(entity.offset, entity.length, type.javaClass.simpleName.removePrefix("TextEntityType"), value)
        },
        diffText = diff?.text,
        changes = diff?.entities.orEmpty().map { change ->
            val type = change.type
            TextSpan(change.offset, change.length, type.javaClass.simpleName.removePrefix("DiffEntityType"),
                (type as? TdApi.DiffEntityTypeReplace)?.oldText)
        },
    )
}

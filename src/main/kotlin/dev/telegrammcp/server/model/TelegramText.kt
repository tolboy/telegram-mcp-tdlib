package dev.telegrammcp.server.model

/** Text entities and correction spans use TDLib's UTF-16 offsets. */
data class TextSpan(
    val offset: Int,
    val length: Int,
    val type: String,
    /** Link target, language, original text of a replacement, or decimal identifier. */
    val value: String? = null,
)

data class TextPreview(
    val text: String,
    val entities: List<TextSpan>,
    val diffText: String? = null,
    val changes: List<TextSpan> = emptyList(),
    val incomplete: Boolean = false,
)

data class TextStyle(val name: String, val title: String)
data class TextStyles(val initialized: Boolean, val styles: List<TextStyle>)

sealed interface ReplyTransform {
    data class Translate(val language: String, val tone: String) : ReplyTransform
    data object Fix : ReplyTransform
    data class Compose(val style: String, val language: String, val addEmojis: Boolean) : ReplyTransform
}

data class RichMessageText(
    val text: String,
    val incomplete: Boolean,
    /** Links, mentions and dates whose target the visible text does not show. */
    val entities: List<TextSpan> = emptyList(),
)

data class TelegramCapabilities(
    val accountType: String,
    val premium: Boolean,
    val textProcessing: String,
    val textStylesInitialized: Boolean,
    val richMessageReading: String,
    val nativeWidgets: String,
    val newsfeed: String,
    val chatCompositionSettings: String,
    val speechInFile: String,
    /** Build support alone doesn't establish Telegram's live rollout or the remaining quota. */
    val serverAvailability: String = "unknown",
)

data class WidgetValidation(
    val valid: Boolean,
    val htmlBytes: Int,
    val compressedBytes: Int?,
    val publicDataBytes: Int,
    val chatDataBytes: Int,
    val errors: List<String>,
    val warnings: List<String>,
)

package dev.telegrammcp.server.client

import dev.telegrammcp.server.model.RichMessageText
import dev.telegrammcp.server.model.TextSpan
import it.tdlight.jni.TdApi

/**
 * Plain text, plus the targets of links, mentions and dates as spans. Never
 * dereference an embedded resource or include raw HTML or button actions.
 */
internal class RichMessageRenderer private constructor(private val limit: Int) {
    companion object {
        const val FULL_LIMIT = 32768
        private const val MAX_CELL_SPAN = 100

        fun render(message: TdApi.RichMessage?, limit: Int = 4096): RichMessageText {
            val renderer = RichMessageRenderer(limit)
            renderer.blocks(message?.blocks, 0)
            val text = renderer.out.toString().trimEnd()
            val entities = renderer.spans.mapNotNull { span ->
                span.copy(length = minOf(span.length, text.length - span.offset)).takeIf { it.length > 0 }
            }
            return RichMessageText(text, message?.isFull != true || renderer.incomplete, entities)
        }

        /** Whether the loaded part of [message] mentions the user by ID or by one of the lower-case [usernames]. */
        fun mentions(message: TdApi.RichMessage?, userId: Long, usernames: Set<String>): Boolean {
            val renderer = RichMessageRenderer(FULL_LIMIT)
            renderer.blocks(message?.blocks, 0)
            return userId in renderer.mentionedIds || renderer.mentionedNames.any { it in usernames }
        }
    }

    private val out = StringBuilder()
    private val spans = mutableListOf<TextSpan>()
    private val mentionedIds = mutableSetOf<Long>()
    private val mentionedNames = mutableSetOf<String>()
    private var spanValueBudget = limit
    private var budget = 4096
    private var incomplete = false

    private fun accept(depth: Int): Boolean {
        if (depth <= 32 && budget-- > 0 && out.length < limit) return true
        incomplete = true
        return false
    }

    private fun append(text: String?) {
        if (text.isNullOrEmpty()) return
        var count = minOf(text.length, limit - out.length)
        if (count < text.length) {
            incomplete = true
            if (count > 0 && text[count - 1].isHighSurrogate()) count--
        }
        out.append(text, 0, count)
    }

    private fun blocks(items: Array<TdApi.PageBlock>?, depth: Int, afterLabel: Boolean = false) {
        for ((index, block) in items.orEmpty().withIndex()) {
            if (!accept(depth)) return
            if ((!afterLabel || index > 0) && out.isNotEmpty() && out.last() != '\n') append("\n")
            when (block) {
                is TdApi.PageBlockTitle -> inline(block.title)
                is TdApi.PageBlockSubtitle -> inline(block.subtitle)
                is TdApi.PageBlockHeader -> inline(block.header)
                is TdApi.PageBlockSubheader -> inline(block.subheader)
                is TdApi.PageBlockAuthorDate -> inline(block.author)
                is TdApi.PageBlockSectionHeading -> inline(block.text)
                is TdApi.PageBlockKicker -> inline(block.kicker)
                is TdApi.PageBlockParagraph -> inline(block.text)
                is TdApi.PageBlockPreformatted -> inline(block.text)
                is TdApi.PageBlockFooter -> inline(block.footer)
                is TdApi.PageBlockMathematicalExpression -> append(block.expression)
                is TdApi.PageBlockDivider -> append("---")
                is TdApi.PageBlockAnchor -> Unit
                is TdApi.PageBlockDetails -> {
                    inline(block.header)
                    blocks(block.blocks, depth + 1)
                }
                is TdApi.PageBlockList -> for (item in block.items.orEmpty()) {
                    if (!accept(depth)) return
                    if (out.isNotEmpty() && out.last() != '\n') append("\n")
                    append(when {
                        item.hasCheckbox -> if (item.isChecked) "[x]" else "[ ]"
                        item.label.isNullOrBlank() -> "•"
                        else -> item.label
                    })
                    append(" ")
                    blocks(item.blocks, depth + 1, afterLabel = true)
                }
                is TdApi.PageBlockBlockQuote -> {
                    blocks(block.blocks, depth + 1)
                    credit(block.credit)
                }
                is TdApi.PageBlockExpandableBlockQuote -> {
                    inline(block.text)
                    credit(block.credit)
                }
                is TdApi.PageBlockPullQuote -> {
                    inline(block.text)
                    credit(block.credit)
                }
                is TdApi.PageBlockTable -> table(block, depth)
                is TdApi.PageBlockPhoto -> media(block.caption)
                is TdApi.PageBlockAnimation -> media(block.caption)
                is TdApi.PageBlockAudio -> media(block.caption)
                is TdApi.PageBlockDocument -> media(block.caption)
                is TdApi.PageBlockVideo -> media(block.caption)
                is TdApi.PageBlockVoiceNote -> media(block.caption)
                is TdApi.PageBlockEmbedded -> media(block.caption)
                is TdApi.PageBlockSlideshow -> {
                    blocks(block.blocks, depth + 1)
                    media(block.caption)
                }
                is TdApi.PageBlockCollage -> {
                    blocks(block.blocks, depth + 1)
                    media(block.caption)
                }
                is TdApi.PageBlockCover -> blocks(arrayOf(block.cover), depth + 1)
                else -> incomplete = true
            }
        }
    }

    /** One tab per column, with empty columns where a cell above or to the left spans into the row. */
    private fun table(block: TdApi.PageBlockTable, depth: Int) {
        inline(block.caption)
        val coveredUntilRow = HashMap<Int, Long>()
        for ((rowIndex, row) in block.cells.orEmpty().withIndex()) {
            if (!accept(depth)) return
            if (out.isNotEmpty()) append("\n")
            var column = 0
            fun skipCovered() {
                while ((coveredUntilRow[column] ?: 0) > rowIndex && accept(depth)) {
                    if (column > 0) append("\t")
                    column++
                }
            }
            for (cell in row) {
                skipCovered()
                if (!accept(depth)) return
                if (column > 0) append("\t")
                inline(cell.text)
                // The author picks these numbers, so they are bounded like everything else.
                repeat(cell.colspan.coerceIn(1, MAX_CELL_SPAN)) { index ->
                    if (index > 0) append("\t")
                    val until = rowIndex.toLong() + cell.rowspan.coerceAtLeast(1)
                    coveredUntilRow[column] = maxOf(coveredUntilRow[column] ?: 0, until)
                    column++
                }
            }
            skipCovered()
        }
    }

    private fun credit(value: TdApi.RichText?) {
        if (value != null) {
            append("\n")
            inline(value)
        }
    }

    private fun media(caption: TdApi.PageBlockCaption?) {
        incomplete = true
        inline(caption?.text)
        credit(caption?.credit)
    }

    /** Keeps what the visible text does not show; the same type names as ordinary message entities. */
    private fun span(text: TdApi.RichText?, depth: Int, type: String, value: String?) {
        val start = out.length
        inline(text, depth + 1)
        if (value.isNullOrEmpty() || out.length == start || out.substring(start) == value) return
        if (value.length > spanValueBudget) {
            incomplete = true
            return
        }
        spanValueBudget -= value.length
        spans += TextSpan(start, out.length - start, type, value)
    }

    private fun inline(value: TdApi.RichText?, depth: Int = 0) {
        if (value == null || !accept(depth)) return
        when (value) {
            is TdApi.RichTextPlain -> append(value.text)
            is TdApi.RichTexts -> for (part in value.texts.orEmpty()) {
                if (budget <= 0 || out.length >= limit) {
                    incomplete = true
                    return
                }
                inline(part, depth + 1)
            }
            is TdApi.RichTextCustomEmoji -> append(value.alternativeText)
            is TdApi.RichTextMathematicalExpression -> append(value.expression)
            is TdApi.RichTextAnchor -> Unit
            is TdApi.RichTextBold -> inline(value.text, depth + 1)
            is TdApi.RichTextItalic -> inline(value.text, depth + 1)
            is TdApi.RichTextUnderline -> inline(value.text, depth + 1)
            is TdApi.RichTextStrikethrough -> inline(value.text, depth + 1)
            is TdApi.RichTextSpoiler -> inline(value.text, depth + 1)
            is TdApi.RichTextSubscript -> inline(value.text, depth + 1)
            is TdApi.RichTextSuperscript -> inline(value.text, depth + 1)
            is TdApi.RichTextMarked -> inline(value.text, depth + 1)
            is TdApi.RichTextDateTime -> span(value.text, depth, "DateTime", value.unixTime.toString())
            is TdApi.RichTextMention -> {
                value.username?.let { mentionedNames += it.removePrefix("@").lowercase() }
                inline(value.text, depth + 1)
            }
            is TdApi.RichTextHashtag -> inline(value.text, depth + 1)
            is TdApi.RichTextCashtag -> inline(value.text, depth + 1)
            is TdApi.RichTextBankCardNumber -> inline(value.text, depth + 1)
            is TdApi.RichTextTonAddress -> inline(value.text, depth + 1)
            is TdApi.RichTextBotCommand -> inline(value.text, depth + 1)
            is TdApi.RichTextFixed -> inline(value.text, depth + 1)
            is TdApi.RichTextMentionName -> {
                mentionedIds += value.userId
                span(value.text, depth, "MentionName", value.userId.toString())
            }
            is TdApi.RichTextUrl -> span(value.text, depth, "TextUrl", value.url)
            is TdApi.RichTextEmailAddress -> inline(value.text, depth + 1)
            is TdApi.RichTextPhoneNumber -> inline(value.text, depth + 1)
            is TdApi.RichTextDiff -> inline(value.text, depth + 1)
            is TdApi.RichTextReference -> inline(value.text, depth + 1)
            is TdApi.RichTextReferenceLink -> inline(value.text, depth + 1)
            is TdApi.RichTextAnchorLink -> inline(value.text, depth + 1)
            else -> incomplete = true
        }
    }
}

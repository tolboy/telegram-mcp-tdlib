package dev.telegrammcp.server.client

import dev.telegrammcp.server.model.RichMessageText
import it.tdlight.jni.TdApi

/** Plain text only. Never dereference an embedded resource or include raw HTML or button actions. */
internal class RichMessageRenderer private constructor(private val limit: Int) {
    companion object {
        const val FULL_LIMIT = 32768

        fun render(message: TdApi.RichMessage?, limit: Int = 4096): RichMessageText {
            val renderer = RichMessageRenderer(limit)
            renderer.blocks(message?.blocks, 0)
            return RichMessageText(renderer.out.toString().trimEnd(), message?.isFull != true || renderer.incomplete)
        }
    }

    private val out = StringBuilder()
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
                is TdApi.PageBlockTable -> {
                    inline(block.caption)
                    for (row in block.cells.orEmpty()) {
                        if (!accept(depth)) return
                        if (out.isNotEmpty()) append("\n")
                        for ((i, cell) in row.withIndex()) {
                            if (!accept(depth)) return
                            if (i > 0) append("\t")
                            inline(cell.text)
                        }
                    }
                }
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
            is TdApi.RichTextDateTime -> inline(value.text, depth + 1)
            is TdApi.RichTextMention -> inline(value.text, depth + 1)
            is TdApi.RichTextHashtag -> inline(value.text, depth + 1)
            is TdApi.RichTextCashtag -> inline(value.text, depth + 1)
            is TdApi.RichTextBankCardNumber -> inline(value.text, depth + 1)
            is TdApi.RichTextTonAddress -> inline(value.text, depth + 1)
            is TdApi.RichTextBotCommand -> inline(value.text, depth + 1)
            is TdApi.RichTextFixed -> inline(value.text, depth + 1)
            is TdApi.RichTextMentionName -> inline(value.text, depth + 1)
            is TdApi.RichTextUrl -> inline(value.text, depth + 1)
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

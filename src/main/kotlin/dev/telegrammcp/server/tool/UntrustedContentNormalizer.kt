package dev.telegrammcp.server.tool

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import dev.telegrammcp.server.model.RichMessageText
import dev.telegrammcp.server.model.TextPreview
import dev.telegrammcp.server.model.TextSpan

/**
 * Makes invisible or direction-changing Unicode visible before Telegram data
 * crosses the MCP trust boundary.
 *
 * This deliberately does not filter words or instruction-like phrases.
 * Telegram content remains data, including text that happens to look like a
 * prompt. Only characters that can alter terminal/model presentation without
 * being visible are replaced by a reversible `\\uXXXX` representation.
 */
object UntrustedContentNormalizer {

    data class Result(
        val value: Any?,
        val escapedCharacterCount: Int,
    )

    fun normalize(
        value: Any?,
        objectMapper: ObjectMapper,
    ): Result {
        // A preview is meant to be sent back, so joiners that belong to its words
        // and emoji stay. Everywhere else they are escaped like other invisibles.
        val preview = value as? TextPreview
        val wireValue = when (value) {
            is TextPreview -> adjustSpans(value)
            is RichMessageText -> adjustOffsets(value.text, value.entities, keepJoiners = false).let {
                value.copy(entities = it, incomplete = value.incomplete || it.size < value.entities.size)
            }
            else -> value
        }
        val tree = objectMapper.valueToTree<JsonNode>(wireValue)
        val counter = Counter(keepJoiners = preview != null)
        val normalized = normalizeNode(tree, counter)
        val converted = objectMapper.convertValue(normalized, Any::class.java)
        return Result(converted, counter.value)
    }

    /**
     * Telegram indexes the original UTF-16 text. The client sees the escaped text.
     * A span outside its text is dropped: the remote call has already spent
     * quota, so the text itself must still reach the caller.
     */
    private fun adjustSpans(preview: TextPreview): TextPreview {
        val entities = adjustOffsets(preview.text, preview.entities, keepJoiners = true)
        val changes = adjustOffsets(preview.diffText.orEmpty(), preview.changes, keepJoiners = true)
        val dropped = entities.size < preview.entities.size || changes.size < preview.changes.size
        return preview.copy(entities = entities, changes = changes, incomplete = preview.incomplete || dropped)
    }

    private fun adjustOffsets(source: String, spans: List<TextSpan>, keepJoiners: Boolean): List<TextSpan> {
        if (spans.isEmpty()) return spans
        val offsets = IntArray(source.length + 1)
        var index = 0
        while (index < source.length) {
            val codePoint = source.codePointAt(index)
            val units = Character.charCount(codePoint)
            val width = if (shouldEscape(source, index, codePoint, keepJoiners)) {
                escapeCodePoint(codePoint).length
            } else {
                units
            }
            if (units == 2) offsets[index + 1] = offsets[index]
            offsets[index + units] = offsets[index] + width
            index += units
        }
        return spans.mapNotNull { span ->
            if (span.offset !in 0..source.length || span.length !in 0..(source.length - span.offset)) return@mapNotNull null
            val start = offsets[span.offset]
            span.copy(offset = start, length = offsets[span.offset + span.length] - start)
        }
    }

    fun normalizeText(value: String): Pair<String, Int> {
        val counter = Counter()
        return normalizeString(value, counter) to counter.value
    }

    private fun normalizeNode(
        node: JsonNode,
        counter: Counter,
    ): JsonNode = when {
        node.isTextual -> TextNode(normalizeString(node.textValue(), counter))
        node.isObject -> normalizeObject(node as ObjectNode, counter)
        node.isArray -> normalizeArray(node as ArrayNode, counter)
        else -> node.deepCopy()
    }

    private fun normalizeObject(
        source: ObjectNode,
        counter: Counter,
    ): ObjectNode {
        val result = source.objectNode()
        source.properties().forEach { (name, value) ->
            result.set<JsonNode>(normalizeString(name, counter), normalizeNode(value, counter))
        }
        return result
    }

    private fun normalizeArray(
        source: ArrayNode,
        counter: Counter,
    ): ArrayNode {
        val result = source.arrayNode()
        source.forEach { result.add(normalizeNode(it, counter)) }
        return result
    }

    private fun normalizeString(
        source: String,
        counter: Counter,
    ): String = buildString(source.length) {
        var index = 0
        while (index < source.length) {
            val codePoint = source.codePointAt(index)
            if (shouldEscape(source, index, codePoint, counter.keepJoiners)) {
                counter.value++
                append(escapeCodePoint(codePoint))
            } else {
                appendCodePoint(codePoint)
            }
            index += Character.charCount(codePoint)
        }
    }

    /**
     * Decides by Unicode property rather than by a list of known characters.
     * Tag characters and variation selectors can carry a whole hidden message,
     * and a model may decode what a person reading the chat never sees.
     */
    private fun shouldEscape(source: String, index: Int, codePoint: Int, keepJoiners: Boolean): Boolean =
        when (codePoint) {
            '\n'.code, '\r'.code, '\t'.code -> false
            in 0x00..0x1F, in 0x7F..0x9F -> true
            in 0x20..0x7E -> false
            ZWNJ, ZWJ -> !(keepJoiners && joinsVisibleText(source, index, codePoint))
            in 0xFE00..0xFE0F, in 0xE0100..0xE01EF -> !selectsVisibleVariant(source, index, codePoint)
            // Tag characters, including code points Unicode has not assigned yet.
            in 0xE0000..0xE0FFF -> !belongsToFlag(source, index)
            in VISIBLE_FORMAT_CHARACTERS -> false
            in MONGOLIAN_SELECTORS -> index == 0 ||
                Character.UnicodeScript.of(source.codePointBefore(index)) != Character.UnicodeScript.MONGOLIAN ||
                !Character.isLetter(source.codePointBefore(index))
            in BLANK_CHARACTERS -> true
            else -> when (Character.getType(codePoint).toByte()) {
                Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true
                else -> false
            }
        }

    /** Tags are visible only inside the three standard flags spelled with them: England, Scotland and Wales. */
    private fun belongsToFlag(source: String, index: Int): Boolean = TAG_FLAGS.any { flag ->
        (2 until flag.length step 2).any { source.regionMatches(index - it, flag, 0, flag.length) }
    }

    /** One selector directly after the character it styles, as in an emoji or an ideographic variant. */
    private fun selectsVisibleVariant(source: String, index: Int, selector: Int): Boolean {
        if (index == 0) return false
        val base = source.codePointBefore(index)
        if (selector != 0xFE0E && selector != 0xFE0F) {
            // Only the selectors registered variants use: the full range holds a hidden byte per ideograph.
            return Character.isIdeographic(base) && (selector in 0xFE00..0xFE02 || selector in 0xE0100..0xE011F)
        }
        // Digits, # and * are emoji only as a keycap.
        if (base < 0x80) return source.getOrNull(index + 1) == '\u20E3' && Character.isEmoji(base)
        return Character.isEmoji(base) || when (Character.getType(base).toByte()) {
            Character.OTHER_SYMBOL, Character.MATH_SYMBOL -> true
            else -> false
        }
    }

    /** A joiner between two emoji, or between letters of a script that spells words with joiners. */
    private fun joinsVisibleText(source: String, index: Int, joiner: Int): Boolean {
        if (index == 0) return false
        val before = source.codePointBefore(index)
        // Word-final joiners pick the letter form after an Indic vowel killer.
        if (index + 1 >= source.length) return before in WORD_FINAL_JOIN_BASES
        val after = source.codePointAt(index + 1)
        if (before in WORD_FINAL_JOIN_BASES && (Character.isWhitespace(after) || isPunctuation(after))) return true
        if (joiner == ZWJ && Character.isExtendedPictographic(after)) {
            return Character.isEmojiModifier(before) || Character.isExtendedPictographic(before) ||
                before == 0xFE0F && selectsVisibleVariant(source, index - 1, before)
        }
        val script = Character.UnicodeScript.of(before)
        return Character.UnicodeScript.of(after) in JOINING_SCRIPTS &&
            (script in JOINING_SCRIPTS || script == Character.UnicodeScript.INHERITED && Character.isLetter(after)) &&
            Character.getType(before).toByte() != Character.FORMAT
    }

    private fun isPunctuation(codePoint: Int): Boolean = when (Character.getType(codePoint).toByte()) {
        Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
        Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
        Character.OTHER_PUNCTUATION -> true
        else -> false
    }

    private fun escapeCodePoint(codePoint: Int): String =
        if (codePoint <= 0xFFFF) {
            "\\u%04X".format(codePoint)
        } else {
            val chars = Character.toChars(codePoint)
            chars.joinToString(separator = "") { "\\u%04X".format(it.code) }
        }

    private class Counter(val keepJoiners: Boolean = false, var value: Int = 0)

    private const val ZWNJ = 0x200C
    private const val ZWJ = 0x200D

    /** Black flag, region in tag letters, cancel tag. Every code point takes two UTF-16 units. */
    private val TAG_FLAGS = listOf("gbeng", "gbsct", "gbwls").map { region ->
        buildString {
            appendCodePoint(0x1F3F4)
            region.forEach { appendCodePoint(0xE0000 + it.code) }
            appendCodePoint(0xE007F)
        }
    }

    /** Viramas of the Indic joining scripts, the Malayalam vowel sign u, and Arabic heh as in the Hijri era mark. */
    private val WORD_FINAL_JOIN_BASES = setOf(
        0x094D, 0x09CD, 0x0A4D, 0x0ACD, 0x0B4D, 0x0BCD, 0x0C4D, 0x0CCD, 0x0D4D, 0x0DCA, 0x0D41, 0x0647,
    )

    /** Category Cf, yet drawn on screen: Arabic, Syriac and Kaithi number and verse signs. */
    private val VISIBLE_FORMAT_CHARACTERS =
        (0x0600..0x0605).toSet() + setOf(0x06DD, 0x070F, 0x0890, 0x0891, 0x08E2, 0x110BD, 0x110CD)

    /** Not category Cf, but drawn as nothing: joiner marks, Hangul and Khmer fillers, reserved code points. */
    private val BLANK_CHARACTERS =
        setOf(0x034F, 0x115F, 0x1160, 0x17B4, 0x17B5, 0x2065, 0x3164, 0xFFA0) + (0xFFF0..0xFFF8)

    private val MONGOLIAN_SELECTORS = setOf(0x180B, 0x180C, 0x180D, 0x180F)

    private val JOINING_SCRIPTS = setOf(
        Character.UnicodeScript.ARABIC, Character.UnicodeScript.SYRIAC, Character.UnicodeScript.MONGOLIAN,
        Character.UnicodeScript.DEVANAGARI, Character.UnicodeScript.BENGALI, Character.UnicodeScript.GURMUKHI,
        Character.UnicodeScript.GUJARATI, Character.UnicodeScript.ORIYA, Character.UnicodeScript.TAMIL,
        Character.UnicodeScript.TELUGU, Character.UnicodeScript.KANNADA, Character.UnicodeScript.MALAYALAM,
        Character.UnicodeScript.SINHALA, Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR,
    )
}

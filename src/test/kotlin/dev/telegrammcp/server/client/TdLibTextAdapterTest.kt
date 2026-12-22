package dev.telegrammcp.server.client

import dev.telegrammcp.server.exception.TelegramApiException
import dev.telegrammcp.server.exception.TelegramFeatureException
import dev.telegrammcp.server.model.ReplyTransform
import dev.telegrammcp.server.model.TextSpan
import dev.telegrammcp.server.model.TextStyle
import dev.telegrammcp.server.tool.ToolError
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.ratelimiter.RateLimiter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import it.tdlight.client.GenericResultHandler
import it.tdlight.client.GenericUpdateHandler
import it.tdlight.client.Result
import it.tdlight.client.SimpleTelegramClient
import it.tdlight.client.SimpleTelegramClientBuilder
import it.tdlight.jni.TdApi
import org.junit.jupiter.api.Test
import kotlin.test.*

class TdLibTextAdapterTest {
    private val client = mockk<SimpleTelegramClient>()
    private val styles = TextStyleState()
    private val service = TdLibClientService(
        client, RateLimiter.ofDefaults("text"), CircuitBreaker.ofDefaults("text"),
        SimpleMeterRegistry(), textStyles = styles,
    )
    private val calls = mutableListOf<TdApi.Function<*>>()
    private val me = TdApi.User().apply { type = TdApi.UserTypeRegular() }
    private val chat = TdApi.Chat().apply { type = TdApi.ChatTypePrivate() }
    private val message = TdApi.Message().apply { summaryLanguageCode = "en" }
    private val preview = TdApi.FormattedText("🙂 ok", arrayOf(TdApi.TextEntity(3, 2, TdApi.TextEntityTypeBold())))

    private fun respond(handler: (TdApi.Function<*>) -> TdApi.Object = { fail("Unexpected TDLib call") }) {
        every { client.send(any<TdApi.Function<TdApi.Object>>(), any<GenericResultHandler<TdApi.Object>>()) } answers {
            val request = firstArg<TdApi.Function<TdApi.Object>>()
            calls += request
            val response = when (request) {
                is TdApi.GetMe -> me
                is TdApi.GetChat -> chat
                is TdApi.GetMessage -> message
                else -> handler(request)
            }
            secondArg<GenericResultHandler<TdApi.Object>>().onResult(Result.of(response))
        }
    }

    @Test
    fun `translate and summarize preserve UTF16 spans and language parameters`() {
        respond { request ->
            when (request) {
                is TdApi.TranslateMessageText -> {
                    assertEquals(42L, request.chatId)
                    assertEquals(77L, request.messageId)
                    assertEquals("zh-Hant", request.toLanguageCode)
                    assertEquals("formal", request.tone)
                }
                is TdApi.SummarizeMessage -> {
                    assertEquals("", request.translateToLanguageCode)
                    assertEquals("neutral", request.tone)
                }
                else -> fail()
            }
            preview
        }
        val result = service.translateMessage(42, 77, "zh-Hant", "formal")
        assertEquals("🙂 ok", result.text)
        assertEquals(listOf(TextSpan(3, 2, "Bold")), result.entities)
        assertEquals(result, service.summarizeMessage(42, 77, "", "neutral"))
        message.summaryLanguageCode = ""
        val failure = assertFailsWith<TelegramFeatureException> { service.summarizeMessage(42, 77, "", "neutral") }
        assertEquals("SUMMARY_UNAVAILABLE", ToolError.from(failure).code)
        assertEquals(1, calls.count { it is TdApi.SummarizeMessage })
    }

    @Test
    fun `bot and secret chat fail before any message or text leaves the client`() {
        respond()
        me.type = TdApi.UserTypeBot()
        assertEquals("user_account_required", service.getTelegramCapabilities().textProcessing)
        assertFailsWith<TelegramFeatureException> { service.listTextStyles() }
        assertFailsWith<TelegramFeatureException> { service.prepareReply(1, "x", ReplyTransform.Fix) }
        assertTrue(calls.all { it is TdApi.GetMe })
        chat.type = TdApi.ChatTypeSecret()
        me.type = TdApi.UserTypeRegular()
        for (action in listOf<() -> Any>(
            { service.translateMessage(1, 2, "en", "neutral") },
            { service.summarizeMessage(1, 2, "", "neutral") },
            { service.prepareReply(1, "x", ReplyTransform.Fix) },
            { service.getRichMessage(1, 2) },
        )) assertEquals("CHAT_UNSUPPORTED", assertFailsWith<TelegramFeatureException> { action() }.code)
        assertTrue(calls.all { it is TdApi.GetMe || it is TdApi.GetChat })
    }

    private fun update(name: String) = TdApi.UpdateTextCompositionStyles(arrayOf(
        TdApi.TextCompositionStyle().apply {
            this.name = name
            title = "Style"
            prompt = "private instructions"
        },
    ))

    @Test
    fun `compose uses only the current snapshot and never sends or saves`() {
        val transform = ReplyTransform.Compose("my-style", "fr", true)
        respond {
            assertTrue(it is TdApi.ComposeTextWithAi)
            assertEquals("my-style", it.styleName)
            assertEquals("fr", it.translateToLanguageCode)
            assertTrue(it.addEmojis)
            assertEquals("hi", it.text.text)
            preview
        }
        assertFalse(service.listTextStyles().initialized)
        assertFailsWith<TelegramFeatureException> { service.prepareReply(42, "hi", transform) }
        // TDLib's opening update is empty while it still asks Telegram for the list.
        styles.replace(TdApi.UpdateTextCompositionStyles(emptyArray()))
        assertFalse(service.listTextStyles().initialized)
        styles.replace(update("other"))
        styles.replace(TdApi.UpdateTextCompositionStyles(emptyArray()))
        assertTrue(service.listTextStyles().initialized)
        assertFailsWith<IllegalArgumentException> { service.prepareReply(42, "hi", transform) }
        styles.replace(update("my-style"))
        assertEquals(listOf(TextStyle("my-style", "Style")), service.listTextStyles().styles)
        assertEquals(preview.text, service.prepareReply(42, "hi", transform).text)
        assertEquals(1, calls.count { !TelegramReadRequests.isSafeRead(it) })
    }

    @Test
    fun `late style updates after reconnect cannot cross clients with the same label`() {
        val factory = TdLibClientServiceFactory(TelegramConnectionStates(), SimpleMeterRegistry())
        fun attach(): Pair<TextStyleState, GenericUpdateHandler<TdApi.UpdateTextCompositionStyles>> {
            val builder = mockk<SimpleTelegramClientBuilder>(relaxed = true)
            val handler = slot<GenericUpdateHandler<TdApi.UpdateTextCompositionStyles>>()
            every { builder.addUpdateHandler(TdApi.UpdateTextCompositionStyles::class.java, capture(handler)) } returns Unit
            return factory.attach(builder, "work") to handler.captured
        }
        val (_, old) = attach()
        factory.release("work")
        val (current, fresh) = attach()
        old.onUpdate(update("stale"))
        assertFalse(current.snapshot().initialized)
        fresh.onUpdate(update("new"))
        old.onUpdate(update("stale"))
        assertEquals("new", current.snapshot().styles.single().name)
    }

    @Test
    fun `fix returns correction diff and translation consumes just one remote transform`() {
        respond {
            when (it) {
                is TdApi.FixTextWithAi -> TdApi.FixedText(preview, TdApi.DiffText("🙂 ok",
                    arrayOf(TdApi.DiffEntity(3, 2, TdApi.DiffEntityTypeReplace("ko")))))
                is TdApi.TranslateText -> {
                    assertEquals("ru", it.toLanguageCode)
                    assertEquals("casual", it.tone)
                    preview
                }
                else -> fail()
            }
        }
        val fixed = service.prepareReply(42, "🙂 ko", ReplyTransform.Fix)
        assertEquals("🙂 ok", fixed.diffText)
        assertEquals(listOf(TextSpan(3, 2, "Replace", "ko")), fixed.changes)
        service.prepareReply(42, "input", ReplyTransform.Translate("ru", "casual"))
        assertEquals(2, calls.count { !TelegramReadRequests.isSafeRead(it) })
    }

    @Test
    fun `parse markup before transforming without sending a message`() {
        respond {
            when (it) {
                is TdApi.ParseTextEntities -> {
                    assertTrue(it.parseMode is TdApi.TextParseModeHTML)
                    preview
                }
                is TdApi.TranslateText -> {
                    assertEquals(3, it.text.entities.single().offset)
                    preview
                }
                else -> fail()
            }
        }
        val result = service.prepareReply(42, "🙂 <b>ok</b>", ReplyTransform.Translate("en", "neutral"),
            dev.telegrammcp.server.model.ParseMode.HTML)
        assertEquals("Bold", result.entities.single().type)
        assertEquals(1, calls.count { !TelegramReadRequests.isSafeRead(it) })
    }

    @Test
    fun `premium rejection does not invite a retry`() {
        respond { TdApi.Error(400, "AICOMPOSE_FLOOD_PREMIUM") }
        val error = ToolError.from(assertFailsWith<TelegramApiException> {
            service.prepareReply(42, "text", ReplyTransform.Fix)
        })
        assertEquals("TELEGRAM_PREMIUM_REQUIRED", error.code)
        assertFalse(error.retryable)
        assertEquals(1, calls.count { it is TdApi.FixTextWithAi })
    }

    @Test
    fun `rich previews avoid network until the user asks for full content or translation`() {
        val rich = TdApi.RichMessage(arrayOf(
            TdApi.PageBlockTitle(TdApi.RichTextBold(TdApi.RichTextPlain("Title"))),
            TdApi.PageBlockParagraph(TdApi.RichTexts(arrayOf(TdApi.RichTextPlain("One "), TdApi.RichTextItalic(TdApi.RichTextPlain("two"))))),
        ), false, false)
        message.content = TdApi.MessageRichMessage(rich)
        val mapped = TdLibMessageMapper.map(message, null, "sender")
        assertEquals("Title\nOne two", mapped.text)
        assertEquals(true, mapped.richTextIncomplete)
        assertEquals("en", mapped.summaryLanguageCode)
        rich.isFull = true
        respond {
            assertTrue(it is TdApi.GetFullRichMessage || it is TdApi.TranslateMessageRichMessage)
            rich
        }
        assertFalse(service.getRichMessage(42, 77).incomplete)
        assertTrue(TelegramReadRequests.isSafeRead(calls.last()))
        assertEquals("rich_message", mapped.mediaType)
        val whole = service.translateMessage(42, 77, "fr", "neutral")
        assertEquals(mapped.text, whole.text)
        assertFalse(whole.incomplete)
        assertFalse(TelegramReadRequests.isSafeRead(calls.last()))
        // Telegram translates only the part it already holds, and marks the result full.
        message.content = TdApi.MessageRichMessage(TdApi.RichMessage(rich.blocks, false, false))
        assertTrue(service.translateMessage(42, 77, "fr", "neutral").incomplete)
    }

    private fun plain(text: String) = TdApi.RichTextPlain(text)
    private fun render(vararg blocks: TdApi.PageBlock) =
        RichMessageRenderer.render(TdApi.RichMessage(arrayOf(*blocks), false, true))

    @Test
    fun `rich text keeps the targets that its visible text hides`() {
        val result = render(TdApi.PageBlockParagraph(TdApi.RichTexts(arrayOf(
            plain("🙂 "),
            TdApi.RichTextUrl().apply { text = plain("docs"); url = "https://example.com/a" },
            plain(" "),
            TdApi.RichTextUrl().apply { text = plain("https://same.example"); url = "https://same.example" },
            plain(" "),
            TdApi.RichTextMentionName().apply { text = plain("Ann"); userId = 9007199254740993 },
            plain(" "),
            TdApi.RichTextDateTime().apply { text = plain("soon"); unixTime = 1800000000 },
        ))))
        assertFalse(result.incomplete)
        assertEquals(listOf(
            TextSpan(3, 4, "TextUrl", "https://example.com/a"),
            TextSpan(29, 3, "MentionName", "9007199254740993"),
            TextSpan(33, 4, "DateTime", "1800000000"),
        ), result.entities)
        val oversized = render(TdApi.PageBlockParagraph(
            TdApi.RichTextUrl().apply { text = plain("x"); url = "https://e.example/" + "a".repeat(5000) }))
        assertTrue(oversized.incomplete)
        assertTrue(oversized.entities.isEmpty())
    }

    @Test
    fun `mentions references and anchors keep a hidden target`() {
        val result = render(TdApi.PageBlockParagraph(TdApi.RichTexts(arrayOf(
            TdApi.RichTextMention().apply { text = plain("Ann"); username = "ann_dev" },
            plain(" "),
            TdApi.RichTextMention().apply { text = plain("@bob"); username = "bob" },
            plain(" "),
            TdApi.RichTextReferenceLink().apply { text = plain("[1]"); url = "https://example.com/#ref" },
            plain(" "),
            TdApi.RichTextAnchorLink().apply { text = plain("top"); url = "https://example.com/#top" },
        ))))
        assertEquals("Ann @bob [1] top", result.text)
        assertEquals(listOf(
            TextSpan(0, 3, "Mention", "@ann_dev"),
            TextSpan(9, 3, "TextUrl", "https://example.com/#ref"),
            TextSpan(13, 3, "TextUrl", "https://example.com/#top"),
        ), result.entities)
    }

    @Test
    fun `tables tolerate missing cells and add no blank line before the first row`() {
        fun cell(value: String) = TdApi.PageBlockTableCell().apply { text = plain(value); colspan = 1; rowspan = 1 }
        fun table(vararg rows: Array<TdApi.PageBlockTableCell?>?) = TdApi.PageBlockTable().apply {
            @Suppress("UNCHECKED_CAST")
            cells = arrayOf(*rows) as Array<Array<TdApi.PageBlockTableCell>>
        }
        val before = TdApi.PageBlockParagraph(plain("before\n"))
        assertEquals("before\na\nb", render(before, table(arrayOf(cell("a"), null), arrayOf(cell("b")))).text)
        assertEquals("before\na\n\nb", render(before, table(arrayOf(cell("a")), null, arrayOf(cell("b")))).text)
        assertEquals("a\n\nb", render(table(arrayOf(cell("a")), arrayOf(cell("")), arrayOf(cell("b")))).text)
    }

    @Test
    fun `nested blocks and their text share one depth limit`() {
        fun nested(levels: Int): TdApi.PageBlock {
            var text: TdApi.RichText = plain("deep")
            repeat(20) { val inner = text; text = TdApi.RichTextBold().apply { this.text = inner } }
            var block: TdApi.PageBlock = TdApi.PageBlockParagraph(text)
            repeat(levels) { val inner = block; block = TdApi.PageBlockBlockQuote().apply { blocks = arrayOf(inner) } }
            return block
        }
        assertEquals("deep", render(nested(5)).text)
        val tooDeep = render(nested(20))
        assertEquals("", tooDeep.text)
        assertTrue(tooDeep.incomplete)
    }

    @Test
    fun `table cells stay under their column when cells span rows and columns`() {
        fun cell(value: String, cols: Int = 1, rows: Int = 1) =
            TdApi.PageBlockTableCell().apply { text = plain(value); colspan = cols; rowspan = rows }
        val table = TdApi.PageBlockTable().apply {
            cells = arrayOf(
                arrayOf(cell("a", rows = 2), cell("b", cols = 2), cell("c")),
                arrayOf(cell("d"), cell("e"), cell("f")),
                arrayOf(cell("g"), cell("h")),
            )
        }
        assertEquals("a\tb\t\tc\n\td\te\tf\ng\th", render(table).text)
        // A short row does not carry the span of a column it never reached further down.
        table.cells = arrayOf(arrayOf(cell("a"), cell("b"), cell("c", rows = 2)), arrayOf(cell("x")),
            arrayOf(cell("d"), cell("e"), cell("f")))
        assertEquals("a\tb\tc\nx\nd\te\tf", render(table).text)
        table.cells = arrayOf(arrayOf(cell("a"), cell("b", rows = 4)), arrayOf(cell("c", cols = 2)), arrayOf(cell("d"), cell("e")))
        assertEquals("a\tb\nc\t\nd\t\te", render(table).text)
        table.cells = Array(120) { if (it == 0) arrayOf(cell("k", rows = 120), cell("0")) else arrayOf(cell("$it")) }
        assertTrue(render(table).text.endsWith("\n\t119"))
        table.cells = arrayOf(arrayOf(cell("a", cols = Int.MAX_VALUE, rows = Int.MAX_VALUE)), arrayOf(cell("b")))
        assertTrue(render(table).text.length <= 4096)
    }

    @Test
    fun `drafts include rich messages`() {
        respond {
            assertTrue(it is TdApi.GetChats)
            TdApi.Chats(1, longArrayOf(5))
        }
        chat.id = 5
        chat.title = "Chat"
        chat.draftMessage = TdApi.DraftMessage().apply {
            content = TdApi.DraftMessageContentRichMessage(
                TdApi.RichMessage(arrayOf(TdApi.PageBlockParagraph(plain("draft body"))), false, true))
        }
        assertEquals("draft body", service.getDrafts().single().text)
    }

    @Test
    fun `text quota errors explain whether the account or the service is the limit`() {
        fun code(message: String) = ToolError.from(TelegramApiException(400, message))
        for (message in listOf("SUMMARY_FLOOD_PREMIUM", "AICOMPOSE_FLOOD_PREMIUM")) {
            assertEquals("TELEGRAM_PREMIUM_REQUIRED", code(message).code, message)
        }
        for (message in listOf("TRANSLATE_REQ_QUOTA_EXCEEDED", "TRANSLATIONS_DISABLED")) {
            assertEquals("TEXT_PROCESSING_UNAVAILABLE", code(message).code, message)
            assertFalse(code(message).retryable, message)
        }
    }

    @Test
    fun `rich projections omit embeds and cap recursion and UTF16 text without splitting emoji`() {
        fun render(block: TdApi.PageBlock) =
            RichMessageRenderer.render(TdApi.RichMessage(arrayOf(block), false, true))
        val embedded = render(TdApi.PageBlockEmbedded().apply { html = "<script>secret</script>" })
        assertTrue(embedded.incomplete)
        assertEquals("", embedded.text)
        val long = render(TdApi.PageBlockParagraph(TdApi.RichTextPlain("a".repeat(4095) + "🙂")))
        assertTrue(long.incomplete)
        assertEquals(4095, long.text.length)
        val recursive = TdApi.RichTextBold()
        recursive.text = recursive
        assertTrue(render(TdApi.PageBlockParagraph(recursive)).incomplete)
    }
}

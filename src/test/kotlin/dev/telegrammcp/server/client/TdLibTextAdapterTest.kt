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
        assertEquals(mapped.text, service.translateMessage(42, 77, "fr", "neutral").text)
        assertFalse(TelegramReadRequests.isSafeRead(calls.last()))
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

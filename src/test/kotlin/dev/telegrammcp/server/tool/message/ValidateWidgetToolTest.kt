package dev.telegrammcp.server.tool.message

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.service.OperationGuardService
import dev.telegrammcp.server.tool.executeChecked
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.*

class ValidateWidgetToolTest {
    private fun validate(html: String, vararg extra: Pair<String, Any>) =
        WidgetValidator.validate(mapOf("html" to html, *extra))

    @Test
    fun `counts bytes including Cyrillic and emoji and checks independent state limits`() {
        val html = "<b>Я🙂</b>"
        val result = validate(html, "public_data" to "🙂".repeat(256), "chat_data" to "я".repeat(512))
        assertTrue(result.valid)
        assertEquals(13, result.htmlBytes)
        assertEquals(1024, result.publicDataBytes)
        assertEquals(1024, result.chatDataBytes)
        assertFalse(validate(html, "public_data" to "a".repeat(1025)).valid)
        assertFalse(validate(html, "chat_data" to "🙂".repeat(257)).valid)
        assertFalse(validate(html, "width" to -1).valid)
        assertTrue(validate(html, "width" to 0, "height" to 0).valid)
    }

    @Test
    fun `HTML size limit and zlib independently reject oversized content`() {
        val fits = "я".repeat(16384)
        assertTrue(validate(fits).valid)
        assertFalse(validate(fits + "a").valid)
        val html = Base64.getEncoder().encodeToString(Random(42).nextBytes(6000))
        val stream = ByteArrayOutputStream()
        val deflater = Deflater(9)
        try {
            DeflaterOutputStream(stream, deflater).use { it.write(html.toByteArray()) }
        } finally {
            deflater.end()
        }
        val result = validate(html)
        assertEquals(stream.size(), result.compressedBytes)
        assertTrue(stream.size() > 4096)
        assertFalse(result.valid)
    }

    @Test
    fun `no malformed Unicode or NUL and no retrieval or reflection of supplied markup`() {
        for (invalid in listOf("", "bad\u0000", "\uD800", "\uDC00")) assertFalse(validate(invalid).valid)
        assertFalse(validate("x", "chat_data" to "\u0000").valid)
        val html = "<script>fetch('https://example.invalid/private')</script>"
        assertTrue(validate(html).warnings.isNotEmpty())
        for (blocked in listOf("<script src=\"app.js\"></script>", "<img src='logo.png'>", "<script>new EventSource('/x')</script>",
            "<script>importScripts('a.js')</script>", "<script type=module>import * as T from 'https://e.example/t'</script>",
            "<script type=module>import './a.js'</script>", "<script type=module>export {a} from './a.js'</script>",
            "<script>const i=new Image();i.src='https://e.example/x.png'</script>",
            "<script>i.setAttribute('src', '/x.png')</script>", "<script>new window.WebSocket(u)</script>", "<style>a{background:url(x.png)}</style>")) {
            assertTrue(validate(blocked).warnings.isNotEmpty(), blocked)
        }
        for (allowed in listOf("<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>", "<script>//draw</script>",
            "<button onclick=\"TelegramWidget.openLink('https://example.com/a')\">x</button>", "<img src=\"data:image/png;base64,//8=\">")) {
            assertTrue(validate(allowed).warnings.isEmpty(), allowed)
        }
        assertTrue(validate("<script>i.src='data:image/png;base64,AA';if(i.src=='x')important='y'</script>").warnings.isEmpty())
        // Long repetitive input must not exhaust the stack of the pattern matcher.
        for (unit in listOf("a.", "import a ", "<a ", "export {")) assertTrue(validate("new " + unit.repeat(3500)).valid)
        org.junit.jupiter.api.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5)) {
            for (start in listOf("<a src=", "<a src", "<use href=", "url(", "i.src=", "import", "import a", "export", "new", "setAttribute(")) {
                assertTrue(validate(start + " ".repeat(32700)).valid, start)
            }
        }
        for (allowed in listOf("<p>This is important news from \"Telegram\"</p>", "<script>i.src='';j.src=`\${uri}`;k.src=u</script>",
            "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg><script>i.src=c.toDataURL()</script>")) {
            assertTrue(validate(allowed).warnings.isEmpty(), allowed)
        }
        for (blocked in listOf("<script>const u='https://e.example/x.png';i.src=u</script>",
            "<script>const X=window.WebSocket;new X(u)</script>")) assertTrue(validate(blocked).warnings.isNotEmpty(), blocked)
        val tool = ValidateWidgetTool(jacksonObjectMapper(), SimpleMeterRegistry(), mockk(relaxed = true))
        val result = tool.executeChecked(mockk(), mapOf("html" to html))
        assertFalse(result.isError)
        assertFalse(result.structuredContent().toString().contains("example.invalid"))
        assertFalse(OperationGuardService.annotationsFor("validate_widget").openWorldHint())
        assertTrue(tool.executeChecked(mockk(), mapOf("html" to 4)).isError)
        assertTrue(tool.executeChecked(mockk(), mapOf("html" to "x", "height" to 0.5)).isError)
    }
}

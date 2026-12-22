package dev.telegrammcp.server.tool.message

import com.fasterxml.jackson.databind.ObjectMapper
import dev.telegrammcp.server.model.WidgetValidation
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.tool.AccountAgnosticMcpToolHandler
import dev.telegrammcp.server.tool.ToolNumbers
import dev.telegrammcp.server.tool.ToolSupport
import dev.telegrammcp.server.util.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import io.modelcontextprotocol.server.McpSyncServerExchange
import org.springframework.stereotype.Component
import java.util.zip.Deflater

@Component
class ValidateWidgetTool(
    private val mapper: ObjectMapper,
    private val metrics: MeterRegistry,
    private val audit: AuditService,
) : AccountAgnosticMcpToolHandler {
    private val log = StructuredLogger.forClass<ValidateWidgetTool>()

    companion object {
        const val TOOL_NAME = "validate_widget"
        private val text = mapOf("type" to "string")
        private val dimension = mapOf("type" to "integer", "minimum" to 0, "description" to "0 selects automatic sizing")
    }

    override fun definition() = ToolSupport.definition(TOOL_NAME,
        "Check Telegram HTML widget byte limits locally without execution, network access or sending. " +
            "Does not guarantee client rendering or server acceptance.",
        mapOf("type" to "object", "required" to listOf("html"), "additionalProperties" to false,
            "properties" to mapOf(
                "html" to text, "public_data" to text, "chat_data" to text,
                "width" to dimension, "height" to dimension,
            )))

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>) =
        ToolSupport.execute(TOOL_NAME, arguments, mapper, metrics, log, "Widget validation failed", audit) {
            WidgetValidator.validate(arguments)
        }
}

/** Static checks only. Telegram performs the authoritative validation. */
internal object WidgetValidator {
    private val network = Regex("""(?i)\b(?:fetch\s*\(|XMLHttpRequest|WebSocket)|(?:https?:)?//[a-z0-9]""")

    fun validate(args: Map<String, Any>): WidgetValidation {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        fun field(name: String): String {
            val value = if (name == "html") args[name] else args.getOrDefault(name, "")
            require(value is String) { "$name must be a string" }
            if ('\u0000' in value) errors += "$name contains NUL"
            if (!Charsets.UTF_8.newEncoder().canEncode(value)) errors += "$name contains malformed Unicode"
            return value
        }

        val html = field("html")
        val publicData = field("public_data")
        val chatData = field("chat_data")
        val bytes = html.toByteArray(Charsets.UTF_8)
        val publicBytes = publicData.toByteArray(Charsets.UTF_8).size
        val chatBytes = chatData.toByteArray(Charsets.UTF_8).size
        if (bytes.size !in 1..32768) errors += "html must be 1 to 32768 UTF-8 bytes"
        if (publicBytes > 1024) errors += "public_data exceeds 1024 UTF-8 bytes"
        if (chatBytes > 1024) errors += "chat_data exceeds 1024 UTF-8 bytes"
        val compressed = if (bytes.size in 1..32768) compressedSize(bytes) else null
        if (compressed != null && compressed > 4096) errors += "Compressed html exceeds 4096 bytes"
        for (field in listOf("width", "height")) {
            if ((ToolNumbers.optionalInt(args, field) ?: 0) < 0) errors += "$field must be non-negative"
        }
        if (publicBytes > 0) warnings += "Public state can be shared. Keep private data out of public_data."
        if (network.containsMatchIn(html)) warnings += "Possible external resource or network call. Widgets run offline."
        return WidgetValidation(errors.isEmpty(), bytes.size, compressed, publicBytes, chatBytes, errors, warnings)
    }

    private fun compressedSize(input: ByteArray): Int {
        val compressor = Deflater(9, false)
        try {
            compressor.setInput(input)
            compressor.finish()
            val buffer = ByteArray(4096)
            while (!compressor.finished()) compressor.deflate(buffer)
            return compressor.bytesWritten.toInt()
        } finally {
            compressor.end()
        }
    }
}

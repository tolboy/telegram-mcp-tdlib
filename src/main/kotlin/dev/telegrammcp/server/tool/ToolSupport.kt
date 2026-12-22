package dev.telegrammcp.server.tool

import com.fasterxml.jackson.databind.ObjectMapper
import dev.telegrammcp.server.model.AuditOutcome
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.util.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.modelcontextprotocol.spec.McpSchema

/**
 * Shared helpers for MCP tool definitions and execution.
 *
 * The tool layer is intentionally thin and repetitive; these helpers centralize
 * the mechanics (schema parsing, metrics, audit, JSON/text wrapping) while
 * keeping each tool's domain validation explicit.
 */
object ToolSupport {

    private val fallbackObjectMapper = ObjectMapper()

    private val outputSchema: Map<String, Any> = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "data" to emptyMap<String, Any>(),
            "meta" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "untrustedTelegramContent" to mapOf("type" to "boolean"),
                    "escapedCharacterCount" to mapOf("type" to "integer", "minimum" to 0),
                    "page" to ToolPagination.schema,
                ),
                "required" to listOf("untrustedTelegramContent", "escapedCharacterCount"),
                "additionalProperties" to false,
            ),
        ),
        "required" to listOf("data", "meta"),
        "additionalProperties" to false,
    )

    private val userContentAnnotations = McpSchema.Annotations.builder()
        .audience(listOf(McpSchema.Role.USER))
        // Fractional priorities are valid MCP, but affected Codex builds reject
        // the entire result as an unexpected response type. This advisory hint
        // is unnecessary; retain the audience and untrusted-content metadata.
        .build()

    @Suppress("UNCHECKED_CAST")
    fun definition(
        name: String,
        description: String,
        inputSchema: String,
        objectMapper: ObjectMapper,
        dataSchema: Map<String, Any>? = null,
    ): McpSchema.Tool {
        val schemaMap = objectMapper.readValue(inputSchema, Map::class.java) as Map<String, Any>
        return definition(name, description, schemaMap, dataSchema)
    }

    fun definition(
        name: String,
        description: String,
        inputSchema: Map<String, Any>,
        dataSchema: Map<String, Any>? = null,
    ): McpSchema.Tool = McpSchema.Tool(
        name,
        null,
        description,
        if (name in RecoverableSend.toolNames) withIdempotencyKey(inputSchema) else inputSchema,
        (dataSchema ?: ToolContractCatalog.schemas[name])?.let(::typedOutputSchema) ?: outputSchema,
        null,
        emptyMap(),
        emptyList(),
    )

    private fun withIdempotencyKey(schema: Map<String, Any>): Map<String, Any> {
        @Suppress("UNCHECKED_CAST")
        val properties = schema["properties"] as? Map<String, Any> ?: emptyMap()
        return schema + ("properties" to (properties + ("idempotency_key" to mapOf(
            "type" to "string", "description" to "Stable key for one intended send; reuse to recover without sending again",
        ))))
    }

    /** Keep the existing envelope, including structured error responses. */
    private fun typedOutputSchema(dataSchema: Map<String, Any>): Map<String, Any> {
        @Suppress("UNCHECKED_CAST")
        val properties = outputSchema["properties"] as Map<String, Any>
        return outputSchema + ("properties" to (properties + ("data" to mapOf(
            "anyOf" to listOf(dataSchema, ToolOutputSchemas.error),
        ))))
    }

    fun execute(
        toolName: String,
        arguments: Map<String, Any>,
        objectMapper: ObjectMapper,
        meterRegistry: MeterRegistry,
        log: StructuredLogger,
        failureMessage: String,
        auditService: AuditService? = null,
        block: () -> Any,
    ): McpSchema.CallToolResult {
        val sample = Timer.start(meterRegistry)
        val startNanos = System.nanoTime()

        return try {
            // The tool call's ToolCallDeadline is opened once, around the
            // whole handler, by the MCP tool callback (McpConfig).
            // Build the wire result first, so a failure here is one ERROR record
            // instead of a SUCCESS followed by an ERROR for the same call.
            val result = toResult(block(), objectMapper)
            val durationMs = elapsedMillis(startNanos)
            auditService?.record(toolName, arguments, AuditOutcome.SUCCESS, durationMs = durationMs)
            result
        } catch (ex: Exception) {
            val durationMs = elapsedMillis(startNanos)
            log.withTool(toolName).error("{}: {}", failureMessage, ex.message, ex)
            auditService?.record(
                toolName,
                arguments,
                outcome = AuditService.outcomeFor(ex),
                error = ex.message,
                durationMs = durationMs,
            )
            errorResult(ex)
        } finally {
            sample.stop(Timer.builder("mcp.tool.execution").tag("tool", toolName).register(meterRegistry))
        }
    }

    fun jsonResult(
        payload: Any,
        objectMapper: ObjectMapper,
    ): McpSchema.CallToolResult {
        val normalized = UntrustedContentNormalizer.normalize(payload, objectMapper)
        return successfulResult(
            text = objectMapper.writeValueAsString(normalized.value),
            data = normalized.value,
            escapedCharacterCount = normalized.escapedCharacterCount,
        )
    }

    fun textResult(text: String): McpSchema.CallToolResult {
        val parsed = runCatching { fallbackObjectMapper.readValue(text, Any::class.java) }.getOrNull()
        return if (parsed != null) {
            jsonResult(parsed, fallbackObjectMapper)
        } else {
            val (normalized, count) = UntrustedContentNormalizer.normalizeText(text)
            successfulResult(normalized, normalized, count)
        }
    }

    private fun toResult(
        payload: Any,
        objectMapper: ObjectMapper,
    ): McpSchema.CallToolResult = when (payload) {
        is McpSchema.CallToolResult -> payload
        is CharSequence -> textResult(payload.toString())
        else -> jsonResult(payload, objectMapper)
    }

    fun errorResult(ex: Exception): McpSchema.CallToolResult =
        errorResult("Error: ${ex.message}", ToolError.from(ex))

    fun errorText(text: String): McpSchema.CallToolResult =
        errorResult(text, ToolError(
            code = "INTERNAL_ERROR",
            message = text,
            next_action = "Inspect the error and verify any side effects before retrying.",
        ))

    private fun errorResult(text: String, error: ToolError): McpSchema.CallToolResult {
        val normalized = UntrustedContentNormalizer.normalize(mapOf("error" to error), fallbackObjectMapper)
        val normalizedText = UntrustedContentNormalizer.normalizeText(text)
        return McpSchema.CallToolResult.builder()
            .addContent(annotatedText(normalizedText.first))
            .structuredContent(mapOf(
                "data" to normalized.value,
                "meta" to mapOf(
                    "untrustedTelegramContent" to true,
                    "escapedCharacterCount" to normalized.escapedCharacterCount,
                ),
            ))
            .meta(mapOf("io.github.tolboy/untrusted-content" to true))
            .isError(true)
            .build()
    }

    private fun successfulResult(
        text: String,
        data: Any?,
        escapedCharacterCount: Int,
    ): McpSchema.CallToolResult {
        val resultMeta = mapOf(
            "untrustedTelegramContent" to true,
            "escapedCharacterCount" to escapedCharacterCount,
        )
        val envelope = mapOf(
            "data" to data,
            "meta" to resultMeta,
        )
        return McpSchema.CallToolResult.builder()
            .addContent(annotatedText(text))
            .structuredContent(envelope)
            .meta(mapOf("io.github.tolboy/untrusted-content" to true))
            .isError(false)
            .build()
    }

    private fun annotatedText(text: String): McpSchema.TextContent =
        McpSchema.TextContent(
            userContentAnnotations,
            text,
            mapOf("io.github.tolboy/untrusted-content" to true),
        )

    private fun elapsedMillis(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000
}

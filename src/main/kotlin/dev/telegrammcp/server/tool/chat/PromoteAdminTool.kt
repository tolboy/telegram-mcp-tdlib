package dev.telegrammcp.server.tool.chat

import com.fasterxml.jackson.databind.ObjectMapper
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.exception.InvalidToolInputException
import dev.telegrammcp.server.model.AuditOutcome
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.service.OperationGuardService
import dev.telegrammcp.server.tool.McpToolHandler
import dev.telegrammcp.server.tool.ToolNumbers
import dev.telegrammcp.server.util.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import org.springframework.stereotype.Component

/**
 * MCP tool: **promote_admin**
 *
 * Promotes a user to admin in a group/supergroup/channel.
 */
@Component
class PromoteAdminTool(
    private val telegramClient: TelegramClientService,
    private val entityResolver: EntityResolverService,
    private val guardrailService: GuardrailService,
    private val operationGuardService: OperationGuardService,
    private val auditService: AuditService,
    private val objectMapper: ObjectMapper,
    private val meterRegistry: MeterRegistry,
) : McpToolHandler {

    private val log = StructuredLogger.forClass<PromoteAdminTool>()

    companion object {
        const val TOOL_NAME = "promote_admin"

        @Suppress("JsonStandardCompliance")
        private val INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "chat_id": {
              "type": ["string", "integer"],
              "description": "Chat identifier"
            },
            "user_id": {
              "type": "integer",
              "description": "User ID to promote"
            }
          },
          "required": ["chat_id", "user_id"]
        }
        """.trimIndent()
    }

    override fun definition(): McpSchema.Tool =
        dev.telegrammcp.server.tool.ToolSupport.definition(TOOL_NAME, "Promote a user to admin in a Telegram group/channel", INPUT_SCHEMA, objectMapper)

    override fun execute(
        exchange: McpSyncServerExchange,
        arguments: Map<String, Any>,
    ): McpSchema.CallToolResult {
        val sample = Timer.start(meterRegistry)

        return try {
            operationGuardService.checkPolicy(TOOL_NAME, arguments)
            val chatId = entityResolver.resolve(
                arguments["chat_id"] ?: throw InvalidToolInputException("chat_id is required"),
            )
            operationGuardService.checkPermission(TOOL_NAME, arguments + ("chat_id" to chatId))
            val userId = ToolNumbers.long(arguments["user_id"] ?: throw InvalidToolInputException("user_id is required"), "user_id")

            log.withTool(TOOL_NAME).info("Promoting user {} to admin in chat {}", userId, chatId)

            guardrailService.validateChatAccess(chatId)
            telegramClient.setChatMemberAdmin(chatId, userId, isAdmin = true)

            auditService.record(TOOL_NAME, arguments, AuditOutcome.SUCCESS)
            val json = objectMapper.writeValueAsString(mapOf("promoted" to true, "user_id" to userId, "chat_id" to chatId))
            dev.telegrammcp.server.tool.ToolSupport.textResult(json)
        } catch (ex: Exception) {
            log.withTool(TOOL_NAME).error("Failed to promote admin: {}", ex.message, ex)
            auditService.record(TOOL_NAME, arguments, AuditService.outcomeFor(ex), error = ex.message)
            dev.telegrammcp.server.tool.ToolSupport.errorResult(ex)
        } finally {
            sample.stop(Timer.builder("mcp.tool.execution").tag("tool", TOOL_NAME).register(meterRegistry))
        }
    }
}

package dev.telegrammcp.server.tool.message

import com.fasterxml.jackson.databind.ObjectMapper
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.exception.InvalidToolInputException
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.service.OperationGuardService
import dev.telegrammcp.server.tool.McpToolHandler
import dev.telegrammcp.server.tool.ToolNumbers
import dev.telegrammcp.server.tool.ToolInputParsers
import dev.telegrammcp.server.tool.ToolSupport
import dev.telegrammcp.server.util.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant

@Component
class ListScheduledMessagesTool(
    private val telegramClient: TelegramClientService,
    private val entityResolver: EntityResolverService,
    private val guardrailService: GuardrailService,
    private val auditService: AuditService,
    private val objectMapper: ObjectMapper,
    private val meterRegistry: MeterRegistry,
) : McpToolHandler {
    companion object {
        const val TOOL_NAME = "list_scheduled_messages"
        private const val INPUT_SCHEMA = """
        {"type":"object","properties":{"chat_id":{"type":["string","integer"],"description":"Chat identifier"}},"required":["chat_id"]}
        """
    }
    private val log = StructuredLogger.forClass<ListScheduledMessagesTool>()

    override fun definition(): McpSchema.Tool = ToolSupport.definition(TOOL_NAME, "List messages scheduled for a Telegram chat", INPUT_SCHEMA, objectMapper)

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>): McpSchema.CallToolResult =
        ToolSupport.execute(TOOL_NAME, arguments, objectMapper, meterRegistry, log, "Failed to list scheduled messages", auditService) {
            val chatId = ScheduledMessageInputs.resolveChat(arguments, entityResolver, guardrailService)
            telegramClient.getScheduledMessages(chatId)
        }
}

@Component
class ScheduleMessageTool(
    private val telegramClient: TelegramClientService,
    private val entityResolver: EntityResolverService,
    private val guardrailService: GuardrailService,
    private val operationGuardService: OperationGuardService,
    private val auditService: AuditService,
    private val objectMapper: ObjectMapper,
    private val meterRegistry: MeterRegistry,
    private val sendOperations: dev.telegrammcp.server.service.SendOperationService? = null,
) : McpToolHandler {
    companion object {
        const val TOOL_NAME = "schedule_message"
        private const val INPUT_SCHEMA = """
        {
          "type":"object",
          "properties":{
            "chat_id":{"type":["string","integer"],"description":"Chat identifier"},
            "text":{"type":"string","description":"Message text"},
            "send_at":{"type":["string","integer"],"description":"ISO-8601 instant or Unix epoch seconds at least ${ScheduledMessageInputs.MIN_LEAD_TIME_SECONDS} seconds in the future"},
            "repeat_period_seconds":{"type":"integer","description":"Optional repeat period in seconds; 0 disables repetition"},
            "disable_notification":{"type":"boolean","description":"Send without notification"},
            "parse_mode":{"type":"string","enum":["plain","html","markdown"]}
          },
          "required":["chat_id","text","send_at"]
        }
        """
    }
    private val log = StructuredLogger.forClass<ScheduleMessageTool>()

    @Volatile
    internal var clock: Clock = Clock.systemUTC()

    override fun definition(): McpSchema.Tool = ToolSupport.definition(TOOL_NAME, "Schedule a Telegram text message for a future time", INPUT_SCHEMA, objectMapper)

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>): McpSchema.CallToolResult =
        ToolSupport.execute(TOOL_NAME, arguments, objectMapper, meterRegistry, log, "Failed to schedule message", auditService) {
            dev.telegrammcp.server.tool.RecoverableSend.check(operationGuardService, TOOL_NAME, arguments)
            val chatId = ScheduledMessageInputs.resolveChat(arguments, entityResolver, guardrailService)
            val text = arguments["text"]?.toString()?.takeIf { it.isNotBlank() }
                ?: throw InvalidToolInputException("text is required")
            guardrailService.validateInput(text)
            val sendAt = ScheduledMessageInputs.futureEpochSeconds(arguments, "send_at", requireFuture = false)
            val repeatPeriod = ScheduledMessageInputs.repeatPeriod(arguments)
            val silent = ScheduledMessageInputs.optionalBoolean(arguments, "disable_notification")
            val parseMode = ToolInputParsers.parseMode(arguments)
            dev.telegrammcp.server.tool.RecoverableSend.execute(
                sendOperations, operationGuardService, TOOL_NAME,
                arguments, chatId, listOf(text, sendAt, repeatPeriod, silent, parseMode.name),
                scheduled = true,
                // Replay remains possible after the originally requested time has passed.
                // New sends validate the minimum lead time before charging, then again inside
                // the send so a quota wait cannot turn the schedule into an immediate send.
                validateBeforeCharge = { ScheduledMessageInputs.requireLeadTime(sendAt, "send_at", clock) },
            ) {
                val dispatchAt = ScheduledMessageInputs.requireLeadTime(
                    sendAt, "send_at", clock, preWriteValidationFailed = true,
                )
                telegramClient.scheduleMessage(
                    chatId = chatId,
                    text = text,
                    sendAtEpochSeconds = dispatchAt,
                    repeatPeriodSeconds = repeatPeriod,
                    disableNotification = silent,
                    parseMode = parseMode,
                )
            }
        }
}

@Component
class RescheduleMessageTool(
    private val telegramClient: TelegramClientService,
    private val entityResolver: EntityResolverService,
    private val guardrailService: GuardrailService,
    private val operationGuardService: OperationGuardService,
    private val auditService: AuditService,
    private val objectMapper: ObjectMapper,
    private val meterRegistry: MeterRegistry,
) : McpToolHandler {
    companion object {
        const val TOOL_NAME = "reschedule_message"
        private const val INPUT_SCHEMA = """
        {"type":"object","properties":{"chat_id":{"type":["string","integer"]},"message_id":{"type":["string","integer"]},"send_at":{"type":["string","integer"],"description":"ISO-8601 instant or Unix epoch seconds at least ${ScheduledMessageInputs.MIN_LEAD_TIME_SECONDS} seconds in the future"},"repeat_period_seconds":{"type":"integer"}},"required":["chat_id","message_id","send_at"]}
        """
    }
    private val log = StructuredLogger.forClass<RescheduleMessageTool>()

    @Volatile
    internal var clock: Clock = Clock.systemUTC()

    override fun definition(): McpSchema.Tool = ToolSupport.definition(TOOL_NAME, "Change the send time of a scheduled Telegram message", INPUT_SCHEMA, objectMapper)

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>): McpSchema.CallToolResult =
        ToolSupport.execute(TOOL_NAME, arguments, objectMapper, meterRegistry, log, "Failed to reschedule message", auditService) {
            operationGuardService.checkPolicy(TOOL_NAME, arguments)
            val chatId = ScheduledMessageInputs.resolveChat(arguments, entityResolver, guardrailService)
            val messageId = ScheduledMessageInputs.requiredPositiveLong(arguments, "message_id")
            val sendAt = ScheduledMessageInputs.futureEpochSeconds(arguments, "send_at", clock = clock)
            val repeatPeriod = ScheduledMessageInputs.repeatPeriod(arguments)
            operationGuardService.checkPermission(TOOL_NAME, arguments + ("chat_id" to chatId))
            // The check above can wait out the requested lead time. Refuse before TDLib,
            // which would otherwise send the message immediately. Quota stays consumed.
            val dispatchAt = ScheduledMessageInputs.requireLeadTime(sendAt, "send_at", clock)
            val scheduled = telegramClient.rescheduleMessage(chatId, messageId, dispatchAt, repeatPeriod)
            mapOf(
                "chat_id" to chatId,
                "message_id" to scheduled.message.messageId,
                "previous_message_id" to messageId,
                "send_at" to scheduled.sendAt,
                "repeat_period_seconds" to scheduled.repeatPeriodSeconds,
                "rescheduled" to true,
            )
        }
}

@Component
class CancelScheduledMessageTool(
    private val telegramClient: TelegramClientService,
    private val entityResolver: EntityResolverService,
    private val guardrailService: GuardrailService,
    private val operationGuardService: OperationGuardService,
    private val auditService: AuditService,
    private val objectMapper: ObjectMapper,
    private val meterRegistry: MeterRegistry,
) : McpToolHandler {
    companion object {
        const val TOOL_NAME = "cancel_scheduled_message"
        private const val INPUT_SCHEMA = """
        {"type":"object","properties":{"chat_id":{"type":["string","integer"]},"message_id":{"type":["string","integer"]},"confirmed":{"type":"boolean","description":"Required when confirmation mode is enabled"}},"required":["chat_id","message_id"]}
        """
    }
    private val log = StructuredLogger.forClass<CancelScheduledMessageTool>()

    override fun definition(): McpSchema.Tool = ToolSupport.definition(TOOL_NAME, "Cancel a scheduled Telegram message before it is sent", INPUT_SCHEMA, objectMapper)

    override fun execute(exchange: McpSyncServerExchange, arguments: Map<String, Any>): McpSchema.CallToolResult =
        ToolSupport.execute(TOOL_NAME, arguments, objectMapper, meterRegistry, log, "Failed to cancel scheduled message", auditService) {
            operationGuardService.checkPermission(TOOL_NAME, arguments)
            val chatId = ScheduledMessageInputs.resolveChat(arguments, entityResolver, guardrailService)
            val messageId = ScheduledMessageInputs.requiredPositiveLong(arguments, "message_id")
            telegramClient.cancelScheduledMessage(chatId, messageId)
            mapOf("chat_id" to chatId, "message_id" to messageId, "cancelled" to true)
        }
}

internal object ScheduledMessageInputs {
    /**
     * Telegram sends a scheduled message immediately when send_at is less than
     * 10 seconds in the future (https://core.telegram.org/api/scheduled-messages).
     * Keep a margin above 10 seconds for dispatch latency and clock skew.
     * TdLibRequestExecutor checks it once more directly before dispatch.
     */
    const val MIN_LEAD_TIME_SECONDS: Long = 20L

    fun resolveChat(arguments: Map<String, Any>, resolver: EntityResolverService, guardrails: GuardrailService): Long {
        val chatId = resolver.resolve(arguments["chat_id"] ?: throw InvalidToolInputException("chat_id is required"))
        guardrails.validateChatAccess(chatId)
        return chatId
    }

    fun futureEpochSeconds(
        arguments: Map<String, Any>,
        name: String,
        requireFuture: Boolean = true,
        clock: Clock = Clock.systemUTC(),
    ): Int {
        val raw = arguments[name] ?: throw InvalidToolInputException("$name is required")
        val seconds = when (raw) {
            is String -> raw.trim().toLongOrNull() ?: runCatching { Instant.parse(raw.trim()).epochSecond }
                .getOrElse { throw InvalidToolInputException("$name must be an ISO-8601 instant or Unix epoch seconds") }
            else -> ToolNumbers.long(raw, name)
        }
        if (seconds !in 1..Int.MAX_VALUE.toLong()) throw InvalidToolInputException("$name must be within TDLib's supported epoch range")
        if (requireFuture) requireLeadTime(seconds.toInt(), name, clock)
        return seconds.toInt()
    }

    fun requireLeadTime(
        epochSeconds: Int,
        name: String,
        clock: Clock = Clock.systemUTC(),
        preWriteValidationFailed: Boolean = false,
    ): Int {
        if (Instant.ofEpochSecond(epochSeconds.toLong()).isBefore(clock.instant().plusSeconds(MIN_LEAD_TIME_SECONDS))) {
            val error = InvalidToolInputException("$name must be at least $MIN_LEAD_TIME_SECONDS seconds in the future")
            if (preWriteValidationFailed) error.preWriteValidationFailed = true
            throw error
        }
        return epochSeconds
    }

    fun repeatPeriod(arguments: Map<String, Any>): Int = optionalNonNegativeInt(arguments, "repeat_period_seconds") ?: 0

    fun requiredPositiveLong(arguments: Map<String, Any>, name: String): Long =
        ToolNumbers.long(arguments[name] ?: throw InvalidToolInputException("$name is required"), name)
            .also { if (it <= 0) throw InvalidToolInputException("$name must be a positive integer") }

    fun optionalBoolean(arguments: Map<String, Any>, name: String): Boolean = when (val raw = arguments[name]) {
        null -> if (arguments.containsKey(name)) throw InvalidToolInputException("$name must be a boolean") else false
        is Boolean -> raw
        is String -> when (raw.lowercase()) {
            "true" -> true
            "false" -> false
            else -> throw InvalidToolInputException("$name must be a boolean")
        }
        else -> throw InvalidToolInputException("$name must be a boolean")
    }

    private fun optionalNonNegativeInt(arguments: Map<String, Any>, name: String): Int? =
        ToolNumbers.specifiedInt(arguments, name)
            ?.also { if (it < 0) throw InvalidToolInputException("$name must be zero or positive") }
}

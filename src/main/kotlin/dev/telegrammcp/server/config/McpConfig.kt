package dev.telegrammcp.server.config

import dev.telegrammcp.server.client.TelegramAccountContext
import dev.telegrammcp.server.client.TelegramAccountRegistry
import dev.telegrammcp.server.client.McpCallCancellation
import dev.telegrammcp.server.client.ToolCallDeadline
import dev.telegrammcp.server.exception.ReadOnlyModeException
import dev.telegrammcp.server.model.AuditOutcome
import dev.telegrammcp.server.security.AccountAccessPolicy
import dev.telegrammcp.server.security.McpRequestIdentity
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.ClientConcurrencyGate
import dev.telegrammcp.server.service.DestructiveApprovalService
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.service.OperationGuardService
import dev.telegrammcp.server.service.ToolSurfacePolicy
import dev.telegrammcp.server.tool.AccountAgnosticMcpToolHandler
import dev.telegrammcp.server.tool.McpProgress
import dev.telegrammcp.server.tool.McpToolHandler
import dev.telegrammcp.server.tool.ToolSupport
import dev.telegrammcp.server.tool.ToolPagination
import dev.telegrammcp.server.tool.message.PressInlineButtonTool
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Registers all [McpToolHandler] beans as MCP sync tools.
 *
 * Each handler provides its own [McpSchema.Tool] definition and an execution
 * function. This configuration bridges the Spring component model with the
 * MCP server auto-configuration from Spring AI.
 */
@Configuration
class McpConfig {

    private val log = LoggerFactory.getLogger(McpConfig::class.java)

    /**
     * Auto-discovers every [McpToolHandler] in the context, converts each one
     * into a [SyncToolSpecification], and returns them as a list so the Spring
     * AI MCP auto-configuration can register them with the server.
     */
    @Bean
    fun syncToolSpecifications(
        handlers: List<McpToolHandler>,
        registry: TelegramAccountRegistry,
        accountContext: TelegramAccountContext,
        accountAccessPolicy: AccountAccessPolicy,
        serverMode: ServerModeProperties,
        toolSurfacePolicy: ToolSurfacePolicy,
        auditService: AuditService,
        approvalService: DestructiveApprovalService,
        permissions: dev.telegrammcp.server.security.AccessPermissionService? = null,
        clientConcurrencyGate: ClientConcurrencyGate = ClientConcurrencyGate(8),
        guardrails: GuardrailService? = null,
    ): List<SyncToolSpecification> {
        val definitions = handlers.map { handler -> handler to handler.definition() }
        val duplicateNames = definitions
            .groupingBy { (_, tool) -> tool.name() }
            .eachCount()
            .filterValues { count -> count > 1 }
            .keys
        require(duplicateNames.isEmpty()) {
            "Duplicate MCP tool names: ${duplicateNames.sorted().joinToString()}"
        }
        toolSurfacePolicy.validateConfiguredNames(definitions.map { (_, tool) -> tool.name() })

        val visibleDefinitions = definitions.filter { (_, tool) ->
            toolSurfacePolicy.isVisible(tool.name(), serverMode.readOnly, serverMode.readOnlyAllowDownloads)
        }
        val hiddenCount = definitions.size - visibleDefinitions.size

        val riskPolicy = OperationGuardService.RiskPolicy(serverMode.confirmation)
        return visibleDefinitions.map { (handler, definition) ->
            val tool = withBehaviorAnnotations(
                withAccountSelector(definition, handler is AccountAgnosticMcpToolHandler, registry),
                riskPolicy,
            )
            log.info("Registering MCP tool: {} — {}", tool.name(), tool.description())
            val declaredArguments = (tool.inputSchema()["properties"] as? Map<*, *>).orEmpty()
            SyncToolSpecification(tool) { exchange, request ->
                val arguments = request.arguments() ?: emptyMap()
                withToolCall(exchange, request, tool, clientConcurrencyGate, guardrails) {
                    // Once per session, and on any tool: an operator should learn
                    // that approval cannot be requested before a destructive call
                    // fails, not from the failure itself.
                    approvalService.warnIfClientCannotApprove(exchange)
                    when {
                        // Defense in depth: read-only mode already hides write
                        // tools at registration, but a client may replay a cached
                        // tool list. Execution must fail closed regardless.
                        OperationGuardService.blockedByReadOnly(tool.name(), serverMode.readOnly, serverMode.readOnlyAllowDownloads) ->
                            auditService.executeWithFallbackAudit(
                                toolName = tool.name(),
                                arguments = arguments,
                                errorOutcome = AuditOutcome.BLOCKED_READONLY,
                            ) {
                                ToolSupport.errorResult(ReadOnlyModeException(tool.name()))
                            }

                        handler is AccountAgnosticMcpToolHandler ->
                            auditService.executeWithFallbackAudit(tool.name(), arguments) {
                                permissions?.requireAccountFreeTool(tool.name(), accountAccessPolicy.visibleAccounts().toSet())
                                approvalService.requireApproval(exchange, tool.name(), arguments, declaredArguments)
                                handler.execute(exchange, arguments)
                            }

                        else -> {
                            val routedArguments = arguments - AccountAccessPolicy.ACCOUNT_ARGUMENT
                            val selectionStarted = System.nanoTime()
                            val account = try {
                                accountAccessPolicy.selectAccount(arguments)
                            } catch (error: Exception) {
                                auditService.record(
                                    toolName = tool.name(),
                                    arguments = routedArguments,
                                    outcome = AuditService.outcomeFor(error),
                                    error = error.message,
                                    durationMs = (System.nanoTime() - selectionStarted) / 1_000_000,
                                    accountOverride = requestedKnownAccount(arguments, registry),
                                )
                                throw error
                            }
                            accountContext.withAccount(account) {
                                auditService.executeWithFallbackAudit(tool.name(), routedArguments) {
                                    // Approval sees the account selector; handlers
                                    // and audit receive only routed arguments.
                                    val invoke = {
                                        // Some tools serve durable state without touching the TDLib proxy.
                                        val verification = registry.expectedAccountGate(account)
                                        verification?.awaitReady()
                                        val approve = { button: DestructiveApprovalService.InlineButtonTarget? ->
                                            approvalService.requireApproval(exchange, tool.name(), arguments, declaredArguments, button)
                                            verification?.awaitReady()
                                            Unit
                                        }
                                        if (handler is PressInlineButtonTool) {
                                            handler.executeWithApproval(routedArguments, approve)
                                        } else {
                                            approve(null)
                                            handler.execute(exchange, routedArguments)
                                        }
                                    }
                                    if (permissions == null) invoke() else permissions.withPermission(tool.name(), account, invoke)
                                }
                            }
                        }
                    }
                }
            }
        }.also {
            if (!serverMode.readOnly && toolSurfacePolicy.profile == McpToolProfile.ALL) {
                log.warn(
                    "FULL WRITE SURFACE ENABLED: MCP_TOOL_PROFILE=all with MCP_READ_ONLY=false exposes every registered Telegram operation",
                )
            }
            if (approvalService.isEnabled()) {
                log.info(
                    "{} operations require human approval ({} mode): {}",
                    when (riskPolicy.scope) {
                        ServerModeProperties.ApprovalScope.DESTRUCTIVE -> "Destructive"
                        ServerModeProperties.ApprovalScope.HIGH_RISK -> "Destructive and high-risk"
                        ServerModeProperties.ApprovalScope.ALL_WRITES -> "All write"
                    },
                    serverMode.confirmation.approval.name.lowercase(),
                    approvalService.describeApprovalRoute(),
                )
            }
            log.info(
                "Registered {} MCP tool(s) for {} profile; hid {} tool(s) by surface policy",
                it.size,
                toolSurfacePolicy.profile.name.lowercase(),
                hiddenCount,
            )
        }
    }

    @Bean
    fun clientConcurrencyGate(properties: McpSecurityProperties): ClientConcurrencyGate =
        ClientConcurrencyGate(properties.maxConcurrentCallsPerClient)

    /** Every handler shares this lifecycle, including tools outside ToolSupport.execute. */
    private fun withToolCall(
        exchange: McpSyncServerExchange,
        request: McpSchema.CallToolRequest,
        tool: McpSchema.Tool,
        gate: ClientConcurrencyGate,
        guardrails: GuardrailService?,
        action: () -> McpSchema.CallToolResult,
    ): McpSchema.CallToolResult = McpRequestIdentity.withIdentity(exchange) {
        val progressToken = McpProgress.token(request.meta())
        McpProgress.report(exchange, progressToken, 0.0, "${tool.name()} started")
        try {
            gate.run {
                McpCallCancellation.listen {
                val mutationScope = guardrails?.mutationScope(tool.name())
                try {
                    // Approval waits explicitly suspend this deadline.
                    val result = ToolCallDeadline.run {
                        try { action() } catch (error: Exception) { ToolSupport.errorResult(error) }
                    }
                    ToolPagination.decorate(tool, result)
                } finally {
                    mutationScope?.close()
                }
                }
            }
        } catch (error: Exception) {
            ToolSupport.errorResult(error)
        } finally {
            McpProgress.report(exchange, progressToken, 1.0, "${tool.name()} finished")
        }
    }

    private fun requestedKnownAccount(
        arguments: Map<String, Any>,
        registry: TelegramAccountRegistry,
    ): String? = arguments[AccountAccessPolicy.ACCOUNT_ARGUMENT]
        ?.toString()
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.let { requested ->
            runCatching { TelegramAccountRegistry.normalizeLabel(requested) }
                .getOrNull()
                ?.takeIf(registry::has)
        }

    private fun withBehaviorAnnotations(
        tool: McpSchema.Tool,
        riskPolicy: OperationGuardService.RiskPolicy,
    ): McpSchema.Tool = McpSchema.Tool(
        tool.name(),
        tool.title(),
        tool.description(),
        withConfirmedArgument(tool, riskPolicy),
        tool.outputSchema(),
        OperationGuardService.annotationsFor(tool.name(), riskPolicy),
        tool.meta(),
        tool.icons(),
    )

    /**
     * A tool added through `destructive-tools` must be able to receive the
     * `confirmed` acknowledgement it now requires; otherwise strict clients
     * drop the unknown argument and the tool can never run.
     */
    private fun withConfirmedArgument(
        tool: McpSchema.Tool,
        riskPolicy: OperationGuardService.RiskPolicy,
    ): Map<String, Any> {
        val schema = tool.inputSchema()
        if (tool.name() !in riskPolicy.destructiveTools) return schema
        @Suppress("UNCHECKED_CAST")
        val properties = (schema["properties"] as? Map<String, Any>).orEmpty()
        if (CONFIRMED_ARGUMENT in properties) return schema
        return schema + (
            "properties" to properties + (
                CONFIRMED_ARGUMENT to mapOf(
                    "type" to "boolean",
                    "description" to "Set to true to confirm this destructive operation",
                )
            )
        )
    }

    private companion object {
        private const val CONFIRMED_ARGUMENT = "confirmed"
    }

    private fun withAccountSelector(
        tool: McpSchema.Tool,
        accountAgnostic: Boolean,
        registry: TelegramAccountRegistry,
    ): McpSchema.Tool {
        if (accountAgnostic) return tool

        val schema = tool.inputSchema().toMutableMap()
        @Suppress("UNCHECKED_CAST")
        val properties = (schema["properties"] as? Map<String, Any>).orEmpty().toMutableMap()
        properties.putIfAbsent(
            AccountAccessPolicy.ACCOUNT_ARGUMENT,
            mapOf(
                "type" to "string",
                "enum" to registry.labels(),
                "description" to AccountAccessPolicy.ACCOUNT_DESCRIPTION,
            ),
        )
        schema["properties"] = properties

        @Suppress("UNCHECKED_CAST")
        val required = (schema["required"] as? List<String>).orEmpty().toMutableList()
        if (registry.isMultiAccount() && AccountAccessPolicy.ACCOUNT_ARGUMENT !in required) {
            required += AccountAccessPolicy.ACCOUNT_ARGUMENT
        }
        schema["required"] = required

        return McpSchema.Tool(
            tool.name(),
            tool.title(),
            tool.description(),
            schema,
            tool.outputSchema(),
            tool.annotations(),
            tool.meta(),
            tool.icons(),
        )
    }
}

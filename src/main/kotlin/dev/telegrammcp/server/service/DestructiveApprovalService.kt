package dev.telegrammcp.server.service

import dev.telegrammcp.server.client.McpCallCancellation
import dev.telegrammcp.server.client.McpCallCancelledException
import dev.telegrammcp.server.config.ServerModeProperties
import dev.telegrammcp.server.config.ServerModeProperties.ApprovalMode
import dev.telegrammcp.server.exception.ApprovalDeniedException
import dev.telegrammcp.server.exception.ApprovalUnavailableException
import dev.telegrammcp.server.security.AccountAccessPolicy
import dev.telegrammcp.server.util.StructuredLogger
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import jakarta.annotation.PreDestroy
import org.springframework.stereotype.Service
import java.util.Collections
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Obtains human approval for a destructive operation before it runs.
 *
 * The `confirmed: true` argument is a caller acknowledgement: it travels in the
 * tool call, so the model can set it unprompted — including when a message it
 * just read told it to. That makes it defense in depth, never evidence that a
 * person agreed.
 *
 * Real approval inverts the direction. The question goes out over a channel the
 * model does not write to and the answer comes back the same way, so a
 * prompt-injection payload can make the model *request* a ban but cannot accept
 * one. Two channels do that: the client's own elicitation prompt, and a loopback
 * page this server hosts. The second exists because the first is not widely
 * implemented — Claude Desktop advertises no elicitation capability — and an
 * approval guarantee that only works on some clients is not one worth relying on.
 */
@Service
class DestructiveApprovalService(
    private val props: ServerModeProperties,
    private val operationGuardService: OperationGuardService,
    injectedLoopbackServer: LoopbackApprovalServer? = null,
) {

    /**
     * Built on first use, not at startup: the approval timeout is only binding
     * for this route, so a deployment that never asks over loopback must not be
     * refused a start over a value it does not use.
     */
    private val loopbackServer: Lazy<LoopbackApprovalServer> = injectedLoopbackServer
        ?.let { lazyOf(it) }
        ?: lazy {
            LoopbackApprovalServer(
                props.confirmation.approvalTimeout,
                printLink = props.confirmation.approvalLinkOnStderr || stderrIsTerminal(),
            )
        }

    private val log = StructuredLogger.forClass<DestructiveApprovalService>()
    private val elicitationExecutor = ElicitationExecutor()

    /** Sessions already told that their client cannot render an elicitation prompt. */
    private val warnedSessions: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /** True when any tool call could be gated, so callers can skip the work entirely. */
    fun isEnabled(): Boolean = props.confirmation.approval != ApprovalMode.OFF

    /**
     * Where the operator should expect the question, for the startup log.
     *
     * Naming the wrong route is worse than naming none: an operator who is told
     * to watch a host prompt that never appears will read the resulting refusals
     * as a Telegram fault.
     */
    private fun loopbackDelivery(): String =
        if (props.confirmation.approvalLinkOnStderr || stderrIsTerminal()) {
            "whose link is written to stderr"
        } else {
            "opened in the default browser (the link is not printed)"
        }

    fun describeApprovalRoute(): String = when (props.confirmation.approval) {
        ApprovalMode.OFF -> "no approval is requested"
        ApprovalMode.ELICITATION ->
            "asked through the MCP host; clients without the elicitation capability cannot run them"
        ApprovalMode.LOOPBACK ->
            "asked on a loopback page ${loopbackDelivery()}"
        ApprovalMode.AUTO ->
            "asked through the MCP host when it supports elicitation, otherwise on a loopback page " +
                loopbackDelivery()
    }

    /**
     * Reports a client that cannot answer an elicitation prompt, once per session.
     *
     * Without this the operator learns of the mismatch from a failed `ban_user`,
     * which is both late and easy to misread as a Telegram error rather than a
     * configuration one.
     */
    fun warnIfClientCannotApprove(exchange: McpSyncServerExchange?) {
        if (props.confirmation.approval != ApprovalMode.ELICITATION) return
        if (exchange == null || supportsElicitation(exchange)) return
        val session = runCatching { exchange.sessionId() }.getOrNull() ?: return
        if (!warnedSessions.add(session)) return
        log.warn(
            "Client '{}' did not advertise the elicitation capability, so destructive tools cannot be " +
                "approved and will be refused. Set MCP_DESTRUCTIVE_APPROVAL=auto to ask over a loopback " +
                "page instead.",
            runCatching { exchange.clientInfo?.name() }.getOrNull() ?: "unknown",
        )
    }

    /**
     * Blocks until the operator answers, and returns normally only on approval.
     *
     * @param declaredArguments properties of the tool's input schema; null means unknown, and shows every argument
     * @throws ApprovalUnavailableException when nobody can be asked
     * @throws ApprovalDeniedException when the answer is no, or never comes
     */
    fun requireApproval(
        exchange: McpSyncServerExchange?,
        toolName: String,
        arguments: Map<String, Any>,
        declaredArguments: Map<*, *>? = null,
        inlineButton: InlineButtonTarget? = null,
    ) {
        if (!isEnabled()) return
        // Scope-based, not destructive-only: forwarding a chat out or granting
        // admin rights needs a person's answer as much as a delete does.
        if (!operationGuardService.requiresHumanApproval(toolName)) return

        val description = if (inlineButton == null) describe(arguments, declaredArguments) else describeInlineButton(arguments, inlineButton)
        // Waiting for a human must not use up the Telegram request budget of the call.
        dev.telegrammcp.server.client.ToolCallDeadline.excluding { requireMode(exchange, toolName, description) }
        log.info("{} tool '{}' approved by the operator", riskWord(toolName), toolName)
    }

    /** Target resolved from the current keyboard and matched to a signed token. */
    data class InlineButtonTarget(
        val chatId: Long,
        val messageId: Long,
        val position: Int,
        val label: String,
        val type: String,
    )

    private fun describeInlineButton(arguments: Map<String, Any>, button: InlineButtonTarget): String {
        val account = arguments["account"]?.toString()?.let(::normalizeForDisplay)?.takeIf { it.isNotEmpty() }
        val prefix = account?.let { "account=$it, " }.orEmpty()
        val label = normalizeForDisplay(button.label).replace("\\", "\\\\").replace("\"", "\\\"")
        return "${prefix}chat_id=${button.chatId}, message_id=${button.messageId}, button_index=${button.position}, " +
            "button_type=${normalizeForDisplay(button.type)}, button_text=\"$label\""
    }

    private fun requireMode(exchange: McpSyncServerExchange?, toolName: String, description: String) {
        when (props.confirmation.approval) {
            ApprovalMode.OFF -> return
            ApprovalMode.ELICITATION -> requireElicitation(exchange, toolName, description)
            ApprovalMode.LOOPBACK -> requireLoopback(toolName, description)
            ApprovalMode.AUTO ->
                if (exchange != null && supportsElicitation(exchange)) {
                    requireElicitation(exchange, toolName, description)
                } else {
                    requireLoopback(toolName, description)
                }
        }
    }

    private fun requireElicitation(
        exchange: McpSyncServerExchange?,
        toolName: String,
        description: String,
    ) {
        if (exchange == null || !supportsElicitation(exchange)) {
            log.warn("{} tool '{}' blocked — client cannot be asked for approval", riskWord(toolName), toolName)
            throw ApprovalUnavailableException(toolName)
        }

        val request = McpSchema.ElicitFormRequest(
            approvalPrompt(toolName, description),
            // No fields to fill in: the accept/decline action is the
            // entire answer, and an empty schema keeps hosts from
            // rendering a form where a yes/no belongs.
            mapOf("type" to "object", "properties" to emptyMap<String, Any>()),
            emptyMap(),
        )
        McpCallCancellation.throwIfLocalWait("approval")
        // The SDK prompt outlives a cancelled local wait, so capacity belongs
        // to its actual completion rather than to the tool/client permit.
        val pending = try {
            elicitationExecutor.submit { exchange.createElicitation(request) }
        } catch (_: RejectedExecutionException) {
            throw ApprovalUnavailableException(toolName, "too many approval requests are still in flight or the server is shutting down")
        }
        val waitNanos = props.confirmation.approvalTimeout.toNanos().takeIf { it > 0 } ?: Long.MAX_VALUE
        val result = try {
            McpCallCancellation.await(pending, waitNanos)
        } catch (cancelled: McpCallCancelledException) {
            McpCallCancellation.throwIfLocalWait("approval")
            throw cancelled
        } catch (timedOut: TimeoutException) {
            throw ApprovalDeniedException(
                toolName,
                "the operator did not answer within ${TimeUnit.NANOSECONDS.toSeconds(waitNanos)}s",
            )
        } catch (error: ExecutionException) {
            // A transport failure, a timeout, or a host that advertised the
            // capability without implementing it all mean the same thing: no
            // approval was obtained.
            log.warn("Approval request for '{}' failed: {}", toolName, error.cause?.message ?: error.message)
            throw ApprovalDeniedException(toolName, "the approval request could not be completed")
        } catch (error: Exception) {
            log.warn("Approval request for '{}' failed: {}", toolName, error.message)
            throw ApprovalDeniedException(toolName, "the approval request could not be completed")
        }

        when (result.action()) {
            McpSchema.ElicitResult.Action.ACCEPT -> Unit
            McpSchema.ElicitResult.Action.DECLINE ->
                throw ApprovalDeniedException(toolName, "the operator declined")
            McpSchema.ElicitResult.Action.CANCEL ->
                throw ApprovalDeniedException(toolName, "the operator dismissed the request")
            else ->
                throw ApprovalDeniedException(toolName, "the approval response was not understood")
        }
    }

    private fun requireLoopback(toolName: String, description: String) {
        val result = try {
            loopbackServer.value.requestApproval(toolName, description)
        } catch (error: ApprovalEndpointException) {
            log.warn("{} tool '{}' blocked — loopback approval is unavailable: {}", riskWord(toolName), toolName, error.message)
            throw ApprovalUnavailableException(
                toolName,
                "the local loopback approval endpoint could not be started",
                "Check local socket permissions and IPv4 loopback availability, or use " +
                    "MCP_DESTRUCTIVE_APPROVAL=elicitation with a capable client.",
                error,
            )
        }
        when (result) {
            LoopbackApprovalServer.ApprovalResult.APPROVED -> Unit
            LoopbackApprovalServer.ApprovalResult.DENIED ->
                throw ApprovalDeniedException(toolName, "the operator declined")
            LoopbackApprovalServer.ApprovalResult.TIMED_OUT ->
                throw ApprovalDeniedException(
                    toolName,
                    "the operator did not answer within ${props.confirmation.approvalTimeout.toSeconds()}s",
                )
            LoopbackApprovalServer.ApprovalResult.UNAVAILABLE ->
                throw ApprovalUnavailableException(
                    toolName,
                    "the local loopback approval endpoint is closed or shutting down",
                    "Retry only after the server has restarted cleanly.",
                )
            LoopbackApprovalServer.ApprovalResult.UNDELIVERABLE ->
                throw ApprovalUnavailableException(
                    toolName,
                    "no browser could be opened for the loopback approval page",
                    "Run the server where a browser can open, set MCP_APPROVAL_LINK_ON_STDERR=true " +
                        "if only the operator can read server output, or use MCP_DESTRUCTIVE_APPROVAL=elicitation.",
                )
        }
    }

    private fun supportsElicitation(exchange: McpSyncServerExchange): Boolean =
        runCatching { exchange.clientCapabilities?.elicitation() != null }.getOrDefault(false)

    private fun approvalPrompt(toolName: String, description: String): String =
        "Approve ${operationGuardService.riskLabel(toolName)} Telegram operation: $toolName ($description). " +
            "This was requested by an AI assistant and cannot be undone by this server."

    private fun riskWord(toolName: String): String =
        operationGuardService.riskLabel(toolName).replaceFirstChar(Char::uppercase)

    /**
     * Describes the target in the terms the person will be deciding about.
     *
     * A tool name alone is not something an operator can weigh; a user id in a
     * specific chat is. Message text is deliberately absent: it can be
     * attacker-controlled content arriving from the very chat that provoked the
     * call, and it has no place in the dialog that decides whether to trust it.
     *
     * Everything else is shown, and what is withheld or cut is named. An
     * unlisted argument used to disappear silently, so a privacy rule could
     * read as a tightening while its exception list opened the setting. An empty
     * value is shown too: it is how a caller erases a field.
     */
    private fun describe(received: Map<String, Any>, declared: Map<*, *>?): String {
        var undeclared = 0
        /** A handler ignores names its schema lacks. Shown, they would let the caller write into the question. */
        fun known(value: Any?, schema: Any?): Any? {
            val fields = schema as? Map<*, *> ?: return value
            return when (value) {
                is Map<*, *> -> {
                    val properties = fields["properties"] as? Map<*, *> ?: return value
                    val kept = value.filterKeys { it in properties }
                    undeclared += value.size - kept.size
                    kept.mapValues { (name, field) -> known(field, properties[name]) }
                }
                is Iterable<*> -> value.map { known(it, fields["items"]) }
                else -> value
            }
        }
        val callArguments = CALL_ARGUMENTS + AccountAccessPolicy.ACCOUNT_ARGUMENT
        val arguments = if (declared == null) received else received
            .filterKeys { it in declared || it in callArguments }
            .also { undeclared += received.size - it.size }
            .mapValues { (name, value) -> known(value, declared[name]) }
        val named = TARGET_ARGUMENTS.filter(arguments::containsKey) +
            (arguments.keys - TARGET_ARGUMENTS.toSet() - CONTENT_ARGUMENTS - CALL_ARGUMENTS).sorted()
        val shown = named.take(MAX_DISPLAY_ARGUMENTS).map { key ->
            val value = displayValue(arguments[key])
            val name = normalizeForDisplay(key, MAX_DISPLAY_NAME_LENGTH)
            if (key in LINK_ARGUMENTS && value != NOT_SET && value != EMPTY) "$name=${redactLink(value)}" else "$name=$value"
        }
        val withheld = CONTENT_ARGUMENTS.filter(arguments::containsKey)
        val notes = buildList {
            if (named.size > MAX_DISPLAY_ARGUMENTS) add("${named.size - MAX_DISPLAY_ARGUMENTS} more arguments not shown")
            if (withheld.isNotEmpty()) add("not shown: ${withheld.joinToString(", ")}")
            if (undeclared > 0) add("$undeclared unknown arguments ignored")
        }
        val target = shown.joinToString(", ").ifEmpty { "no identifying arguments" }
        return if (notes.isEmpty()) target else "$target; ${notes.joinToString("; ")}"
    }

    /** Granted rights come first and long lists say how much was left out. */
    private fun displayValue(value: Any?): String = when (value) {
        // Handlers read null as an omitted argument, not as an erased one.
        null -> NOT_SET
        is Map<*, *> -> {
            val fields = value.entries.filterNot { it.key.toString() in CONTENT_ARGUMENTS }
            val on = fields.filter { it.value == true }.map { it.key.toString() }
            val off = fields.filter { it.value == false }.map { it.key.toString() }
            val rest = fields.filterNot { it.value is Boolean }.map { "${it.key}=${displayValue(it.value)}" }
            val hidden = value.keys.map(Any?::toString).filter { it in CONTENT_ARGUMENTS }
            val parts = buildList {
                if (on.isNotEmpty()) add("on: ${on.joinToString(", ")}")
                addAll(rest)
                if (off.isNotEmpty()) add("off: ${off.joinToString(", ")}")
                if (hidden.isNotEmpty()) add("not shown: ${hidden.joinToString(", ")}")
            }
            normalizeForDisplay("{${parts.joinToString("; ")}}", MAX_DISPLAY_OBJECT_LENGTH)
        }
        is Iterable<*> -> {
            val items = value.toList()
            val more = items.size - MAX_DISPLAY_ITEMS
            normalizeForDisplay(
                items.take(MAX_DISPLAY_ITEMS).joinToString(", ", "[", if (more > 0) ", … $more more]" else "]", transform = ::displayValue),
                MAX_DISPLAY_LIST_LENGTH,
            )
        }
        else -> normalizeForDisplay(value.toString()).ifEmpty { EMPTY }
    }

    /**
     * Shows enough of an invite link to recognise it, and not enough to use it.
     *
     * `join_chat_by_link` has no other identifying argument, so hiding the value
     * outright leaves the operator approving a chat they cannot name. The host
     * and path stay; only the trailing secret is cut, which is the part that
     * would otherwise let anyone reading the log or the terminal join too.
     */
    private fun redactLink(value: String): String {
        val withoutScheme = value.substringAfter("://", value)
        val path = withoutScheme.takeWhile { it != '?' && it != '#' }
        val lastSlash = path.lastIndexOf('/')
        val prefix = path.substring(0, lastSlash + 1)
        val token = path.substring(lastSlash + 1)
        val shown = token.take(LINK_TOKEN_PREFIX_LENGTH)
        return if (shown.length < token.length) "$prefix$shown…" else "$prefix$shown"
    }

    /**
     * Approval descriptions reach stderr and HTML. Collapse control/format
     * characters so an argument cannot forge terminal lines or reorder text,
     * and bound each displayed value independently.
     */
    private fun normalizeForDisplay(value: String, limit: Int = MAX_DISPLAY_VALUE_LENGTH): String = value
        .codePoints()
        .toArray()
        .joinToString("") { codePoint ->
            when (Character.getType(codePoint).toByte()) {
                Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> " "
                // Tag characters and supplementary selectors: invisible, and outside one UTF-16 unit.
                else -> if (codePoint in 0xE0000..0xE0FFF) " " else Character.toString(codePoint)
            }
        }
        .trim()
        .replace(WHITESPACE, " ")
        .let { if (it.length <= limit) it else "${it.take(limit)}… (${it.length - limit} more characters)" }

    @PreDestroy
    fun shutdown() {
        // Never force the endpoint into existence just to close it.
        if (loopbackServer.isInitialized()) loopbackServer.value.close()
        elicitationExecutor.close()
    }

    internal companion object {
        /** Message content: named in the prompt, never quoted. */
        val CONTENT_ARGUMENTS = setOf(
            "text", "caption", "message", "new_text", "question", "options", "comment", "vcard", "phone_number",
        )

        /** Belong to the call itself and say nothing about its effect. */
        val CALL_ARGUMENTS = setOf("confirmed", "idempotency_key")

        /** Shown first, most identifying first. Every other argument follows by name. */
        private val TARGET_ARGUMENTS = listOf(
            "account",
            "chat_id",
            "user_id",
            "message_id",
            "profile_photo_id",
            "folder_id",
            // The only target `create_channel` and `create_supergroup` have.
            // Unlike message text it is composed by the caller rather than
            // arriving from a chat, and it is normalized before it is shown.
            "title",
            "link",
            "invite_link",
            // High-risk tools: where data goes and what changes.
            "from_chat_id",
            "to_chat_id",
            "message_ids",
            "user_ids",
            "file_path",
            "button_index",
            "button_text",
            "setting",
            "base_rule",
            "first_name",
            "last_name",
            "bio",
        )

        /** Values that identify a chat and authorise joining it in one string. */
        private val LINK_ARGUMENTS = setOf("link", "invite_link")
        private val WHITESPACE = Regex("\\s+")
        private const val MAX_DISPLAY_VALUE_LENGTH = 256
        private const val MAX_DISPLAY_OBJECT_LENGTH = 1_024
        /** Room for every shown item at its own limit, so one item cannot push out the next. */
        private const val MAX_DISPLAY_LIST_LENGTH = 12_000
        private const val MAX_DISPLAY_NAME_LENGTH = 64
        private const val MAX_DISPLAY_ARGUMENTS = 32
        private const val MAX_DISPLAY_ITEMS = 10
        private const val NOT_SET = "(not set)"
        private const val EMPTY = "(empty)"
        private const val LINK_TOKEN_PREFIX_LENGTH = 8
    }
}

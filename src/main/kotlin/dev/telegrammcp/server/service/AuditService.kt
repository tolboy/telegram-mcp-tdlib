package dev.telegrammcp.server.service

import com.fasterxml.jackson.databind.ObjectMapper
import dev.telegrammcp.server.client.TelegramAccountContext
import dev.telegrammcp.server.client.ToolCallDeadline
import dev.telegrammcp.server.config.ServerModeProperties
import dev.telegrammcp.server.exception.AccountAccessDeniedException
import dev.telegrammcp.server.exception.AntiSpamException
import dev.telegrammcp.server.exception.ApprovalDeniedException
import dev.telegrammcp.server.exception.ApprovalUnavailableException
import dev.telegrammcp.server.exception.ChatNotAllowedException
import dev.telegrammcp.server.exception.ConfirmationRequiredException
import dev.telegrammcp.server.exception.FileSecurityException
import dev.telegrammcp.server.exception.GuardrailViolationException
import dev.telegrammcp.server.exception.ReadOnlyModeException
import dev.telegrammcp.server.model.AuditCategory
import dev.telegrammcp.server.model.AuditEntry
import dev.telegrammcp.server.model.AuditOutcome
import dev.telegrammcp.server.security.AccessPermissionService
import dev.telegrammcp.server.util.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import io.modelcontextprotocol.spec.McpSchema
import org.slf4j.MDC
import org.springframework.stereotype.Service
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Audit logging service for all MCP tool invocations.
 *
 * Every tool call is recorded with:
 * - **What** — tool name, category, arguments (if configured)
 * - **Who** — traceId, sessionId from MDC
 * - **When** — timestamp and execution duration
 * - **Result** — success, error, or blocked by policy
 *
 * Audit entries are:
 * 1. Logged via the structured logger (appears in both console and JSON output)
 * 2. Stored in a bounded in-memory ring buffer (last 1000 entries)
 * 3. Counted via Micrometer metrics (`mcp.audit.operations` counter)
 * 4. Optionally appended to a forced JSONL file when `server-mode.audit.file`
 *    is configured
 */
@Service
class AuditService(
    private val props: ServerModeProperties,
    private val meterRegistry: MeterRegistry,
    private val objectMapper: ObjectMapper,
    private val accountContext: TelegramAccountContext? = null,
    platformPaths: PlatformPaths = PlatformPaths(),
) {

    private val log = StructuredLogger.forClass<AuditService>()

    /** In-memory ring buffer of recent audit entries (bounded to 1000). */
    private val recentEntries = ConcurrentLinkedDeque<AuditEntry>()
    private val auditFile: Path? = props.audit.file.trim()
        .takeIf { it.isNotEmpty() }
        ?.let { platformPaths.resolveApplicationPath(it, "server-mode.audit.file").toAbsolutePath().normalize() }
    private val invocationScope = ThreadLocal<InvocationScope?>()

    /** Hook for symlink-refusal tests on platforms without unprivileged symlink creation. */
    internal var isSymbolicLinkCheck: (Path) -> Boolean = Files::isSymbolicLink

    /** Clock source for audit entry timestamps; overridable in deterministic boundary tests. */
    internal var clock: Clock = Clock.systemUTC()

    /** Bounded wait for `<file>.lock` before falling back; overridable in tests. */
    internal var crossProcessLockTimeoutNanos: Long = CROSS_PROCESS_LOCK_TIMEOUT_NANOS

    /**
     * Best-effort owner-only restriction. A failure is logged and counted; it does not
     * drop the audit record. Tests replace this to simulate a chmod the process cannot do.
     */
    internal var ownerOnlyRestriction: (Path) -> Unit = { path -> restrictToOwner(path) }

    /** Cached directory case rule for the audit parent. Rotation-off never probes it. */
    @Volatile
    private var caseInsensitiveDirectory: Boolean? = null

    /** Opens the active audit channel for append; overridable in tests to inject I/O races. */
    internal var openAppendChannel: (Path) -> FileChannel = { path ->
        FileChannel.open(
            path,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
            LinkOption.NOFOLLOW_LINKS,
        )
    }

    companion object {
        private const val MAX_ENTRIES = 1000
        private const val MAX_ERROR_LENGTH = 2_048
        private const val REDACTED = "***REDACTED***"
        private const val CROSS_PROCESS_LOCK_TIMEOUT_NANOS = 5_000_000_000L
        internal const val ROTATION_FAILURE_METRIC = "mcp.audit.rotation_failures"
        internal const val PERMISSION_FAILURE_METRIC = "mcp.audit.permission_failures"
        internal const val DURABLE_WRITE_FAILURE_METRIC = "mcp.audit.durable_write_failures"
        private val OWNER_READ_WRITE = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
        )
        private val SENSITIVE_KEY_TOKENS = listOf("password", "secret", "token", "api_key", "apikey", "phone")

        private class LocalAuditLock(val lock: ReentrantLock = ReentrantLock(), var refs: Int = 0)
        private val localAuditLocks = ConcurrentHashMap<Path, LocalAuditLock>()

        internal fun activeLocalLockCount(): Int = localAuditLocks.size

        internal fun auditLockFile(target: Path): Path =
            target.resolveSibling("${target.fileName}.lock")

        internal fun rotatedFile(target: Path, index: Int): Path {
            require(index >= 1) { "Rotation index must be >= 1" }
            return target.resolveSibling("${target.fileName}.$index")
        }

        internal fun parseRotationIndex(
            baseName: String,
            candidateName: String,
            ignoreCase: Boolean = false,
        ): Int? {
            val prefix = "$baseName."
            if (!candidateName.startsWith(prefix, ignoreCase = ignoreCase)) return null
            val suffix = candidateName.substring(prefix.length)
            if (suffix.isEmpty() || suffix[0] !in '1'..'9' || !suffix.all { it in '0'..'9' }) return null
            return suffix.toIntOrNull()
        }

        /**
         * Matches the active audit file, its sibling lock file, and any
         * numbered rotated file (`<name>.1`, `<name>.2`, ...).
         */
        internal fun isAuditArtifactName(
            auditFileName: String,
            candidateFileName: String,
            ignoreCase: Boolean,
        ): Boolean {
            if (candidateFileName.equals(auditFileName, ignoreCase = ignoreCase)) return true
            if (candidateFileName.equals("$auditFileName.lock", ignoreCase = ignoreCase)) return true
            val prefix = "$auditFileName."
            if (!candidateFileName.startsWith(prefix, ignoreCase = ignoreCase)) return false
            val suffix = candidateFileName.substring(prefix.length)
            return suffix.isNotEmpty() && suffix[0] in '1'..'9' && suffix.all { it in '0'..'9' }
        }

        private fun <T> withLocalAuditLock(target: Path, action: () -> T): T {
            val key = target.toAbsolutePath().normalize()
            val entry = checkNotNull(localAuditLocks.compute(key) { _, existing ->
                (existing ?: LocalAuditLock()).apply { refs++ }
            })
            entry.lock.lock()
            return try {
                action()
            } finally {
                unlockLocalAudit(key, entry)
            }
        }

        /**
         * One deadline covers the in-process queue and the later file-lock wait.
         * Returns false when the deadline expires before the in-process lock is acquired.
         */
        private fun withLocalAuditLockUntil(target: Path, deadlineNanos: Long, action: () -> Unit): Boolean {
            val key = target.toAbsolutePath().normalize()
            val entry = checkNotNull(localAuditLocks.compute(key) { _, existing ->
                (existing ?: LocalAuditLock()).apply { refs++ }
            })
            if (!tryLockUntil(entry.lock, deadlineNanos)) {
                releaseLocalAuditRef(key, entry)
                return false
            }
            try {
                action()
                return true
            } finally {
                unlockLocalAudit(key, entry)
            }
        }

        private fun tryLockUntil(lock: ReentrantLock, deadlineNanos: Long): Boolean {
            while (true) {
                if (lock.tryLock()) return true
                val remaining = deadlineNanos - System.nanoTime()
                if (remaining <= 0L) return false
                try {
                    if (lock.tryLock(minOf(remaining, 50_000_000L), TimeUnit.NANOSECONDS)) return true
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }

        private fun unlockLocalAudit(key: Path, entry: LocalAuditLock) {
            try {
                entry.lock.unlock()
            } finally {
                releaseLocalAuditRef(key, entry)
            }
        }

        private fun releaseLocalAuditRef(key: Path, entry: LocalAuditLock) {
            localAuditLocks.computeIfPresent(key) { _, current ->
                if (current !== entry) current
                else {
                    current.refs--
                    if (current.refs == 0) null else current
                }
            }
        }

        /** Maps tool names to audit categories. */
        private val TOOL_CATEGORIES = mapOf(
            // Read messages
            "inbox_snapshot" to AuditCategory.READ_CHAT,
            "conversation_bundle" to AuditCategory.READ_MESSAGE,
            "changes_since" to AuditCategory.READ_MESSAGE,
            "wait_for_changes" to AuditCategory.READ_MESSAGE,
            "wait_for_settled_messages" to AuditCategory.READ_MESSAGE,
            "export_job" to AuditCategory.READ_MESSAGE,
            "get_history" to AuditCategory.READ_MESSAGE,
            "get_rich_message" to AuditCategory.READ_MESSAGE,
            "translate_message" to AuditCategory.TEXT_PROCESSING,
            "summarize_message" to AuditCategory.TEXT_PROCESSING,
            "prepare_reply" to AuditCategory.TEXT_PROCESSING,
            "list_text_styles" to AuditCategory.READ_USER,
            "get_telegram_capabilities" to AuditCategory.READ_USER,
            "validate_widget" to AuditCategory.SERVER_METADATA,
            "get_messages" to AuditCategory.READ_MESSAGE,
            "search_messages" to AuditCategory.READ_MESSAGE,
            "search_global" to AuditCategory.READ_MESSAGE,
            "get_pinned_messages" to AuditCategory.READ_MESSAGE,
            "export_chat_history" to AuditCategory.READ_MESSAGE,
            "get_message_link" to AuditCategory.READ_MESSAGE,
            "get_message_viewers" to AuditCategory.READ_MESSAGE,

            // Send/edit messages
            "send_message" to AuditCategory.SEND_MESSAGE,
            "reply_to_message" to AuditCategory.SEND_MESSAGE,
            "forward_message" to AuditCategory.SEND_MESSAGE,
            "edit_message" to AuditCategory.EDIT_MESSAGE,
            "delete_message" to AuditCategory.EDIT_MESSAGE,
            "pin_message" to AuditCategory.EDIT_MESSAGE,
            "unpin_message" to AuditCategory.EDIT_MESSAGE,
            "unpin_all_messages" to AuditCategory.EDIT_MESSAGE,
            "send_chat_action" to AuditCategory.SEND_MESSAGE,
            "send_location" to AuditCategory.SEND_MESSAGE,
            "send_venue" to AuditCategory.SEND_MESSAGE,
            "send_contact" to AuditCategory.SEND_MESSAGE,
            "mark_as_read" to AuditCategory.EDIT_MESSAGE,
            "list_scheduled_messages" to AuditCategory.READ_MESSAGE,
            "schedule_message" to AuditCategory.SEND_MESSAGE,
            "reschedule_message" to AuditCategory.EDIT_MESSAGE,
            "cancel_scheduled_message" to AuditCategory.EDIT_MESSAGE,

            // Read chats
            "list_chats" to AuditCategory.READ_CHAT,
            "get_chat" to AuditCategory.READ_CHAT,
            "get_participants" to AuditCategory.READ_CHAT,
            "get_common_chats" to AuditCategory.READ_CHAT,

            // Manage chats
            "create_group" to AuditCategory.MANAGE_CHAT,
            "invite_to_group" to AuditCategory.MANAGE_CHAT,
            "leave_chat" to AuditCategory.MANAGE_CHAT,
            "ban_user" to AuditCategory.MANAGE_CHAT,
            "process_join_request" to AuditCategory.MANAGE_CHAT,
            "delete_messages_by_sender" to AuditCategory.MANAGE_CHAT,
            "unban_user" to AuditCategory.MANAGE_CHAT,
            "promote_admin" to AuditCategory.MANAGE_CHAT,
            "demote_admin" to AuditCategory.MANAGE_CHAT,
            "edit_chat_title" to AuditCategory.MANAGE_CHAT,
            "archive_chat" to AuditCategory.MANAGE_CHAT,
            "unarchive_chat" to AuditCategory.MANAGE_CHAT,
            "mute_chat" to AuditCategory.MANAGE_CHAT,
            "unmute_chat" to AuditCategory.MANAGE_CHAT,
            "list_chat_folders" to AuditCategory.READ_CHAT,
            "get_chat_folder" to AuditCategory.READ_CHAT,
            "configure_chat_folder" to AuditCategory.MANAGE_CHAT,
            "delete_chat_folder" to AuditCategory.MANAGE_CHAT,
            "reorder_chat_folders" to AuditCategory.MANAGE_CHAT,
            "get_group_permissions" to AuditCategory.READ_CHAT,
            "set_group_permissions" to AuditCategory.MANAGE_CHAT,
            "set_member_permissions" to AuditCategory.MANAGE_CHAT,
            "set_admin_rights" to AuditCategory.MANAGE_CHAT,
            "set_chat_description" to AuditCategory.MANAGE_CHAT,
            "set_slow_mode" to AuditCategory.MANAGE_CHAT,
            "set_forum_topics_enabled" to AuditCategory.MANAGE_CHAT,

            // Account privacy and bot command menus
            "get_privacy_settings" to AuditCategory.PROFILE,
            "set_privacy_settings" to AuditCategory.PROFILE,
            "get_bot_commands" to AuditCategory.MANAGE_CHAT,
            "set_bot_commands" to AuditCategory.MANAGE_CHAT,

            // Read contacts/users
            "list_contacts" to AuditCategory.READ_CONTACT,
            "get_me" to AuditCategory.READ_USER,
            "resolve_username" to AuditCategory.ENTITY_RESOLUTION,

            // Manage contacts
            "add_contact" to AuditCategory.MANAGE_CONTACT,
            "delete_contact" to AuditCategory.MANAGE_CONTACT,
            "block_user" to AuditCategory.MANAGE_CONTACT,
            "unblock_user" to AuditCategory.MANAGE_CONTACT,

            // Media
            "download_media" to AuditCategory.MEDIA_DOWNLOAD,
            "get_media_info" to AuditCategory.MEDIA_DOWNLOAD,
            "send_file" to AuditCategory.MEDIA_UPLOAD,
            "send_album" to AuditCategory.MEDIA_UPLOAD,

            // Reactions & polls
            "send_reaction" to AuditCategory.REACT_MESSAGE,
            "remove_reaction" to AuditCategory.REACT_MESSAGE,
            "get_message_reactions" to AuditCategory.REACT_MESSAGE,
            "create_poll" to AuditCategory.POLL,
            "vote_poll" to AuditCategory.POLL,
            "close_poll" to AuditCategory.POLL,
            "get_message_context" to AuditCategory.READ_MESSAGE,
            "get_send_operation" to AuditCategory.READ_MESSAGE,

            // Inline buttons & forum topics
            "list_inline_buttons" to AuditCategory.INLINE_INTERACTION,
            "press_inline_button" to AuditCategory.INLINE_INTERACTION,
            "list_topics" to AuditCategory.FORUM_TOPIC,
            "create_topic" to AuditCategory.FORUM_TOPIC,
            "edit_forum_topic" to AuditCategory.FORUM_TOPIC,
            "close_forum_topic" to AuditCategory.FORUM_TOPIC,
            "reopen_forum_topic" to AuditCategory.FORUM_TOPIC,

            // Channels & invite links
            "create_channel" to AuditCategory.MANAGE_CHAT,
            "create_supergroup" to AuditCategory.MANAGE_CHAT,
            "get_invite_link" to AuditCategory.MANAGE_CHAT,
            "list_invite_links" to AuditCategory.READ_CHAT,
            "revoke_invite_link" to AuditCategory.MANAGE_CHAT,
            "join_chat_by_link" to AuditCategory.MANAGE_CHAT,
            "subscribe_public_channel" to AuditCategory.MANAGE_CHAT,
            "register_internal_chat" to AuditCategory.MANAGE_CHAT,
            "get_admins" to AuditCategory.READ_CHAT,
            "get_banned_users" to AuditCategory.READ_CHAT,
            "list_join_requests" to AuditCategory.READ_CHAT,

            // Voice, stickers & chat photo
            "send_voice" to AuditCategory.VOICE,
            "transcribe_voice_note" to AuditCategory.VOICE,
            "send_sticker" to AuditCategory.STICKER,
            "get_sticker_sets" to AuditCategory.STICKER,
            "edit_chat_photo" to AuditCategory.MANAGE_CHAT,
            "delete_chat_photo" to AuditCategory.MANAGE_CHAT,

            // Drafts & profile
            "save_draft" to AuditCategory.DRAFT,
            "get_drafts" to AuditCategory.DRAFT,
            "clear_draft" to AuditCategory.DRAFT,
            "update_profile" to AuditCategory.PROFILE,
            "set_profile_photo" to AuditCategory.PROFILE,
            "delete_profile_photo" to AuditCategory.PROFILE,
            "get_user_photos" to AuditCategory.READ_USER,

            // Search, contacts & admin
            "search_public_chats" to AuditCategory.READ_CHAT,
            "search_contacts" to AuditCategory.READ_CONTACT,
            "get_blocked_users" to AuditCategory.READ_USER,
            "get_user_status" to AuditCategory.READ_USER,
            "get_recent_actions" to AuditCategory.ADMIN_LOG,
            "get_chat_statistics" to AuditCategory.ADMIN_LOG,

            // Utilities
            "message_from_link" to AuditCategory.READ_MESSAGE,
            "get_last_interaction" to AuditCategory.READ_MESSAGE,

            // Public-chat search — read-only discovery
            "discover_public_chats" to AuditCategory.PUBLIC_SEARCH_READ,
            "search_public_messages" to AuditCategory.PUBLIC_SEARCH_READ,

            // Server metadata
            "_manifest" to AuditCategory.SERVER_METADATA,
            "list_accounts" to AuditCategory.SERVER_METADATA,
        )

        internal fun categoryFor(toolName: String): AuditCategory =
            TOOL_CATEGORIES[toolName] ?: AuditCategory.UNCLASSIFIED

        /**
         * Converts policy exceptions into stable audit outcomes. Manual tool
         * handlers and the shared dispatcher must use the same taxonomy so a
         * blocked request is never reported as an operational failure.
         */
        internal fun outcomeFor(error: Exception): AuditOutcome = when (error) {
            is ReadOnlyModeException -> AuditOutcome.BLOCKED_READONLY
            is ConfirmationRequiredException -> AuditOutcome.BLOCKED_CONFIRMATION
            is ApprovalDeniedException,
            is ApprovalUnavailableException,
            -> AuditOutcome.BLOCKED_APPROVAL
            is AntiSpamException -> AuditOutcome.BLOCKED_ANTISPAM
            is GuardrailViolationException,
            is dev.telegrammcp.server.security.PermissionDeniedException,
            is AccountAccessDeniedException,
            is ChatNotAllowedException,
            is FileSecurityException,
            -> AuditOutcome.BLOCKED_GUARDRAIL
            else -> AuditOutcome.ERROR
        }
    }

    /**
     * Records a tool invocation in the audit log.
     *
     * @param toolName   MCP tool name
     * @param arguments  tool input arguments (may be redacted based on config)
     * @param outcome    result of the invocation
     * @param error      error message if outcome is ERROR
     * @param durationMs execution time in milliseconds
     */
    fun record(
        toolName: String,
        arguments: Map<String, Any> = emptyMap(),
        outcome: AuditOutcome = AuditOutcome.SUCCESS,
        error: String? = null,
        durationMs: Long? = null,
        accountOverride: String? = null,
    ) {
        if (!props.audit.enabled) return
        invocationScope.get()
            ?.takeIf { it.toolName == toolName }
            ?.recorded = true

        val category = categoryFor(toolName)

        // Even with verbose auditing, keep AI input and widget code/state out of all
        // paths, including access denials before a handler starts.
        val privatePayload = toolName == "prepare_reply" || toolName == "validate_widget"
        val sanitizedArgs = if (props.audit.logArguments && !privatePayload) {
            sanitizeArguments(arguments)
        } else {
            // Identifiers and queries can contain usernames, phone numbers, or
            // private message text. Disabled means no argument values at all.
            emptyMap()
        }
        val sanitizedError = sanitizeError(error, outcome, arguments, verbose = props.audit.logArguments && !privatePayload)

        val entry = AuditEntry(
            timestamp = clock.instant(),
            toolName = toolName,
            category = category,
            arguments = sanitizedArgs,
            traceId = MDC.get("traceId"),
            sessionId = MDC.get("sessionId"),
            client = AccessPermissionService.clientIdentity(),
            account = accountOverride
                ?: runCatching { accountContext?.currentAccount() }.getOrNull(),
            outcome = outcome,
            errorMessage = sanitizedError,
            durationMs = durationMs,
        )

        val argumentsJson = runCatching { objectMapper.writeValueAsString(sanitizedArgs) }
            .getOrElse { "{}" }

        // Log the sanitized entry summary.
        when (outcome) {
            AuditOutcome.SUCCESS -> log.info(
                "AUDIT [{}] {} — {} ({}ms) args={}",
                category, toolName, outcome, durationMs ?: 0, argumentsJson,
            )
            AuditOutcome.ERROR -> log.warn(
                "AUDIT [{}] {} — {} — {} args={}",
                category, toolName, outcome, sanitizedError, argumentsJson,
            )
            AuditOutcome.BLOCKED_READONLY,
            AuditOutcome.BLOCKED_CONFIRMATION,
            AuditOutcome.BLOCKED_APPROVAL,
            AuditOutcome.BLOCKED_GUARDRAIL,
            AuditOutcome.BLOCKED_ANTISPAM,
            -> log.warn(
                "AUDIT [{}] {} — {} — blocked by policy{} args={}",
                category, toolName, outcome,
                sanitizedError?.let { ": $it" } ?: "",
                argumentsJson,
            )
        }

        appendDurableEntry(entry)

        // Store in ring buffer
        recentEntries.addFirst(entry)
        while (recentEntries.size > MAX_ENTRIES) {
            recentEntries.removeLast()
        }

        // Increment metrics counter
        meterRegistry.counter(
            "mcp.audit.operations",
            "tool", toolName,
            "category", category.name,
            "outcome", outcome.name,
        ).increment()
    }

    /**
     * Adds a dispatch-level fallback for handlers that do not record their own
     * outcome. A handler-level [record] marks this invocation as covered, so
     * existing detailed audit calls are preserved without duplicate entries.
     */
    fun executeWithFallbackAudit(
        toolName: String,
        arguments: Map<String, Any>,
        errorOutcome: AuditOutcome = AuditOutcome.ERROR,
        block: () -> McpSchema.CallToolResult,
    ): McpSchema.CallToolResult {
        if (!props.audit.enabled) return block()

        val previous = invocationScope.get()
        val scope = InvocationScope(toolName)
        invocationScope.set(scope)
        val startNanos = System.nanoTime()

        return try {
            val result = block()
            if (!scope.recorded) {
                record(
                    toolName = toolName,
                    arguments = arguments,
                    outcome = if (result.isError) errorOutcome else AuditOutcome.SUCCESS,
                    error = if (result.isError) "Tool returned an error result" else null,
                    durationMs = (System.nanoTime() - startNanos) / 1_000_000,
                )
            }
            result
        } catch (error: Exception) {
            if (!scope.recorded) {
                record(
                    toolName = toolName,
                    arguments = arguments,
                    outcome = outcomeFor(error),
                    error = error.message,
                    durationMs = (System.nanoTime() - startNanos) / 1_000_000,
                )
            }
            throw error
        } finally {
            if (previous == null) {
                invocationScope.remove()
            } else {
                invocationScope.set(previous)
            }
        }
    }

    /**
     * Returns the most recent audit entries (newest first).
     *
     * @param limit max entries to return
     */
    fun getRecentEntries(limit: Int = 100): List<AuditEntry> {
        return recentEntries.take(limit)
    }

    /**
     * Removes sensitive values from arguments before logging. Matching is
     * token-based ("bot_token", "proxyPassword") and recursive so credentials
     * nested inside object or array arguments cannot slip into the audit log.
     */
    private fun sanitizeArguments(args: Map<String, Any>): Map<String, Any> =
        args.mapValues { (key, value) -> sanitizeValue(key, value) }

    private fun sanitizeValue(key: String, value: Any?): Any = when {
        isSensitiveKey(key) -> REDACTED
        value is Map<*, *> -> value.entries.associate { (nestedKey, nestedValue) ->
            val name = nestedKey.toString()
            name to sanitizeValue(name, nestedValue)
        }
        value is List<*> -> value.map { element -> sanitizeValue(key = "", value = element) }
        else -> value ?: ""
    }

    private fun isSensitiveKey(key: String): Boolean {
        val normalized = key.lowercase()
        return SENSITIVE_KEY_TOKENS.any { it in normalized }
    }

    private fun sanitizeError(
        error: String?,
        outcome: AuditOutcome,
        arguments: Map<String, Any>,
        verbose: Boolean,
    ): String? {
        if (error == null) return null
        if (!verbose) {
            return when (outcome) {
                AuditOutcome.ERROR -> "Tool execution failed; see application logs"
                AuditOutcome.BLOCKED_READONLY -> "Blocked by read-only policy"
                AuditOutcome.BLOCKED_CONFIRMATION -> "Blocked by caller-acknowledgement policy"
                AuditOutcome.BLOCKED_APPROVAL -> "Blocked by human-approval policy"
                AuditOutcome.BLOCKED_GUARDRAIL -> "Blocked by guardrail policy"
                AuditOutcome.BLOCKED_ANTISPAM -> "Blocked by anti-spam policy"
                AuditOutcome.SUCCESS -> null
            }
        }

        var sanitized = error.take(MAX_ERROR_LENGTH)
        sensitiveArgumentValues(arguments).forEach { secret ->
            if (secret.isNotEmpty()) sanitized = sanitized.replace(secret, REDACTED)
        }
        return sanitized
    }

    private fun sensitiveArgumentValues(arguments: Map<String, Any>): Set<String> = buildSet {
        fun collect(key: String, value: Any?) {
            when {
                isSensitiveKey(key) -> value?.toString()?.let(::add)
                value is Map<*, *> -> value.forEach { (nestedKey, nestedValue) ->
                    collect(nestedKey.toString(), nestedValue)
                }
                value is Iterable<*> -> value.forEach { collect("", it) }
                value is Array<*> -> value.forEach { collect("", it) }
            }
        }
        arguments.forEach { (key, value) -> collect(key, value) }
    }

    private fun appendDurableEntry(entry: AuditEntry) {
        val target = auditFile ?: return
        runCatching {
            val payload = (objectMapper.writeValueAsString(entry) + System.lineSeparator())
                .toByteArray(StandardCharsets.UTF_8)
            if (props.audit.maxFileSizeBytes == 0L) {
                // Rotation off: unbounded append, no lock file, no wait budget.
                withLocalAuditLock(target) {
                    target.parent?.let { Files.createDirectories(it) }
                    prepareAuditFile(target)
                    appendBytes(target, payload, verifyVisible = false)
                }
            } else {
                val deadline = lockWaitDeadline()
                val acquired = withLocalAuditLockUntil(target, deadline) {
                    target.parent?.let { Files.createDirectories(it) }
                    appendWithRotation(target, payload, deadline)
                }
                if (!acquired) {
                    val interrupted = Thread.interrupted()
                    try {
                        target.parent?.let { Files.createDirectories(it) }
                        recordRotationFailure(
                            target,
                            IOException("Timed out waiting for the in-process durable audit log lock"),
                        )
                        appendWithoutLock(target, payload)
                    } finally {
                        if (interrupted) Thread.currentThread().interrupt()
                    }
                }
            }
        }.onFailure { error ->
            meterRegistry.counter(DURABLE_WRITE_FAILURE_METRIC).increment()
            log.error("Unable to append durable audit entry to '{}': {}", target, error.message)
        }
    }

    /** Shared by the in-process queue and the file lock, and capped by the open tool deadline. */
    private fun lockWaitDeadline(): Long {
        val now = System.nanoTime()
        val budget = crossProcessLockTimeoutNanos.coerceAtLeast(0L)
        val budgetDeadline = saturatingAdd(now, budget)
        val toolRemaining = ToolCallDeadline.remainingNanos() ?: return budgetDeadline
        if (toolRemaining <= 0L) return now
        return minOf(budgetDeadline, saturatingAdd(now, toolRemaining))
    }

    private fun saturatingAdd(start: Long, delta: Long): Long = try {
        Math.addExact(start, delta)
    } catch (_: ArithmeticException) {
        if (delta < 0) Long.MIN_VALUE else Long.MAX_VALUE
    }

    /**
     * Coordinates size-based rotation across threads and local processes using
     * a sibling `<file>.lock` file. The active log channel is opened inside the
     * lock and closed before releasing it, so Windows renames do not collide
     * with another server process's open handle and POSIX writers always reopen
     * the post-rotation inode.
     *
     * If rotation or lock acquisition fails (for example, a lock wait timeout
     * or interruption, an unreadable or symlink lock/rotation target, or an
     * external non-server Windows reader holding a handle without delete-sharing),
     * the failure is logged and counted in [ROTATION_FAILURE_METRIC], and this
     * method attempts an unlocked fallback append to the active log so a busy
     * or broken lock does not stall or fail the tool call.
     *
     * Known limits of the unlocked fallback:
     * - No append truncates. A partial line left by a failed write stays in place.
     *   The next record starts on a new line when the file does not already end
     *   with a newline, without rewriting bytes that are already there.
     * - If the fallback append itself fails (for example, disk full or the
     *   active log is unwritable), the durable JSONL copy is dropped and
     *   counted in [DURABLE_WRITE_FAILURE_METRIC]. Structured logs, metrics, and
     *   the in-memory ring still retain the entry, and the tool call never fails.
     * - A busy or broken lock does not fail the tool call. The fallback write can
     *   still land on an inode that a concurrent rotation then unlinks. When the
     *   bytes are not visible in the active file or a current rotated sibling
     *   afterwards, that loss is counted in [DURABLE_WRITE_FAILURE_METRIC].
     * - Normal single-record `APPEND` writes do not split mid-line on a local
     *   filesystem unless a partial write occurs.
     * - The in-process lock and the file lock share one wait budget, also capped
     *   by the remaining tool deadline. Queued calls do not each start a fresh wait.
     * - Owner-only permissions are attempted. When they cannot be applied, the
     *   failure is logged and counted in [PERMISSION_FAILURE_METRIC] and the record
     *   is still written.
     * - On a case-insensitive directory, rotated names that differ only by case
     *   are the same archive. Case-sensitive directories keep those names distinct.
     */
    private fun appendWithRotation(target: Path, payload: ByteArray, deadlineNanos: Long) {
        require(!isSymbolicLinkCheck(target)) {
            "Audit file must not be a symbolic link"
        }
        val lockFile = auditLockFile(target)
        val lockChannel = try {
            prepareLockFile(lockFile)
            FileChannel.open(lockFile, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        } catch (error: Exception) {
            recordRotationFailure(target, error)
            appendWithoutLock(target, payload)
            return
        }
        lockChannel.use { channel ->
            val fileLock = try {
                acquireCrossProcessLock(channel, deadlineNanos)
            } catch (interrupted: InterruptedException) {
                recordRotationFailure(target, IOException("Interrupted waiting for durable audit log lock", interrupted))
                // Restore the interrupt flag after the fallback channel write so NIO does not
                // abort the fallback with ClosedByInterruptException.
                try {
                    appendWithoutLock(target, payload)
                } finally {
                    Thread.currentThread().interrupt()
                }
                return
            } catch (error: Exception) {
                recordRotationFailure(target, error)
                appendWithoutLock(target, payload)
                return
            }
            fileLock.use {
                prepareAuditFile(target)
                val currentSize = Files.size(target)
                if (shouldRotate(currentSize, payload.size.toLong())) {
                    runCatching { rotateAuditFiles(target) }
                        .onFailure { error -> recordRotationFailure(target, error) }
                    prepareAuditFile(target)
                }
                appendBytes(target, payload, verifyVisible = false)
            }
        }
    }

    private fun appendWithoutLock(target: Path, payload: ByteArray) {
        try {
            prepareAuditFile(target)
            appendBytes(target, payload, verifyVisible = true)
        } catch (_: NoSuchFileException) {
            // The active path disappeared during preparation or open, including a
            // rename between the exists check and the regular-file check. Recreate
            // once. A symlink or non-regular file still fails closed.
            prepareAuditFile(target)
            appendBytes(target, payload, verifyVisible = true)
        }
    }

    internal fun shouldRotate(currentSize: Long, recordBytes: Long): Boolean {
        val limit = props.audit.maxFileSizeBytes
        if (limit <= 0L || currentSize <= 0L) return false
        return currentSize > limit || recordBytes > limit - currentSize
    }

    private fun rotateAuditFiles(target: Path) {
        val maxFiles = props.audit.maxFiles
        val parent = requireNotNull(target.parent) { "Audit file has no parent directory: $target" }
        val baseName = target.fileName.toString()

        require(!isSymbolicLinkCheck(target)) { "Audit file must not be a symbolic link" }
        require(Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) { "Audit file must be a regular file" }

        val ignoreCase = directoryIgnoresCase(parent)
        for ((_, path) in findExactRotatedFiles(parent, baseName, ignoreCase)) {
            validateRotationTarget(path)
        }
        validateRotationTarget(rotatedFile(target, 1))

        // Drop the oldest in-window archive, and anything beyond it, only when every
        // slot is occupied. A hole means a previous shift already moved keepers up,
        // so archives above that hole stay where they are.
        if ((1..maxFiles).all { slotOccupied(target, it) }) {
            for ((index, path) in findExactRotatedFiles(parent, baseName, ignoreCase)) {
                if (index >= maxFiles) Files.deleteIfExists(path)
            }
        }

        val firstFree = (1..maxFiles).firstOrNull { !slotOccupied(target, it) }
        if (firstFree != null) {
            for (index in firstFree downTo 1) {
                if (slotOccupied(target, index)) continue
                val source = rotationSource(target, parent, baseName, index, ignoreCase) ?: continue
                val destination = rotatedFile(target, index)
                if (sameFile(source, destination)) continue
                moveWithoutReplace(source, destination)
                applyOwnerOnlyPermissions(destination)
            }
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && slotOccupied(target, 1)) {
            throw IOException("Audit rotation could not move the active file without replacing an archive")
        }
    }

    private fun slotOccupied(target: Path, index: Int): Boolean =
        Files.exists(rotatedFile(target, index), LinkOption.NOFOLLOW_LINKS)

    private fun rotationSource(
        target: Path,
        parent: Path,
        baseName: String,
        index: Int,
        ignoreCase: Boolean,
    ): Path? {
        if (index == 1) return target.takeIf { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }
        val listed = findExactRotatedFiles(parent, baseName, ignoreCase).firstOrNull { it.first == index - 1 }?.second
        if (listed != null) return listed
        val configured = rotatedFile(target, index - 1)
        return configured.takeIf { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }
    }

    private fun findExactRotatedFiles(parent: Path, baseName: String, ignoreCase: Boolean): List<Pair<Int, Path>> {
        val matches = mutableListOf<Pair<Int, Path>>()
        Files.list(parent).use { entries ->
            entries.forEach { path ->
                val name = path.fileName?.toString() ?: return@forEach
                val index = parseRotationIndex(baseName, name, ignoreCase) ?: return@forEach
                matches += index to path
            }
        }
        return matches.sortedByDescending { it.first }
    }

    private fun directoryIgnoresCase(parent: Path): Boolean {
        caseInsensitiveDirectory?.let { return it }
        val detected = runCatching {
            val token = "ktm-case-" + java.util.UUID.randomUUID().toString().replace("-", "")
            val created = parent.resolve("$token-a")
            val alias = parent.resolve("$token-A")
            Files.createFile(created)
            try {
                Files.exists(alias, LinkOption.NOFOLLOW_LINKS)
            } finally {
                Files.deleteIfExists(created)
            }
        }.getOrDefault(false)
        caseInsensitiveDirectory = detected
        return detected
    }

    private fun validateRotationTarget(candidate: Path) {
        require(!isSymbolicLinkCheck(candidate)) {
            "Audit rotation target must not be a symbolic link: $candidate"
        }
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            require(Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                "Audit rotation target must be a regular file: $candidate"
            }
        }
    }

    private fun sameFile(source: Path, destination: Path): Boolean =
        try {
            Files.exists(destination, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(source, destination)
        } catch (_: IOException) {
            false
        }

    private fun moveWithoutReplace(source: Path, destination: Path) {
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Refusing to replace existing audit archive $destination")
        }
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, destination)
        }
    }

    private fun acquireCrossProcessLock(channel: FileChannel, deadlineNanos: Long): FileLock {
        while (true) {
            val acquired = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (acquired != null) return acquired
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                throw IOException("Timed out waiting for durable audit log lock")
            }
            Thread.sleep(minOf(5L, (remainingNanos + 999_999L) / 1_000_000L))
        }
    }

    private fun recordRotationFailure(target: Path, error: Throwable) {
        meterRegistry.counter(ROTATION_FAILURE_METRIC).increment()
        log.error(
            "Unable to rotate durable audit file '{}'; continuing to append to current file: {}",
            target,
            error.message,
        )
    }

    private fun appendBytes(target: Path, payload: ByteArray, verifyVisible: Boolean) {
        val bytes = if (endsWithNewline(target)) payload else byteArrayOf('\n'.code.toByte()) + payload
        openAppendChannel(target).use { channel ->
            if (verifyVisible && channelLooksStale(target, channel)) {
                throw NoSuchFileException(target.toString())
            }
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                val count = channel.write(buffer)
                if (count <= 0) throw IOException("Audit file channel made no write progress")
            }
            channel.force(false)
            if (verifyVisible && !runCatching { payloadVisible(target, bytes) }.getOrDefault(false)) {
                meterRegistry.counter(DURABLE_WRITE_FAILURE_METRIC).increment()
                log.error(
                    "Unlocked audit append is not present in '{}' or its rotated files; the durable copy was lost during rotation",
                    target,
                )
            }
        }
    }

    /** True when the open channel is not the file currently named by [target]. */
    private fun channelLooksStale(target: Path, channel: FileChannel): Boolean {
        val pathSize = runCatching { Files.size(target) }.getOrNull() ?: return false
        val channelSize = runCatching { channel.size() }.getOrNull() ?: return false
        return pathSize != channelSize
    }

    private fun endsWithNewline(target: Path): Boolean = try {
        val size = Files.size(target)
        if (size <= 0L) true
        else FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val buf = ByteBuffer.allocate(1)
            channel.read(buf, size - 1) == 1 && buf.get(0) == '\n'.code.toByte()
        }
    } catch (_: IOException) {
        true
    }

    private fun payloadVisible(target: Path, payload: ByteArray): Boolean {
        if (payload.isEmpty() || fileContains(target, payload)) return true
        val parent = target.parent ?: return false
        val baseName = target.fileName?.toString() ?: return false
        val ignoreCase = directoryIgnoresCase(parent)
        return Files.list(parent).use { stream ->
            stream.anyMatch { path ->
                val name = path.fileName?.toString() ?: return@anyMatch false
                parseRotationIndex(baseName, name, ignoreCase) != null && fileContains(path, payload)
            }
        }
    }

    private fun fileContains(path: Path, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        val lps = IntArray(needle.size)
        var length = 0
        var index = 1
        while (index < needle.size) {
            if (needle[index] == needle[length]) lps[index++] = ++length
            else if (length > 0) length = lps[length - 1]
            else lps[index++] = 0
        }
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            if (channel.size() < needle.size) return false
            val buf = ByteBuffer.allocate(64 * 1024)
            var matched = 0
            while (true) {
                buf.clear()
                val read = channel.read(buf)
                if (read <= 0) return false
                buf.flip()
                while (buf.hasRemaining()) {
                    val byte = buf.get()
                    while (matched > 0 && needle[matched] != byte) matched = lps[matched - 1]
                    if (needle[matched] == byte) matched++
                    if (matched == needle.size) return true
                }
            }
        }
    }

    private fun prepareAuditFile(target: Path) {
        prepareRegularOwnerOnlyFile(target, "Audit file")
    }

    private fun prepareLockFile(lockFile: Path) {
        prepareRegularOwnerOnlyFile(lockFile, "Audit lock file")
    }

    private fun prepareRegularOwnerOnlyFile(path: Path, label: String) {
        require(!isSymbolicLinkCheck(path)) {
            "$label must not be a symbolic link"
        }
        if (readNoFollow(path) == null) {
            try {
                val ownerOnly = PosixFilePermissions.asFileAttribute(OWNER_READ_WRITE)
                runCatching { Files.createFile(path, ownerOnly) }
                    .recoverCatching { Files.createFile(path) }
                    .getOrThrow()
            } catch (_: FileAlreadyExistsException) {
                // Another process created the file concurrently.
            }
        }
        require(!isSymbolicLinkCheck(path)) {
            "$label must not be a symbolic link"
        }
        val attrs = readNoFollow(path) ?: throw NoSuchFileException(path.toString())
        require(!attrs.isSymbolicLink) { "$label must not be a symbolic link" }
        require(attrs.isRegularFile) { "$label must be a regular file" }
        applyOwnerOnlyPermissions(path)
    }

    private fun readNoFollow(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun applyOwnerOnlyPermissions(path: Path) {
        val failure = runCatching { ownerOnlyRestriction(path) }.exceptionOrNull() ?: return
        meterRegistry.counter(PERMISSION_FAILURE_METRIC).increment()
        log.error(
            "Unable to restrict audit file '{}' to its owner; continuing: {}",
            path,
            failure.message,
        )
    }

    private fun restrictToOwner(path: Path) {
        val posix = Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        if (posix != null) {
            if (posix.readAttributes().permissions() != OWNER_READ_WRITE) {
                posix.setPermissions(OWNER_READ_WRITE)
            }
            return
        }
        val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) ?: return
        val owner = acl.owner
        val current = acl.acl
        val alreadyOwnerOnly = current.isNotEmpty() && current.all {
            it.type() == AclEntryType.ALLOW && it.principal() == owner
        }
        if (!alreadyOwnerOnly) {
            acl.acl = listOf(
                AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(*AclEntryPermission.entries.toTypedArray())
                    .build(),
            )
        }
    }

    private data class InvocationScope(
        val toolName: String,
        var recorded: Boolean = false,
    )
}

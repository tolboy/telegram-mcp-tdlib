package dev.telegrammcp.server.service

import dev.telegrammcp.server.client.McpCallCancellation
import dev.telegrammcp.server.client.TelegramAccountContext
import dev.telegrammcp.server.client.ToolCallDeadline
import dev.telegrammcp.server.config.AntiSpamProperties
import dev.telegrammcp.server.config.AntiSpamProperties.RuleProps
import dev.telegrammcp.server.exception.AntiSpamException
import dev.telegrammcp.server.exception.EntityNotFoundException
import dev.telegrammcp.server.exception.InvalidToolInputException
import dev.telegrammcp.server.exception.TelegramTimeoutException
import dev.telegrammcp.server.model.EntityIdentifier
import dev.telegrammcp.server.tool.ToolNumbers
import dev.telegrammcp.server.tool.media.SendAlbumTool
import dev.telegrammcp.server.util.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * Global anti-spam / rate-limiting guard for any tool that mutates the
 * connected Telegram account.
 *
 * Goals:
 *  - Prevent an MCP host (or any caller) from triggering Telegram's own
 *    anti-spam (FLOOD_WAIT, account locks) by capping how often we do
 *    "human-ish" actions.
 *  - Detect duplicate broadcasts (same text to same chat) within a short
 *    window — a common abuse pattern.
 *  - Apply tighter limits to **external** chats (anything outside
 *    [AntiSpamProperties.internalChatIds], i.e. not an explicitly trusted internal chat).
 *
 * The guard is invoked from [OperationGuardService.checkPermission] after
 * read-only and confirmation checks pass, so every tool that calls the
 * operation guard inherits anti-spam protection without per-tool wiring.
 *
 * Throttled events accumulate in an in-memory queue that
 * [AntiSpamNotifier] drains and digests into a single message back to the
 * admin chat.
 */
@Service
class AntiSpamGuardService @Autowired constructor(
    private val props: AntiSpamProperties,
    private val meterRegistry: MeterRegistry,
    private val policy: AntiSpamPolicyService,
    private val accountContext: TelegramAccountContext? = null,
    private val entityResolver: EntityResolverService? = null,
    private val platformPaths: PlatformPaths? = null,
) {

    private val log = StructuredLogger.forClass<AntiSpamGuardService>()

    private var clock: Clock = Clock.systemUTC()
    private var maxActiveWindowsPerTool: Int = DEFAULT_MAX_ACTIVE_WINDOWS_PER_TOOL
    private var maxActiveDedupPerTool: Int = DEFAULT_MAX_ACTIVE_DEDUP_PER_TOOL
    private var maxTrackedToolsPerAccount: Int = DEFAULT_MAX_TRACKED_TOOLS_PER_ACCOUNT
    private var sweepIntervalMs: Long = DEFAULT_SWEEP_INTERVAL_MS

    private val dailySendStore: AntiSpamDailySendStore? = if (props.enabled && props.globalDailySendCap > 0) {
        val paths = requireNotNull(platformPaths) {
            "PlatformPaths is required when anti-spam.global-daily-send-cap is enabled"
        }
        AntiSpamDailySendStore(paths)
    } else {
        null
    }

    init {
        if (!props.enabled && props.globalDailySendCap > 0) {
            log.warn(
                "Anti-spam guard is disabled (anti-spam.enabled=false), so anti-spam.global-daily-send-cap={} is inactive",
                props.globalDailySendCap,
            )
        }
    }

    internal constructor(
        props: AntiSpamProperties,
        meterRegistry: MeterRegistry,
        policy: AntiSpamPolicyService,
        accountContext: TelegramAccountContext? = null,
        entityResolver: EntityResolverService? = null,
        platformPaths: PlatformPaths? = null,
        clock: Clock,
        maxActiveWindowsPerTool: Int = DEFAULT_MAX_ACTIVE_WINDOWS_PER_TOOL,
        maxActiveDedupPerTool: Int = DEFAULT_MAX_ACTIVE_DEDUP_PER_TOOL,
        maxTrackedToolsPerAccount: Int = DEFAULT_MAX_TRACKED_TOOLS_PER_ACCOUNT,
        sweepIntervalMs: Long = DEFAULT_SWEEP_INTERVAL_MS,
    ) : this(props, meterRegistry, policy, accountContext, entityResolver, platformPaths) {
        this.clock = clock
        this.maxActiveWindowsPerTool = maxActiveWindowsPerTool
        this.maxActiveDedupPerTool = maxActiveDedupPerTool
        this.maxTrackedToolsPerAccount = maxTrackedToolsPerAccount
        this.sweepIntervalMs = sweepIntervalMs
    }

    /** Built-in rules — overridable from configuration via [AntiSpamProperties.rules]. */
    private val builtInRules: Map<String, RuleProps> = mapOf(
        // ─── Heavy chat-shape mutations: very tight ────────────────────────
        "create_channel" to RuleProps(
            maxOps = 1, windowMs = 60_000L,
            maxOpsExternal = 1, windowMsExternal = 60_000L,
            dailyMax = 5,
        ),
        "create_supergroup" to RuleProps(
            maxOps = 1, windowMs = 60_000L,
            dailyMax = 5,
        ),
        "create_group" to RuleProps(
            maxOps = 1, windowMs = 60_000L,
            dailyMax = 5,
        ),
        "create_topic" to RuleProps(
            maxOps = 5, windowMs = 60_000L,
            keyField = "chat_id",
            dailyMax = 50,
        ),
        "set_forum_topics_enabled" to RuleProps(
            maxOps = 5, windowMs = 60_000L,
            keyField = "chat_id",
        ),

        // ─── Photo / title changes: per-chat throttle ──────────────────────
        "edit_chat_photo" to RuleProps(maxOps = 2, windowMs = 60_000L, keyField = "chat_id"),
        "delete_chat_photo" to RuleProps(maxOps = 2, windowMs = 60_000L, keyField = "chat_id"),
        "edit_chat_title" to RuleProps(maxOps = 3, windowMs = 60_000L, keyField = "chat_id"),
        "set_profile_photo" to RuleProps(maxOps = 2, windowMs = 60_000L, dailyMax = 10),
        "delete_profile_photo" to RuleProps(maxOps = 2, windowMs = 60_000L, dailyMax = 10),
        "update_profile" to RuleProps(maxOps = 2, windowMs = 60_000L, dailyMax = 10),

        // ─── Joining / subscribing: classic spam vector ────────────────────
        "join_chat_by_link" to RuleProps(maxOps = 5, windowMs = 60 * 60_000L, dailyMax = 30),
        "subscribe_public_channel" to RuleProps(maxOps = 5, windowMs = 60 * 60_000L, dailyMax = 30),
        "leave_chat" to RuleProps(maxOps = 5, windowMs = 60_000L, dailyMax = 50),
        "invite_to_group" to RuleProps(maxOps = 5, windowMs = 60_000L, keyField = "chat_id", dailyMax = 50),

        // ─── Messaging: per-chat with duplicate detection ──────────────────
        "send_message" to RuleProps(
            maxOps = 30, windowMs = 60_000L,
            maxOpsExternal = 6, windowMsExternal = 60_000L,
            keyField = "chat_id",
            dedupTextField = "text", dedupWindowMs = 60_000L,
        ),
        "reply_to_message" to RuleProps(
            maxOps = 30, windowMs = 60_000L,
            maxOpsExternal = 6, windowMsExternal = 60_000L,
            keyField = "chat_id",
            dedupTextField = "text", dedupWindowMs = 60_000L,
        ),
        "schedule_message" to RuleProps(
            maxOps = 30, windowMs = 60_000L,
            maxOpsExternal = 6, windowMsExternal = 60_000L,
            keyField = "chat_id",
            dedupTextField = "text", dedupWindowMs = 60_000L,
        ),
        // Rescheduling edits an existing scheduled message (no text payload), so
        // internal chats match edit_message (20/min) while external chats stay as
        // tight as send_message/schedule_message (6/min) because rescheduling can
        // pull messages forward to fire immediately or add repetition and issues
        // multiple TDLib RPCs per call.
        "reschedule_message" to RuleProps(
            maxOps = 20, windowMs = 60_000L,
            maxOpsExternal = 6, windowMsExternal = 60_000L,
            keyField = "chat_id",
        ),
        "edit_message" to RuleProps(
            maxOps = 20, windowMs = 60_000L,
            keyField = "chat_id",
        ),
        "forward_message" to RuleProps(
            maxOps = 20, windowMs = 60_000L,
            maxOpsExternal = 5, windowMsExternal = 60_000L,
            keyField = "to_chat_id",
        ),
        "send_file" to RuleProps(
            maxOps = 10, windowMs = 60_000L,
            maxOpsExternal = 3, windowMsExternal = 60_000L,
            keyField = "chat_id",
        ),
        "send_voice" to RuleProps(
            maxOps = 10, windowMs = 60_000L,
            maxOpsExternal = 3, windowMsExternal = 60_000L,
            keyField = "chat_id",
        ),
        "translate_message" to RuleProps(maxOps = 10, windowMs = 60_000L, dailyMax = 100),
        "prepare_reply" to RuleProps(maxOps = 10, windowMs = 60_000L, dailyMax = 100),
        "summarize_message" to RuleProps(maxOps = 10, windowMs = 60_000L, dailyMax = 100),
        "transcribe_voice_note" to RuleProps(
            maxOps = 6, windowMs = 60_000L,
            keyField = "chat_id",
            dailyMax = 60,
        ),
        "send_sticker" to RuleProps(
            maxOps = 15, windowMs = 60_000L,
            maxOpsExternal = 5, windowMsExternal = 60_000L,
            keyField = "chat_id",
        ),
        "send_album" to RuleProps(
            maxOps = 5, windowMs = 60_000L,
            maxOpsExternal = 2, windowMsExternal = 60_000L,
            keyField = "chat_id",
        ),
        "send_location" to RuleProps(
            maxOps = 10, windowMs = 60_000L,
            maxOpsExternal = 3, windowMsExternal = 60_000L,
            keyField = "chat_id",
        ),
        "send_venue" to RuleProps(
            maxOps = 10, windowMs = 60_000L,
            maxOpsExternal = 3, windowMsExternal = 60_000L,
            keyField = "chat_id",
        ),
        "send_contact" to RuleProps(
            maxOps = 10, windowMs = 60_000L,
            maxOpsExternal = 3, windowMsExternal = 60_000L,
            keyField = "chat_id",
        ),
        // A typing status sends no message and expires after about five seconds.
        "send_chat_action" to RuleProps(maxOps = 30, windowMs = 60_000L, keyField = "chat_id"),
        "send_reaction" to RuleProps(maxOps = 30, windowMs = 60_000L, keyField = "chat_id"),
        "remove_reaction" to RuleProps(maxOps = 30, windowMs = 60_000L, keyField = "chat_id"),
        "create_poll" to RuleProps(maxOps = 5, windowMs = 60_000L, keyField = "chat_id"),
        "delete_message" to RuleProps(maxOps = 30, windowMs = 60_000L, keyField = "chat_id"),
        "pin_message" to RuleProps(maxOps = 5, windowMs = 60_000L, keyField = "chat_id"),
        "unpin_message" to RuleProps(maxOps = 5, windowMs = 60_000L, keyField = "chat_id"),
        "unpin_all_messages" to RuleProps(maxOps = 2, windowMs = 60_000L, keyField = "chat_id", dailyMax = 20),
        // Bulk history wipe of one member: kept far tighter than single deletes.
        "delete_messages_by_sender" to RuleProps(maxOps = 3, windowMs = 60_000L, keyField = "chat_id", dailyMax = 30),

        // ─── Contact / user management ─────────────────────────────────────
        "add_contact" to RuleProps(maxOps = 5, windowMs = 60_000L, dailyMax = 50),
        "delete_contact" to RuleProps(maxOps = 10, windowMs = 60_000L, dailyMax = 100),
        "block_user" to RuleProps(maxOps = 5, windowMs = 60_000L, dailyMax = 30),
        "unblock_user" to RuleProps(maxOps = 5, windowMs = 60_000L, dailyMax = 30),
        "ban_user" to RuleProps(maxOps = 5, windowMs = 60_000L, keyField = "chat_id", dailyMax = 50),
        "unban_user" to RuleProps(maxOps = 5, windowMs = 60_000L, keyField = "chat_id", dailyMax = 50),
        "promote_admin" to RuleProps(maxOps = 5, windowMs = 60_000L, keyField = "chat_id", dailyMax = 50),
        "demote_admin" to RuleProps(maxOps = 5, windowMs = 60_000L, keyField = "chat_id", dailyMax = 50),
        "process_join_request" to RuleProps(maxOps = 30, windowMs = 60_000L, keyField = "chat_id", dailyMax = 500),

        // ─── Cheap state toggles: loose ────────────────────────────────────
        "mark_as_read" to RuleProps(maxOps = 60, windowMs = 60_000L),
        "archive_chat" to RuleProps(maxOps = 30, windowMs = 60_000L),
        "unarchive_chat" to RuleProps(maxOps = 30, windowMs = 60_000L),
        "mute_chat" to RuleProps(maxOps = 30, windowMs = 60_000L),
        "unmute_chat" to RuleProps(maxOps = 30, windowMs = 60_000L),
        "save_draft" to RuleProps(maxOps = 60, windowMs = 60_000L),
        "clear_draft" to RuleProps(maxOps = 60, windowMs = 60_000L),
        "press_inline_button" to RuleProps(maxOps = 30, windowMs = 60_000L),
        "get_invite_link" to RuleProps(maxOps = 10, windowMs = 60_000L, keyField = "chat_id"),

        // ─── Read tools: exempt — they don't trip Telegram's anti-spam ─────
        "get_me" to RuleProps(exempt = true),
        "get_chat" to RuleProps(exempt = true),
        "list_chats" to RuleProps(exempt = true),
        "get_history" to RuleProps(exempt = true),
        "wait_for_changes" to RuleProps(exempt = true),
        "wait_for_settled_messages" to RuleProps(exempt = true),
        "get_messages" to RuleProps(exempt = true),
        "search_messages" to RuleProps(exempt = true),
        "search_global" to RuleProps(exempt = true),
        "search_public_chats" to RuleProps(exempt = true),
        "get_message_context" to RuleProps(exempt = true),
        "list_topics" to RuleProps(exempt = true),
        "list_contacts" to RuleProps(exempt = true),
        "list_drafts" to RuleProps(exempt = true),
        "get_drafts" to RuleProps(exempt = true),
        "list_inline_buttons" to RuleProps(exempt = true),
        "resolve_username" to RuleProps(exempt = true),
        "search_contacts" to RuleProps(exempt = true),
        "get_user_status" to RuleProps(exempt = true),
        "get_last_interaction" to RuleProps(exempt = true),
        "get_participants" to RuleProps(exempt = true),
        "get_pinned_messages" to RuleProps(exempt = true),
        "get_message_reactions" to RuleProps(exempt = true),
        "get_admins" to RuleProps(exempt = true),
        "get_banned_users" to RuleProps(exempt = true),
        "get_blocked_users" to RuleProps(exempt = true),
        "get_user_photos" to RuleProps(exempt = true),
        "get_recent_actions" to RuleProps(exempt = true),
        "list_join_requests" to RuleProps(exempt = true),
        "get_chat_statistics" to RuleProps(exempt = true),
        "get_sticker_sets" to RuleProps(exempt = true),
        "get_media_info" to RuleProps(exempt = true),
        "download_media" to RuleProps(exempt = true),
        "message_from_link" to RuleProps(exempt = true),
        "register_internal_chat" to RuleProps(exempt = true),

        // ─── Public-search read-only tools — exempt ───────────────────────
        "discover_public_chats" to RuleProps(exempt = true),
        "search_public_messages" to RuleProps(exempt = true),
    )

    /**
     * Per-account quota state. Map updates only pin/release a reference-counted
     * [AccountQuotaState]; admission checks, durable cap updates, and commits
     * run under the account's own [ReentrantLock] with deadline/cancellation
     * awareness so slow storage on one account never blocks another.
     */
    private val statesByAccount = ConcurrentHashMap<String, AccountQuotaState>()

    /** Timestamp of the last global idle-state sweep across all accounts. */
    private val lastGlobalSweepMs = AtomicLong(Long.MIN_VALUE)

    /** Internal chats are account-scoped; a numeric Telegram chat ID may recur across sessions. */
    private val internalChatIdsByAccount = ConcurrentHashMap<String, MutableSet<Long>>().apply {
        put("default", ConcurrentHashMap.newKeySet<Long>().also { it.addAll(props.internalChatIds) })
    }

    /** Pending throttle events are drained only by the account that produced them. */
    private val pendingEventsByAccount = ConcurrentHashMap<String, ConcurrentLinkedDeque<ThrottleEvent>>()

    /** Bypass flag (per-thread) — set by trusted callers (e.g. AntiSpamNotifier). */
    private val bypass: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    /** Adds a chat ID to the internal allow-list at runtime. */
    fun registerInternalChat(chatId: Long, account: String = currentAccountLabel()) {
        internalChatIdsByAccount.computeIfAbsent(account) { ConcurrentHashMap.newKeySet() }.add(chatId)
        log.info("Anti-spam: chat {} registered as internal admin context for account '{}'", chatId, account)
    }

    /** Whether a chat ID is currently in the internal allow-list. */
    fun isInternalChat(chatId: Long, account: String = currentAccountLabel()): Boolean =
        chatId in internalChatIdsByAccount[account].orEmpty()

    fun internalChatIds(account: String = currentAccountLabel()): Set<Long> =
        internalChatIdsByAccount[account].orEmpty().toSet()

    /**
     * Runs [block] with anti-spam disabled for the current thread.
     * Used by the digest notifier to avoid recursive throttling of its own
     * admin-notification messages.
     */
    fun <T> withBypass(block: () -> T): T {
        val prior = bypass.get()
        bypass.set(true)
        return try {
            block()
        } finally {
            bypass.set(prior)
        }
    }

    /**
     * Pulls the next batch of throttle events for digest notification.
     * Removed events are not retained.
     */
    fun popPendingEvents(account: String, maxEvents: Int): List<ThrottleEvent> {
        val pendingEvents = pendingEventsByAccount[account] ?: return emptyList()
        val out = ArrayList<ThrottleEvent>(maxEvents.coerceAtLeast(0))
        var i = 0
        while (i < maxEvents) {
            val event = pendingEvents.pollFirst() ?: break
            out.add(event)
            i++
        }
        return out
    }

    /** Backwards-compatible default-account view for single-account callers. */
    fun popPendingEvents(maxEvents: Int): List<ThrottleEvent> = popPendingEvents("default", maxEvents)

    /**
     * Verifies that [toolName] with [arguments] is allowed by anti-spam policy.
     * Atomically evaluates daily cap, sliding window, and duplicate detection,
     * committing quota only when every check passes; throws [AntiSpamException]
     * without consuming quota otherwise.
     */
    fun check(toolName: String, arguments: Map<String, Any>) {
        if (!props.enabled || bypass.get()) return

        val rule = effectiveRule(toolName)
        val globalSendCost = if (dailySendStore != null) messageCost(toolName, arguments) else 0
        if (rule.exempt && globalSendCost == 0) return

        // Resolve target chat outside any lock so network lookups never block
        // concurrent quota checks.
        val account = currentAccountLabel()
        val target = resolveTarget(toolName, arguments, rule)
        val external = !isInternalTarget(account, target.chatId)

        val maxOps = if (external) rule.maxOpsExternal ?: rule.maxOps else rule.maxOps
        val windowMs = if (external) rule.windowMsExternal ?: rule.windowMs else rule.windowMs
        val scope = if (external) "ext" else "int"
        val destination = destinationField(toolName)
        val key = target.key
        // A destination id already implies internal or external. Any other key
        // (a configured from_chat_id, for example) needs the scope in the key,
        // or the shorter window prune erases the longer one's timestamps.
        val windowSubKey = when {
            rule.keyField != null && rule.keyField == destination && key != null -> key
            rule.keyField != null && key != null && rule.keyField !in CHAT_TARGET_FIELDS -> "$scope|$key"
            rule.maxOpsExternal != null || rule.windowMsExternal != null -> "$scope|*"
            else -> "*"
        }
        val dedupKey = if (!rule.exempt && rule.dedupTextField != null) {
            val text = arguments[rule.dedupTextField]?.toString()
            if (!text.isNullOrEmpty()) "${target.key ?: "*"}|${sha256Hex(text)}" else null
        } else {
            null
        }

        val sweepInstant = clock.instant()
        maybeGlobalSweep(sweepInstant.toEpochMilli(), sweepInstant.atOffset(ZoneOffset.UTC).toLocalDate())

        var rejection: Rejection? = null
        var decisionInstant: Instant = sweepInstant
        var accountDay: LocalDate? = null

        val accountState = pinAccount(account)
        try {
            acquireAccountLock(accountState.lock)
            try {
                // Read clock AFTER acquiring the per-account lock.
                val checkInstant = clock.instant()
                val checkNow = checkInstant.toEpochMilli()
                val checkToday = checkInstant.atOffset(ZoneOffset.UTC).toLocalDate()
                decisionInstant = checkInstant

                // 1-3. Read-only in-memory limit checks (zero mutations before
                //      durable cap persistence, so timeouts/failures leave live
                //      buckets untouched).
                if (!rule.exempt) {
                    rejection = evaluateLimitsReadOnly(
                        accountState = accountState,
                        toolName = toolName,
                        rule = rule,
                        windowSubKey = windowSubKey,
                        dedupKey = dedupKey,
                        maxOps = maxOps,
                        windowMs = windowMs,
                        external = external,
                        now = checkNow,
                        today = checkToday,
                    )
                }

                // 4. Account-wide daily outgoing message cap (still atomic under
                //    this account's lock, never holding a ConcurrentHashMap bin).
                if (rejection == null && globalSendCost > 0) {
                    val store = dailySendStore!!
                    try {
                        when (val result = store.tryConsume(account, clock, globalSendCost, props.globalDailySendCap)) {
                            is AntiSpamDailySendStore.ConsumeResult.Admitted ->
                                accountDay = result.timestamp.atOffset(ZoneOffset.UTC).toLocalDate()
                            is AntiSpamDailySendStore.ConsumeResult.Rejected -> {
                                val cap = props.globalDailySendCap
                                val detail = if (globalSendCost > 1) {
                                    "account-wide daily send cap ($cap/day) reached " +
                                        "(request requires $globalSendCost messages, ${result.remaining} remaining)"
                                } else {
                                    "account-wide daily send cap ($cap/day) reached"
                                }
                                val rejectedDay = result.timestamp.atOffset(ZoneOffset.UTC).toLocalDate()
                                decisionInstant = result.timestamp
                                rejection = Rejection(detail, millisUntilNextUtcMidnight(result.timestamp, rejectedDay))
                            }
                        }
                    } catch (error: AntiSpamDailySendStore.DailySendStoreException) {
                        log.warn(
                            "Anti-spam account-wide daily send store failure for account '{}': {}",
                            account,
                            error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName,
                        )
                        decisionInstant = clock.instant()
                        rejection = Rejection(error.message, null)
                    }
                }

                // 5. Atomic commit: only reached when every check (including durable
                //    global cap) passes. Window and duplicate timestamps are read
                //    after the disk write so a slow write does not age them out.
                //    The per-tool daily counter uses the account cap's UTC day when
                //    that cap was charged, so the two counters share one date.
                if (rejection == null && !rule.exempt) {
                    val committedAt = clock.instant()
                    commitAdmitted(
                        accountState = accountState,
                        toolName = toolName,
                        rule = rule,
                        windowSubKey = windowSubKey,
                        dedupKey = dedupKey,
                        windowMs = windowMs,
                        commitInstant = committedAt,
                        accountingDay = accountDay ?: committedAt.atOffset(ZoneOffset.UTC).toLocalDate(),
                    )
                }
            } finally {
                accountState.lock.unlock()
            }
        } catch (timeout: TelegramTimeoutException) {
            timeout.admissionFailed = true
            throw timeout
        } finally {
            releaseAccount(account, accountState)
        }

        rejection?.let { denied ->
            rejectAndRecord(account, toolName, target.chatId, denied.reason, denied.retryAfterMs, external, decisionInstant)
        }

        meterRegistry.counter(
            "mcp.antispam.allowed",
            "tool", toolName,
            "scope", scope,
        ).increment()
    }

    private fun pinAccount(account: String): AccountQuotaState =
        statesByAccount.compute(account) { _, existing ->
            (existing ?: AccountQuotaState()).also { it.activeWaiters++ }
        }!!

    private fun pinExistingAccount(account: String): AccountQuotaState? =
        statesByAccount.computeIfPresent(account) { _, existing ->
            existing.activeWaiters++
            existing
        }

    private fun releaseAccount(account: String, state: AccountQuotaState) {
        statesByAccount.computeIfPresent(account) { _, current ->
            if (current === state) {
                current.activeWaiters--
                if (current.isIdle()) null else current
            } else {
                current
            }
        }
    }

    private fun acquireAccountLock(lock: ReentrantLock) {
        val started = System.nanoTime()
        while (true) {
            McpCallCancellation.throwIfLocalWait("anti-spam-guard")
            val remaining = ToolCallDeadline.remainingNanos() ?: Long.MAX_VALUE
            if (remaining <= 0L) {
                throw TelegramTimeoutException(
                    "anti-spam-guard",
                    TelegramTimeoutException.Reason.TOOL_DEADLINE,
                    requestSent = false,
                    retryable = !ToolCallDeadline.writeDispatched(),
                    waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                ).apply { healthFailure = false }
            }
            val slice = minOf(remaining, LOCK_POLL_SLICE_NANOS)
            val acquired = try {
                lock.tryLock(slice, TimeUnit.NANOSECONDS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                McpCallCancellation.throwIfLocalWait("anti-spam-guard")
                throw TelegramTimeoutException(
                    "anti-spam-guard",
                    TelegramTimeoutException.Reason.LOCAL_CANCEL,
                    requestSent = false,
                    retryable = !ToolCallDeadline.writeDispatched(),
                    waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                    cause = interrupted,
                ).apply { healthFailure = false }
            }
            if (acquired) return
        }
    }

    private fun evaluateLimitsReadOnly(
        accountState: AccountQuotaState,
        toolName: String,
        rule: RuleProps,
        windowSubKey: String,
        dedupKey: String?,
        maxOps: Int,
        windowMs: Long,
        external: Boolean,
        now: Long,
        today: LocalDate,
    ): Rejection? {
        val toolState = accountState.tools[toolName]

        // 1. Per-tool daily cap (isolated per account and tool; resets on UTC day boundary).
        if (rule.dailyMax > 0) {
            val currentDaily = toolState?.dailyCountOn(today) ?: 0L
            if (currentDaily >= rule.dailyMax) {
                return Rejection("daily limit ${rule.dailyMax}/day reached", null)
            }
        }

        // 2. Sliding window (read-only; fail-closed if active table is full).
        if (maxOps <= 0) {
            return Rejection(
                "rate limit $maxOps ops per ${windowMs / 1000}s" +
                    if (external) " (external)" else "",
                windowMs.coerceAtLeast(1L),
            )
        }

        val bucket = toolState?.windows?.get(windowSubKey)
        val activeInBucket = bucket?.countActive(now, windowMs) ?: 0
        if (activeInBucket >= maxOps) {
            val oldest = bucket!!.oldestActive(now, windowMs) ?: now
            val retryAfterMs = (windowMs - (now - oldest)).coerceAtLeast(1L)
            return Rejection(
                "rate limit $maxOps ops per ${windowMs / 1000}s" +
                    if (external) " (external)" else "",
                retryAfterMs,
            )
        }

        if (toolState == null && accountState.tools.size >= maxTrackedToolsPerAccount) {
            val activeTools = accountState.tools.count { (trackedTool, trackedState) ->
                !isToolIdleAt(trackedTool, trackedState, now, today)
            }
            if (activeTools >= maxTrackedToolsPerAccount) {
                return Rejection(
                    "rate limit state capacity reached",
                    earliestAccountRetryAfterMs(accountState, now, today),
                )
            }
        } else if (toolState != null && bucket == null && toolState.windows.size >= maxActiveWindowsPerTool) {
            val activeWindows = toolState.windows.values.count { it.hasActiveForSweep(now) }
            if (activeWindows >= maxActiveWindowsPerTool) {
                return Rejection(
                    "rate limit active-target capacity reached",
                    earliestWindowRetryAfterMs(toolState, now),
                )
            }
        }

        // 3. Duplicate detection (read-only; fail-closed if active table is full).
        if (dedupKey != null) {
            val previous = toolState?.dedup?.get(dedupKey)
            if (previous != null && now - previous.lastSeenMs < rule.dedupWindowMs) {
                val retryAfterMs = (rule.dedupWindowMs - (now - previous.lastSeenMs)).coerceAtLeast(1L)
                return Rejection(
                    "duplicate text within ${rule.dedupWindowMs / 1000}s",
                    retryAfterMs,
                )
            }
            if (previous == null && toolState != null && toolState.dedup.size >= maxActiveDedupPerTool) {
                val activeDedup = toolState.dedup.values.count { entry ->
                    now - entry.lastSeenMs < maxOf(entry.dedupWindowMs, rule.dedupWindowMs)
                }
                if (activeDedup >= maxActiveDedupPerTool) {
                    return Rejection(
                        "duplicate-detection capacity reached",
                        earliestDedupRetryAfterMs(toolState, rule, now),
                    )
                }
            }
        }

        return null
    }

    private fun commitAdmitted(
        accountState: AccountQuotaState,
        toolName: String,
        rule: RuleProps,
        windowSubKey: String,
        dedupKey: String?,
        windowMs: Long,
        commitInstant: Instant,
        accountingDay: LocalDate,
    ) {
        val now = commitInstant.toEpochMilli()
        val today = commitInstant.atOffset(ZoneOffset.UTC).toLocalDate()

        if (accountState.lastSweepMs == Long.MIN_VALUE) {
            accountState.lastSweepMs = now
        } else if (now - accountState.lastSweepMs >= sweepIntervalMs ||
            (toolName !in accountState.tools && accountState.tools.size >= maxTrackedToolsPerAccount)
        ) {
            sweepAccount(accountState, now, today)
        }

        val state = accountState.tools.computeIfAbsent(toolName) { ToolQuotaState() }
        if ((windowSubKey !in state.windows && state.windows.size >= maxActiveWindowsPerTool) ||
            (dedupKey != null && dedupKey !in state.dedup && state.dedup.size >= maxActiveDedupPerTool)
        ) {
            sweepTool(toolName, state, now, today)
        }

        val bucket = state.windows.computeIfAbsent(windowSubKey) { WindowBucket(windowMs = windowMs) }
        bucket.pruneForCheck(now, windowMs)
        bucket.windowMs = windowMs
        bucket.timestamps.addLast(now)

        if (dedupKey != null) {
            state.dedup[dedupKey] = DedupEntry(lastSeenMs = now, dedupWindowMs = rule.dedupWindowMs)
        }
        if (rule.dailyMax > 0) {
            // A newer stored day keeps its date and count if the clock went backwards.
            // [accountingDay] matches the account-wide cap when that cap was charged.
            state.dailyCount = state.dailyCountOn(accountingDay) + 1L
            if (state.dailyDate?.isBefore(accountingDay) != false) state.dailyDate = accountingDay
        }
    }

    /** Evicts all expired windows, duplicate entries, and stale daily counters across all accounts. */
    internal fun evictIdle() {
        val nowInstant = clock.instant()
        sweepAll(nowInstant.toEpochMilli(), nowInstant.atOffset(ZoneOffset.UTC).toLocalDate())
    }

    internal fun trackedWindowCount(): Int = sumAcrossAccounts { accountState ->
        accountState.tools.values.sumOf { it.windows.size }
    }

    internal fun trackedDedupCount(): Int = sumAcrossAccounts { accountState ->
        accountState.tools.values.sumOf { it.dedup.size }
    }

    internal fun trackedDailyCounterCount(): Int = sumAcrossAccounts { accountState ->
        accountState.tools.values.count { it.dailyCount > 0L }
    }

    internal fun trackedAccountCount(): Int = statesByAccount.size

    private fun sumAcrossAccounts(selector: (AccountQuotaState) -> Int): Int {
        var total = 0
        for (account in statesByAccount.keys.toList()) {
            val state = pinExistingAccount(account) ?: continue
            try {
                state.lock.lock()
                try {
                    total += selector(state)
                } finally {
                    state.lock.unlock()
                }
            } finally {
                releaseAccount(account, state)
            }
        }
        return total
    }

    private fun maybeGlobalSweep(now: Long, today: LocalDate) {
        val last = lastGlobalSweepMs.get()
        if (last == Long.MIN_VALUE) {
            lastGlobalSweepMs.compareAndSet(Long.MIN_VALUE, now)
            return
        }
        if (now - last < sweepIntervalMs) return
        if (lastGlobalSweepMs.compareAndSet(last, now)) {
            sweepAll(now, today)
        }
    }

    private fun sweepAll(now: Long, today: LocalDate) {
        for (account in statesByAccount.keys.toList()) {
            val state = pinExistingAccount(account) ?: continue
            try {
                // Non-blocking: never stall a sweep on an account currently waiting on disk I/O.
                if (state.lock.tryLock()) {
                    try {
                        sweepAccount(state, now, today)
                    } finally {
                        state.lock.unlock()
                    }
                }
            } finally {
                releaseAccount(account, state)
            }
        }
    }

    private fun isToolIdleAt(toolName: String, toolState: ToolQuotaState, now: Long, today: LocalDate): Boolean {
        if (toolState.dailyCountOn(today) > 0L) return false
        val rule = effectiveRule(toolName)
        if (toolState.windows.values.any { it.hasActiveForSweep(now) }) return false
        if (toolState.dedup.values.any { now - it.lastSeenMs < maxOf(it.dedupWindowMs, rule.dedupWindowMs) }) return false
        return true
    }

    private fun sweepAccount(accountState: AccountQuotaState, now: Long, today: LocalDate) {
        accountState.lastSweepMs = now
        val iterator = accountState.tools.entries.iterator()
        while (iterator.hasNext()) {
            val (toolName, toolState) = iterator.next()
            sweepTool(toolName, toolState, now, today)
            if (toolState.isIdle(today)) {
                iterator.remove()
            }
        }
    }

    private fun sweepTool(toolName: String, toolState: ToolQuotaState, now: Long, today: LocalDate) {
        val rule = effectiveRule(toolName)
        val windowIterator = toolState.windows.entries.iterator()
        while (windowIterator.hasNext()) {
            val bucket = windowIterator.next().value
            bucket.pruneForSweep(now)
            if (bucket.timestamps.isEmpty()) {
                windowIterator.remove()
            }
        }

        val dedupIterator = toolState.dedup.entries.iterator()
        while (dedupIterator.hasNext()) {
            val entry = dedupIterator.next().value
            val span = maxOf(entry.dedupWindowMs, rule.dedupWindowMs)
            if (now - entry.lastSeenMs >= span) {
                dedupIterator.remove()
            }
        }

        // Only an older day expires: this sweep may have read the clock before
        // midnight, or the clock may have been set back.
        if (toolState.dailyCountOn(today) == 0L) {
            toolState.dailyDate = null
            toolState.dailyCount = 0L
        }
    }

    private fun earliestWindowRetryAfterMs(toolState: ToolQuotaState, now: Long): Long {
        val earliest = toolState.windows.values
            .map { it.activeUntilMs() }
            .filter { it > now }
            .minOrNull()
            ?: return 1L
        return (earliest - now).coerceAtLeast(1L)
    }

    private fun earliestDedupRetryAfterMs(toolState: ToolQuotaState, rule: RuleProps, now: Long): Long {
        val earliest = toolState.dedup.values
            .map { it.activeUntilMs(rule.dedupWindowMs) }
            .filter { it > now }
            .minOrNull()
            ?: return rule.dedupWindowMs.coerceAtLeast(1L)
        return (earliest - now).coerceAtLeast(1L)
    }

    private fun earliestAccountRetryAfterMs(accountState: AccountQuotaState, now: Long, today: LocalDate): Long {
        var earliest = Long.MAX_VALUE
        val nextMidnightMs = today.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        for ((toolName, toolState) in accountState.tools) {
            val rule = effectiveRule(toolName)
            var toolIdleAt = Long.MIN_VALUE
            for (bucket in toolState.windows.values) {
                val activeUntil = bucket.activeUntilMs()
                if (activeUntil > now) toolIdleAt = maxOf(toolIdleAt, activeUntil)
            }
            for (entry in toolState.dedup.values) {
                val activeUntil = entry.activeUntilMs(rule.dedupWindowMs)
                if (activeUntil > now) toolIdleAt = maxOf(toolIdleAt, activeUntil)
            }
            if (toolState.dailyCountOn(today) > 0L) {
                toolIdleAt = maxOf(toolIdleAt, nextMidnightMs)
            }
            if (toolIdleAt > now) {
                earliest = minOf(earliest, toolIdleAt)
            }
        }
        return if (earliest == Long.MAX_VALUE) 1_000L else (earliest - now).coerceAtLeast(1L)
    }

    private fun rejectAndRecord(
        account: String,
        toolName: String,
        targetChatId: Long?,
        reason: String,
        retryAfterMs: Long?,
        external: Boolean,
        timestamp: Instant,
    ): Nothing {
        val event = ThrottleEvent(
            timestamp = timestamp,
            account = account,
            toolName = toolName,
            reason = reason,
            chatId = targetChatId,
            external = external,
            retryAfterMs = retryAfterMs,
        )
        val pendingEvents = pendingEventsByAccount.computeIfAbsent(account) { ConcurrentLinkedDeque() }
        pendingEvents.addLast(event)
        // Cap queue so it can't grow unbounded if the notifier is down.
        while (pendingEvents.size > 500) {
            pendingEvents.pollFirst()
        }

        meterRegistry.counter(
            "mcp.antispam.blocked",
            "tool", toolName,
            "scope", if (external) "ext" else "int",
        ).increment()

        log.warn(
            "Anti-spam blocked tool='{}' chat={} external={} reason={}",
            toolName, targetChatId, external, reason,
        )
        throw AntiSpamException(toolName, reason, retryAfterMs)
    }

    private fun effectiveRule(toolName: String): RuleProps {
        val base = builtInRules[toolName] ?: props.defaultRule
        return policy.effectiveRule(toolName, base)
    }

    /**
     * Resolves the chat the tool acts on. Only the tool's own destination field
     * counts ([destinationField]): handlers ignore undeclared arguments, so an
     * extra `chat_id` must not choose the scope or the window.
     */
    private fun resolveTarget(toolName: String, arguments: Map<String, Any>, rule: RuleProps): ResolvedTarget {
        val keyedByChat = rule.keyField in CHAT_TARGET_FIELDS
        val rawChat = destinationField(toolName)?.let { arguments[it] }

        var resolvedChatId: Long? = null
        var canonicalChatKey: String? = null
        if (rawChat != null) {
            if (keyedByChat || rule.maxOpsExternal != null || rule.windowMsExternal != null) {
                val (id, key) = resolveChat(rawChat, destinationField(toolName)!!)
                resolvedChatId = id
                canonicalChatKey = key
            } else {
                // The chat cannot change this rule's outcome: label numeric IDs for
                // the digest, but start no lookup the handler has not asked for.
                resolvedChatId = (runCatching { EntityIdentifier.parse(rawChat) }.getOrNull() as? EntityIdentifier.NumericId)?.id
            }
        }

        val key = when {
            rule.keyField == null -> null
            keyedByChat -> canonicalChatKey
            else -> arguments[rule.keyField]?.toString()
        }
        return ResolvedTarget(chatId = resolvedChatId, key = key)
    }

    /**
     * Handlers log a failure's message and stack trace, so errors raised here name
     * the argument and never repeat the username or phone number in it.
     */
    private fun resolveChat(rawChat: Any, field: String): Pair<Long?, String> {
        val identifier = try {
            EntityIdentifier.parse(rawChat)
        } catch (_: InvalidToolInputException) {
            throw InvalidToolInputException("$field must be a numeric ID, @username, +phone, or 'self'")
        }
        if (identifier is EntityIdentifier.NumericId) return identifier.id to identifier.id.toString()
        val resolver = entityResolver ?: return null to canonicalUnresolvedKey(identifier)
        val id = try {
            resolver.resolve(rawChat)
        } catch (_: EntityNotFoundException) {
            throw EntityNotFoundException("the chat given in $field")
        }
        return id to id.toString()
    }

    private fun canonicalUnresolvedKey(identifier: EntityIdentifier): String = when (identifier) {
        is EntityIdentifier.NumericId -> identifier.id.toString()
        is EntityIdentifier.Username -> "username:${identifier.username.lowercase(Locale.ROOT)}"
        is EntityIdentifier.PhoneNumber -> "phone:${identifier.phone}"
        is EntityIdentifier.SelfChat -> "self"
    }

    private fun isInternalTarget(account: String, chatId: Long?): Boolean {
        if (chatId == null) return false
        return chatId in internalChatIdsByAccount[account].orEmpty()
    }

    private fun currentAccountLabel(): String =
        runCatching { accountContext?.currentAccount() }.getOrNull() ?: "default"

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun millisUntilNextUtcMidnight(nowInstant: Instant, today: LocalDate): Long {
        val nextMidnightMs = today.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        return (nextMidnightMs - nowInstant.toEpochMilli()).coerceAtLeast(1L)
    }

    private data class ResolvedTarget(
        val chatId: Long?,
        val key: String?,
    )

    private data class Rejection(
        val reason: String,
        val retryAfterMs: Long?,
    )

    private class AccountQuotaState {
        val lock = ReentrantLock()
        var activeWaiters: Int = 0
        val tools = HashMap<String, ToolQuotaState>()
        var lastSweepMs: Long = Long.MIN_VALUE

        fun isIdle(): Boolean = activeWaiters == 0 && tools.isEmpty()
    }

    private class ToolQuotaState {
        var dailyDate: LocalDate? = null
        var dailyCount: Long = 0L
        val windows = HashMap<String, WindowBucket>()
        val dedup = HashMap<String, DedupEntry>()

        /** The count that applies on [today]; one stored for a newer day still counts. */
        fun dailyCountOn(today: LocalDate): Long =
            if (dailyDate?.isBefore(today) == false) dailyCount else 0L

        fun isIdle(today: LocalDate): Boolean =
            windows.isEmpty() && dedup.isEmpty() && dailyCountOn(today) == 0L
    }

    private class WindowBucket(
        val timestamps: ArrayDeque<Long> = ArrayDeque(),
        var windowMs: Long,
    ) {
        fun countActive(now: Long, effectiveWindowMs: Long): Int {
            var count = 0
            for (ts in timestamps) {
                if (now - ts < effectiveWindowMs) count++
            }
            return count
        }

        fun oldestActive(now: Long, effectiveWindowMs: Long): Long? {
            for (ts in timestamps) {
                if (now - ts < effectiveWindowMs) return ts
            }
            return null
        }

        /** Expiry uses this bucket's own window, not the longer scope's. */
        fun hasActiveForSweep(now: Long): Boolean {
            for (ts in timestamps) {
                if (now - ts < windowMs) return true
            }
            return false
        }

        fun pruneForCheck(now: Long, effectiveWindowMs: Long) {
            while (true) {
                val first = timestamps.peekFirst() ?: break
                if (now - first >= effectiveWindowMs) timestamps.pollFirst() else break
            }
        }

        fun pruneForSweep(now: Long) {
            while (true) {
                val first = timestamps.peekFirst() ?: break
                if (now - first >= windowMs) timestamps.pollFirst() else break
            }
        }

        fun activeUntilMs(): Long {
            val newest = timestamps.peekLast() ?: return Long.MIN_VALUE
            return newest + windowMs
        }
    }

    private data class DedupEntry(
        val lastSeenMs: Long,
        val dedupWindowMs: Long,
    ) {
        fun activeUntilMs(effectiveDedupWindowMs: Long): Long =
            lastSeenMs + maxOf(dedupWindowMs, effectiveDedupWindowMs)
    }

    /**
     * A single anti-spam rejection — buffered for digest notification.
     */
    data class ThrottleEvent(
        val timestamp: Instant,
        val account: String,
        val toolName: String,
        val reason: String,
        val chatId: Long?,
        val external: Boolean,
        val retryAfterMs: Long?,
    )

    companion object {
        private val CHAT_TARGET_FIELDS = setOf("chat_id", "to_chat_id")
        private const val LOCK_POLL_SLICE_NANOS = 50_000_000L
        private const val MAX_FORWARD_MESSAGES = 100
        internal const val DEFAULT_MAX_ACTIVE_WINDOWS_PER_TOOL = 4_096
        internal const val DEFAULT_MAX_ACTIVE_DEDUP_PER_TOOL = 16_384
        internal const val DEFAULT_MAX_TRACKED_TOOLS_PER_ACCOUNT = 256
        internal const val DEFAULT_SWEEP_INTERVAL_MS = 60_000L

        /**
         * Write tools that post new outgoing message content to a Telegram chat
         * and therefore count toward [AntiSpamProperties.globalDailySendCap].
         */
        val GLOBAL_DAILY_SEND_TOOLS: Set<String> = setOf(
            "send_message",
            "reply_to_message",
            "forward_message",
            "send_file",
            "send_voice",
            "send_sticker",
            "send_album",
            "send_location",
            "send_venue",
            "send_contact",
            "create_poll",
            "schedule_message",
        )

        /**
         * Write tools explicitly classified as NOT posting new outgoing chat
         * messages. Every tool in [OperationGuardService.WRITE_TOOLS] must live
         * in either [GLOBAL_DAILY_SEND_TOOLS] or this set.
         */
        val NON_SEND_WRITE_TOOLS: Set<String> = setOf(
            "edit_message",
            "delete_message",
            "pin_message",
            "unpin_message",
            "unpin_all_messages",
            "send_chat_action",
            "create_group",
            "create_channel",
            "create_supergroup",
            "create_topic",
            "edit_forum_topic",
            "close_forum_topic",
            "reopen_forum_topic",
            "set_forum_topics_enabled",
            "invite_to_group",
            "leave_chat",
            "edit_chat_title",
            "edit_chat_photo",
            "delete_chat_photo",
            "set_chat_description",
            "set_slow_mode",
            "promote_admin",
            "demote_admin",
            "ban_user",
            "unban_user",
            "process_join_request",
            "delete_messages_by_sender",
            "add_contact",
            "delete_contact",
            "block_user",
            "unblock_user",
            "download_media",
            "transcribe_voice_note",
            "translate_message",
            "prepare_reply",
            "summarize_message",
            "update_profile",
            "set_profile_photo",
            "delete_profile_photo",
            "save_draft",
            "clear_draft",
            "archive_chat",
            "unarchive_chat",
            "mute_chat",
            "unmute_chat",
            "mark_as_read",
            "send_reaction",
            "remove_reaction",
            "vote_poll",
            "close_poll",
            "press_inline_button",
            "get_invite_link",
            "revoke_invite_link",
            "join_chat_by_link",
            "subscribe_public_channel",
            "configure_chat_folder",
            "delete_chat_folder",
            "reorder_chat_folders",
            "reschedule_message",
            "cancel_scheduled_message",
            "set_privacy_settings",
            "set_bot_commands",
            "set_group_permissions",
            "set_member_permissions",
            "set_admin_rights",
            "register_internal_chat",
        )

        /**
         * Write tools without a fixed target chat. Checked against the registered
         * schemas by `AntiSpamDestinationFieldTest`.
         */
        internal val TOOLS_WITHOUT_DESTINATION: Set<String> = setOf(
            "create_group",
            "create_channel",
            "create_supergroup",
            "add_contact",
            "delete_contact",
            "block_user",
            "unblock_user",
            "update_profile",
            "set_profile_photo",
            "delete_profile_photo",
            "join_chat_by_link",
            "subscribe_public_channel",
            "configure_chat_folder",
            "delete_chat_folder",
            "reorder_chat_folders",
            "set_privacy_settings",
            // Its chat_id is read only for chat scopes and ignored for the others.
            "set_bot_commands",
        )

        /** Argument that names the chat [toolName] acts on, or null when it has none. */
        internal fun destinationField(toolName: String): String? = when (toolName) {
            "forward_message" -> "to_chat_id"
            in TOOLS_WITHOUT_DESTINATION -> null
            else -> "chat_id"
        }

        /**
         * Number of outgoing messages a tool invocation represents for the
         * global daily cap. Enforces the exact payload sizes multi-message
         * tools can actually send so invalid collections never charge quota.
         */
        internal fun messageCost(toolName: String, arguments: Map<String, Any>): Int {
            if (toolName !in GLOBAL_DAILY_SEND_TOOLS) return 0
            return when (toolName) {
                "forward_message" -> validatedForwardCount(arguments["message_ids"])
                "send_album" -> validatedAlbumCount(arguments["items"])
                else -> 1
            }
        }

        private fun validatedForwardCount(raw: Any?): Int {
            val elements = when (raw) {
                is Collection<*> -> raw.toList()
                is Array<*> -> raw.toList()
                else -> throw InvalidToolInputException("message_ids is required and must be a list of numbers")
            }
            if (elements.isEmpty()) throw InvalidToolInputException("message_ids must not be empty")
            if (elements.size > MAX_FORWARD_MESSAGES) {
                throw InvalidToolInputException("message_ids must contain 1-$MAX_FORWARD_MESSAGES distinct IDs")
            }
            val ids = elements.map { value ->
                ToolNumbers.long(value, "message_ids").also {
                    if (it <= 0L) throw InvalidToolInputException("message_ids must contain positive integers")
                }
            }
            if (ids.distinct().size != ids.size) {
                throw InvalidToolInputException("message_ids must contain 1-$MAX_FORWARD_MESSAGES distinct IDs")
            }
            return ids.size
        }

        private fun validatedAlbumCount(raw: Any?): Int {
            val size = when (raw) {
                is Collection<*> -> raw.size
                is Array<*> -> raw.size
                else -> throw InvalidToolInputException("items is required and must be an array")
            }
            if (size !in SendAlbumTool.MIN_ITEMS..SendAlbumTool.MAX_ITEMS) {
                throw InvalidToolInputException("items must contain ${SendAlbumTool.MIN_ITEMS}-${SendAlbumTool.MAX_ITEMS} files")
            }
            return size
        }
    }
}

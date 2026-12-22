package dev.telegrammcp.server.model

import com.fasterxml.jackson.annotation.JsonIgnore
import java.time.Instant
import java.util.Base64

/**
 * Describes a reply-markup that can be attached to an outgoing message.
 *
 * - `SHOW_KEYBOARD` — renders a custom reply keyboard with the provided rows.
 *   Each button sends its text as a regular message when tapped.
 * - `REMOVE` — removes any previously shown reply keyboard.
 */
data class ReplyMarkupSpec(
    val type: Kind,
    val rows: List<List<String>> = emptyList(),
    val oneTime: Boolean = true,
    val resize: Boolean = true,
    val placeholder: String? = null,
) {
    enum class Kind { SHOW_KEYBOARD, REMOVE }
}

/**
 * Domain representation of a Telegram message, decoupled from the TDLib wire format.
 */
data class TelegramMessage(
    val messageId: Long,
    val chatId: Long,
    val chatTitle: String?,
    val senderName: String,
    val senderId: Long? = null,
    val text: String?,
    val date: Instant,
    val replyToMessageId: Long? = null,
    val messageThreadId: Long? = null,
    val mediaType: String? = null,
    val forwardFrom: String? = null,
    val poll: TelegramPoll? = null,
    val isOutgoing: Boolean = false,
    /** Null when the message has never been edited. */
    val editDate: Instant? = null,
    /** Decimal int64 string to preserve precision in JavaScript clients; null outside albums. */
    val mediaAlbumId: String? = null,
    val forwardOrigin: MessageForwardOrigin? = null,
    /** The reply's chat, which can differ from this message's chat. */
    val replyInChatId: Long? = null,
    val replyQuote: MessageReplyQuote? = null,
    /** TDLib content kind in snake_case, also available for unsupported content. */
    val contentType: String? = null,
    /** True when TDLib supplied only part of a rich message or the plain text projection omitted content. */
    val richTextIncomplete: Boolean? = null,
    val summaryLanguageCode: String? = null,
)

/**
 * How one message relates to the signed-in account, from data TDLib already holds.
 * [mentionsMe] covers an @username or text-mention of the account, or Telegram's own
 * unread-mention flag when no reply to the account explains it; [repliesToMe] covers a
 * reply to one of the account's messages in the same chat.
 */
data class MessageAddressing(
    val chatId: Long,
    val messageId: Long,
    val senderId: Long?,
    val isOutgoing: Boolean,
    val privateChat: Boolean,
    val mentionsMe: Boolean,
    val repliesToMe: Boolean,
)

/** Origin already disclosed on a forwarded message; hidden senders remain name-only. */
data class MessageForwardOrigin(
    val kind: String,
    val date: Instant,
    val userId: Long? = null,
    val chatId: Long? = null,
    val messageId: Long? = null,
    val senderName: String? = null,
    val authorSignature: String? = null,
)

/** Telegram's quoted text and UTF-16 offset within the replied-to message. */
data class MessageReplyQuote(
    val text: String,
    val position: Int,
    val isManual: Boolean,
)

/** Shareable Telegram link generated for a specific message. */
data class TelegramMessageLink(
    val chatId: Long,
    val messageId: Long,
    val link: String,
    val isPublic: Boolean,
)

/** Poll snapshot attached to a Telegram message. */
data class TelegramPoll(
    val question: String,
    val totalVoterCount: Int,
    val isAnonymous: Boolean,
    val isClosed: Boolean,
    val options: List<TelegramPollOption>,
)

/** Single poll option with the current user's vote state. */
data class TelegramPollOption(
    val text: String,
    val voterCount: Int,
    val votePercentage: Int,
    val isChosen: Boolean,
)

/**
 * Wrapper carrying the result of a channel/group search.
 */
@Suppress("unused")
data class SearchResult(
    val query: String,
    val chatId: Long,
    val chatTitle: String?,
    val matchedMessages: List<TelegramMessage>,
    val totalMatches: Int,
)

/** Identifies a Telegram chat that the client has access to. */
data class ChatInfo(
    val chatId: Long,
    val title: String?,
    val type: ChatType,
    val memberCount: Int? = null,
    val description: String? = null,
    val username: String? = null,
    val unreadCount: Int? = null,
    val lastMessageDate: Instant? = null,
    val isMuted: Boolean = false,
    /**
     * Whether this chat has a profile photo set. Lets callers (e.g. the
     * host-side chat reconciler) skip a redundant edit_chat_photo call
     * after a recovery when Telegram has already attached the avatar.
     */
    val hasPhoto: Boolean = false,
)

/** Supported Telegram chat types. */
enum class ChatType { PRIVATE, GROUP, SUPERGROUP, CHANNEL, SECRET }

/** Represents a member of a Telegram chat. */
data class ChatMember(
    val userId: Long,
    val firstName: String,
    val lastName: String? = null,
    val username: String? = null,
    val status: MemberStatus,
    /** Current administrator rights; present only for administrators. */
    val administratorRights: ChatAdministratorRights? = null,
)

/** Membership status within a chat. */
enum class MemberStatus { CREATOR, ADMIN, MEMBER, RESTRICTED, LEFT, BANNED }

/** A Telegram account privacy setting supported by the focused P3 controls. */
enum class PrivacySetting {
    SHOW_STATUS,
    SHOW_PROFILE_PHOTO,
    SHOW_PHONE_NUMBER,
    SHOW_LINK_IN_FORWARDED_MESSAGES,
    ALLOW_CHAT_INVITES,
    ALLOW_CALLS,
    ALLOW_PEER_TO_PEER_CALLS,
    ALLOW_PRIVATE_VOICE_AND_VIDEO_NOTES,
}

/** One rule in a Telegram account privacy policy. */
data class PrivacyRule(
    val kind: PrivacyRuleKind,
    val userIds: List<Long> = emptyList(),
    val chatIds: List<Long> = emptyList(),
)

enum class PrivacyRuleKind {
    ALLOW_ALL,
    RESTRICT_ALL,
    ALLOW_CONTACTS,
    RESTRICT_CONTACTS,
    ALLOW_USERS,
    RESTRICT_USERS,
    ALLOW_CHAT_MEMBERS,
    RESTRICT_CHAT_MEMBERS,
    ALLOW_BOTS,
    RESTRICT_BOTS,
    ALLOW_PREMIUM_USERS,
}

/** The complete, ordered rule set for one account privacy setting. */
data class PrivacySettingRules(
    val setting: PrivacySetting,
    val rules: List<PrivacyRule>,
)

/** Target audience for a bot's command menu. */
data class BotCommandScope(
    val kind: BotCommandScopeKind,
    val chatId: Long? = null,
    val userId: Long? = null,
)

enum class BotCommandScopeKind {
    DEFAULT,
    ALL_PRIVATE_CHATS,
    ALL_GROUP_CHATS,
    ALL_CHAT_ADMINISTRATORS,
    CHAT,
    CHAT_ADMINISTRATORS,
    CHAT_MEMBER,
}

/** A bot command and its Telegram-visible description. */
data class BotCommand(
    val command: String,
    val description: String,
)

/** Default or member-specific permissions for a Telegram group. */
data class ChatPermissions(
    val canSendBasicMessages: Boolean = false,
    val canSendAudios: Boolean = false,
    val canSendDocuments: Boolean = false,
    val canSendPhotos: Boolean = false,
    val canSendVideos: Boolean = false,
    val canSendVideoNotes: Boolean = false,
    val canSendVoiceNotes: Boolean = false,
    val canSendPolls: Boolean = false,
    val canSendOtherMessages: Boolean = false,
    val canAddLinkPreviews: Boolean = false,
    val canReactToMessages: Boolean = false,
    val canEditTag: Boolean = false,
    val canChangeInfo: Boolean = false,
    val canInviteUsers: Boolean = false,
    val canPinMessages: Boolean = false,
    val canCreateTopics: Boolean = false,
)

/** Detailed administrator privileges for one group member. */
data class ChatAdministratorRights(
    val canManageChat: Boolean = false,
    val canChangeInfo: Boolean = false,
    val canPostMessages: Boolean = false,
    val canEditMessages: Boolean = false,
    val canDeleteMessages: Boolean = false,
    val canInviteUsers: Boolean = false,
    val canRestrictMembers: Boolean = false,
    val canPinMessages: Boolean = false,
    val canManageTopics: Boolean = false,
    val canPromoteMembers: Boolean = false,
    val canManageVideoChats: Boolean = false,
    val canPostStories: Boolean = false,
    val canEditStories: Boolean = false,
    val canDeleteStories: Boolean = false,
    val canManageDirectMessages: Boolean = false,
    val canManageTags: Boolean = false,
    /** TDLib 1.8.68+: may manage the chat's welcome messages. */
    val canSendWelcomeMessages: Boolean = false,
    val isAnonymous: Boolean = false,
)

/** Text parse mode for outgoing messages. */
enum class ParseMode { PLAIN, HTML, MARKDOWN }

/** Aggregated reactions for a single message. */
data class MessageReactionSummary(
    val chatId: Long,
    val messageId: Long,
    val reactions: List<ReactionInfo>,
    val reactionCounts: List<ReactionCount> = emptyList(),
    val totalCount: Int = reactionCounts.sumOf { it.totalCount },
    val canGetAddedReactions: Boolean = true,
)

/** A single reaction entry with the sender who placed it. */
data class ReactionInfo(
    val emoji: String,
    val senderId: Long? = null,
    val senderName: String? = null,
    val isOutgoing: Boolean = false,
    val date: Instant? = null,
)

/** Aggregate count for one reaction type, available even when Telegram hides senders. */
data class ReactionCount(
    val emoji: String,
    val totalCount: Int,
    val isChosen: Boolean = false,
)

/** Information about a Telegram forum topic. */
data class ForumTopicInfoModel(
    val chatId: Long,
    val topicId: Long,
    val messageThreadId: Long,
    val name: String,
    val isGeneral: Boolean,
    val isClosed: Boolean,
    val isPinned: Boolean,
    val unreadCount: Int,
    val creationDate: Instant?,
    val iconColor: Int? = null,
    val customEmojiId: Long? = null,
)

/** Why press_inline_button refused a `button_token` whose keyboard no longer matches. */
const val STALE_INLINE_BUTTON_MESSAGE =
    "The inline keyboard changed since it was listed (the message was edited, or the button moved or " +
        "changed), so nothing was pressed. Call list_inline_buttons again and press with a fresh button_token."

/** Single inline-keyboard button. */
data class InlineButtonInfo(
    val row: Int,
    /** Position within [row]. */
    val index: Int,
    val text: String,
    val type: String,
    val url: String? = null,
    val callbackData: String? = null,
    /** Zero-based position across all rows (the deprecated `button_index` of press_inline_button). */
    val position: Int = 0,
    /** The message's `edit_date` when the keyboard was read (0 = never edited). */
    val messageEditDate: Int = 0,
    /**
     * Opaque, server-signed `button_token` for press_inline_button. It is
     * bound to this account, chat, message, edit date, position and button
     * content. A fresh read must match those fields for the token to be valid.
     */
    val token: String? = null,
    /** Byte-exact payload for token verification and TDLib. callbackData is the display form. */
    @get:JsonIgnore
    internal val callbackDataBase64: String? = null,
) {
    internal fun callbackPayload(): ByteArray? =
        callbackDataBase64?.let { Base64.getDecoder().decode(it) } ?: callbackData?.toByteArray(Charsets.UTF_8)
}

/** Chat invite link details. */
data class ChatInviteLinkInfo(
    val chatId: Long,
    val inviteLink: String,
    val name: String? = null,
    val creatorUserId: Long,
    val isPrimary: Boolean,
    val isRevoked: Boolean,
    val memberLimit: Int,
    val memberCount: Int,
    val expireDate: Instant? = null,
)

/** A user who viewed a message, as reported by Telegram read receipts. */
data class MessageViewerInfo(
    val userId: Long,
    val userName: String? = null,
    val viewDate: Instant? = null,
)

/** Sticker set summary returned by get_sticker_sets. */
data class StickerSetInfo(
    val id: Long,
    val title: String,
    val name: String,
    val size: Int,
    val isOfficial: Boolean,
    val isArchived: Boolean,
    val isOwned: Boolean,
)

/** Persisted draft message on a chat. */
data class DraftInfo(
    val chatId: Long,
    val chatTitle: String?,
    val text: String,
    val replyToMessageId: Long? = null,
    val date: Instant? = null,
)

/** Compact folder entry from TDLib's account-level folder update stream. */
data class ChatFolderInfo(
    val id: Int,
    val title: String,
    val iconName: String? = null,
    val colorId: Int = 0,
    val isShareable: Boolean = false,
    val hasMyInviteLinks: Boolean = false,
)

/** The complete rule set used to create or replace a Telegram chat folder. */
data class ChatFolderDefinition(
    val title: String,
    val iconName: String? = null,
    val colorId: Int = 0,
    val isShareable: Boolean = false,
    val pinnedChatIds: List<Long> = emptyList(),
    val includedChatIds: List<Long> = emptyList(),
    val excludedChatIds: List<Long> = emptyList(),
    val excludeMuted: Boolean = false,
    val excludeRead: Boolean = false,
    val excludeArchived: Boolean = false,
    val includeContacts: Boolean = false,
    val includeNonContacts: Boolean = false,
    val includeBots: Boolean = false,
    val includeGroups: Boolean = false,
    val includeChannels: Boolean = false,
)

/** Full definition of one Telegram chat folder. */
data class ChatFolderDetails(
    val id: Int,
    val definition: ChatFolderDefinition,
)

/** Current account-level folder state; TDLib supplies it through an update. */
data class ChatFolderListing(
    val folders: List<ChatFolderInfo>,
    val mainChatListPosition: Int = 0,
    val tagsEnabled: Boolean = false,
    val initialized: Boolean = false,
)

/** A queued Telegram message and its scheduling mode. */
data class ScheduledMessage(
    val message: TelegramMessage,
    val sendAt: Instant? = null,
    val repeatPeriodSeconds: Int = 0,
    val sendWhenOnline: Boolean = false,
)

/** Single profile photo belonging to a Telegram user. */
data class UserPhotoInfo(
    val photoId: Long,
    val addedDate: Instant?,
    val hasAnimation: Boolean,
    val width: Int? = null,
    val height: Int? = null,
    val fileSize: Long? = null,
)

/** Chat event log entry (admin actions / auditing). */
data class AdminActionInfo(
    val eventId: Long,
    val date: Instant,
    val actorUserId: Long?,
    val actorName: String?,
    val action: String,
    val details: String? = null,
)

// ── Albums, rich sends and moderation ──────────────────────────────────────

/** File kind of one media-album item. Telegram groups photos with videos, documents with documents and audio with audio. */
enum class AlbumItemType { PHOTO, VIDEO, DOCUMENT, AUDIO }

/** One local file in a media album, with an optional per-item caption. */
data class AlbumItem(
    val filePath: String,
    val type: AlbumItemType,
    val caption: String? = null,
)

/** Status shown to chat members while the account prepares a message. */
enum class ChatActionType {
    TYPING,
    RECORDING_VOICE_NOTE,
    UPLOADING_PHOTO,
    UPLOADING_VIDEO,
    UPLOADING_DOCUMENT,
    CHOOSING_STICKER,
    CHOOSING_LOCATION,
    CHOOSING_CONTACT,
    CANCEL,
}

/** A venue (place with a title and address) to send as a message. */
data class VenueSpec(
    val latitude: Double,
    val longitude: Double,
    val title: String,
    val address: String,
    val provider: String = "",
    val providerVenueId: String = "",
    val providerVenueType: String = "",
)

/** A contact card to send as a message. */
data class ContactSpec(
    val phoneNumber: String,
    val firstName: String,
    val lastName: String = "",
    val vcard: String = "",
    val userId: Long = 0,
)

/** A pending request to join a chat that needs administrator approval. */
data class ChatJoinRequestInfo(
    val userId: Long,
    val date: Instant,
    val bio: String,
)

/** One page of pending join requests for a chat. */
data class ChatJoinRequestList(
    val chatId: Long,
    val totalCount: Int,
    val requests: List<ChatJoinRequestInfo>,
)

/** A named statistic for the current period, compared with the previous one. */
data class ChatStatisticValue(
    val name: String,
    val value: Double,
    val previousValue: Double,
    val growthRatePercentage: Double,
)

/** Most active message senders in a supergroup over the statistics period. */
data class ChatStatisticsTopSender(
    val userId: Long,
    val sentMessageCount: Int,
    val averageCharacterCount: Int,
)

/** Most active administrators in a supergroup over the statistics period. */
data class ChatStatisticsTopAdministrator(
    val userId: Long,
    val deletedMessageCount: Int,
    val bannedUserCount: Int,
    val restrictedUserCount: Int,
)

/** Members who invited the most users into a supergroup over the statistics period. */
data class ChatStatisticsTopInviter(
    val userId: Long,
    val addedMemberCount: Int,
)

/**
 * Headline Telegram statistics for a supergroup or channel. Graphs are left
 * out: TDLib loads them asynchronously and they are large JSON blobs.
 */
data class ChatStatisticsSummary(
    val chatId: Long,
    val type: String,
    val periodStart: Instant,
    val periodEnd: Instant,
    val values: List<ChatStatisticValue>,
    val enabledNotificationsPercentage: Double? = null,
    val topSenders: List<ChatStatisticsTopSender> = emptyList(),
    val topAdministrators: List<ChatStatisticsTopAdministrator> = emptyList(),
    val topInviters: List<ChatStatisticsTopInviter> = emptyList(),
)

package dev.telegrammcp.server.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * Configuration for server operational modes and security controls.
 *
 * Controls read-only mode, confirmation requirements for destructive operations,
 * file security (allowed roots), and audit logging.
 */
@ConfigurationProperties(prefix = "server-mode")
data class ServerModeProperties(
    /** When true, writes are blocked except explicitly permitted local downloads. */
    val readOnly: Boolean = true,

    /** Configuration for destructive-operation caller acknowledgement. */
    val confirmation: ConfirmationProps = ConfirmationProps(),

    /** File system security settings. */
    val fileSecurity: FileSecurityProps = FileSecurityProps(),

    /** Audit logging settings. */
    val audit: AuditProps = AuditProps(),

    /** Permit download_media in read-only mode and reader/research profiles. */
    val readOnlyAllowDownloads: Boolean = false,
) {
    data class ConfirmationProps(
        /**
         * When true, destructive tools require "confirmed": true in arguments.
         * This is a caller acknowledgement, not cryptographic proof of human approval.
         */
        val enabled: Boolean = false,

        /**
         * Extra write tools to treat as destructive, added to the built-in
         * defaults in [dev.telegrammcp.server.service.OperationGuardService].
         * Listing a tool here can only tighten policy, never drop a default.
         */
        val destructiveTools: List<String> = emptyList(),

        /**
         * Extra write tools to treat as high-risk, added to the built-in
         * defaults. High-risk tools ask for human approval (under the default
         * [approvalScope]) but do not take a `confirmed` argument.
         */
        val highRiskTools: List<String> = emptyList(),

        /** Which classified tools ask for human approval when [approval] is not OFF. */
        val approvalScope: ApprovalScope = ApprovalScope.HIGH_RISK,

        /**
         * Print the loopback approval link on stderr even when stderr is not a
         * terminal. Off by default: host log files and agent-visible process
         * output would otherwise carry a working approval link.
         */
        val approvalLinkOnStderr: Boolean = false,

        /**
         * How a destructive operation obtains human approval. [ApprovalMode.OFF]
         * keeps the caller acknowledgement above as the only gate.
         */
        val approval: ApprovalMode = ApprovalMode.OFF,

        /**
         * Allows [ApprovalMode.OFF] together with writes. The model can then
         * satisfy destructive confirmation by sending `"confirmed": true`.
         * Startup refuses that combination unless this flag is set on purpose.
         */
        val allowModelConfirmedWrites: Boolean = false,

        /**
         * How long the loopback approval page waits before refusing the
         * operation. Host elicitation uses the MCP request deadline negotiated
         * by the SDK/host instead of this local-page timeout.
         */
        val approvalTimeout: Duration = Duration.ofSeconds(120),
    ) {
        init {
            // Only the loopback page reads this deadline. Rejecting the value in
            // modes that never use it would refuse a start over a setting the
            // deployment does not depend on; accepting it where it *is* used
            // would turn every destructive call into an instant refusal.
            val usesLocalDeadline = approval == ApprovalMode.LOOPBACK || approval == ApprovalMode.AUTO
            require(!usesLocalDeadline || (!approvalTimeout.isZero && !approvalTimeout.isNegative)) {
                "MCP_DESTRUCTIVE_APPROVAL_TIMEOUT must be positive for the '${approval.name.lowercase()}' " +
                    "approval mode; '$approvalTimeout' would refuse every destructive tool without asking"
            }
        }
    }

    /**
     * Where the answer to "may this destructive operation proceed?" comes from.
     *
     * Every mode except [OFF] gets the answer over a channel the model does not
     * write to. That is the whole distinction from `confirmed: true`, which
     * travels inside the tool call the model itself composed.
     */
    enum class ApprovalMode {
        /** Only the caller-asserted `confirmed: true`. A model can set that itself. */
        OFF,

        /**
         * Ask the person operating the MCP host, over the protocol's elicitation
         * channel. Clean when the client implements it — and many do not, in
         * which case destructive tools are refused rather than downgraded.
         */
        ELICITATION,

        /**
         * Ask over a loopback page the server hosts itself. Works with every
         * client, including those that never negotiated elicitation, because it
         * does not depend on the client at all.
         */
        LOOPBACK,

        /**
         * Elicitation when the connected client offers it, loopback otherwise.
         * Not a downgrade: both answers come from a person over a channel the
         * model cannot reach, so the choice is only about which one the client
         * can actually render.
         */
        AUTO,
    }

    /** How much of the write surface human approval covers. */
    enum class ApprovalScope {
        /** Only destructive tools (delete, ban, leave, …). The 1.18.1 behaviour. */
        DESTRUCTIVE,

        /**
         * Destructive tools plus high-risk ones that move data out of the
         * account or change who can do what: forwarding, file uploads, admin
         * rights, privacy, invites, profile, folders, unban/unblock, and
         * inline buttons (which can trigger arbitrary bot actions).
         */
        HIGH_RISK,

        /** Every write tool, including plain sends, reactions, and drafts. */
        ALL_WRITES,
    }

    data class FileSecurityProps(
        /**
         * Allowed root directories for file operations.
         * Paths outside these roots are rejected. Empty = deny all file ops.
         */
        val allowedRoots: List<String> = emptyList(),

        /** Maximum allowed file size in bytes (default: 200MB). */
        val maxFileSizeBytes: Long = 200 * 1024 * 1024,

        /**
         * Allowed file extensions for upload operations.
         * Empty = all extensions allowed (within allowed roots).
         */
        val allowedExtensions: List<String> = emptyList(),
    )

    data class AuditProps(
        /** When true, all tool invocations are logged to the audit log. */
        val enabled: Boolean = true,

        /** When true, tool arguments are included in audit entries (may contain PII). */
        val logArguments: Boolean = false,

        /**
         * Optional append-only JSONL file for a durable local audit trail.
         * Blank keeps console logging, metrics, and the in-memory ring only.
         */
        val file: String = "",

        /**
         * Maximum active audit file size in bytes before size-based rotation.
         * Defaults to 0 (disabled — unbounded append-only behaviour, no lock
         * file) so upgrades never delete old audit records unexpectedly. Set a
         * positive byte limit (for example 52428800 for 50 MiB) to enable rotation.
         */
        val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,

        /**
         * Number of rotated audit files (`<file>.1` .. `<file>.<N>`) kept
         * alongside the active log when rotation is enabled (default: 10).
         * The oldest slot is deleted only once every retained slot is full.
         * A hole left by an interrupted rotation is filled without replacing
         * another archive. Must be at least 1 when rotation is enabled.
         */
        val maxFiles: Int = DEFAULT_MAX_FILES,
    ) {
        init {
            require(maxFileSizeBytes >= 0L) {
                "server-mode.audit.max-file-size-bytes (MCP_AUDIT_MAX_FILE_SIZE_BYTES) must be >= 0 " +
                    "(0 disables rotation); got $maxFileSizeBytes"
            }
            require(maxFiles >= 0) {
                "server-mode.audit.max-files (MCP_AUDIT_MAX_FILES) must be >= 0; got $maxFiles"
            }
            require(maxFileSizeBytes == 0L || maxFiles >= 1) {
                "server-mode.audit.max-files (MCP_AUDIT_MAX_FILES) must be >= 1 when rotation is enabled " +
                    "(max-file-size-bytes=$maxFileSizeBytes); set max-file-size-bytes=0 to disable rotation"
            }
        }

        companion object {
            const val DEFAULT_MAX_FILE_SIZE_BYTES: Long = 0L
            const val DEFAULT_MAX_FILES: Int = 10
        }
    }
}

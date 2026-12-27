package dev.telegrammcp.server.service

import dev.telegrammcp.server.client.TelegramAccountRegistry
import dev.telegrammcp.server.config.ServerModeProperties
import dev.telegrammcp.server.config.TdLibProperties
import dev.telegrammcp.server.config.TelegramProperties
import dev.telegrammcp.server.exception.FileSecurityException
import dev.telegrammcp.server.util.StructuredLogger
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Validates file paths before any file I/O operation.
 *
 * Security checks (modeled after the Python telegram-mcp reference):
 * 1. **Forbidden characters** — glob wildcards, null bytes, bracket/brace/tilde chars
 * 2. **Path traversal** — `..` in any path segment is rejected
 * 3. **Canonical resolution** — real path must stay within allowed roots
 * 4. **Extension allowlist** — per-operation extension filtering
 * 5. **File size** — maximum configurable size limit
 *
 * When `allowedRoots` is empty, **all file operations are denied** (fail-closed).
 */
@Service
class FileSecurityService(
    private val props: ServerModeProperties,
    private val platformPaths: PlatformPaths = PlatformPaths(),
    tdLibProperties: TdLibProperties? = null,
    telegramProperties: TelegramProperties? = null,
) {

    private val log = StructuredLogger.forClass<FileSecurityService>()
    private val uploadSnapshotDirectory = platformPaths.applicationDataDirectory.resolve("upload-snapshots")
    private val uploadSnapshots = UploadSnapshots(
        root = uploadSnapshotDirectory,
        maxFileBytes = props.fileSecurity.maxFileSizeBytes,
        maxTotalBytes = props.fileSecurity.maxFileSizeBytes.coerceAtLeast(1).let {
            if (it > Long.MAX_VALUE / 4) Long.MAX_VALUE else it * 4
        },
    )

    private val allowedRoots: List<Path> =
        props.fileSecurity.allowedRoots
            .map { platformPaths.resolveApplicationPath(it, "server-mode.file-security.allowed-roots") }
            .map(::canonicalizeForComparison)
            .distinct()

    private val configExtensions: Set<String> =
        props.fileSecurity.allowedExtensions
            .asSequence()
            .map(::normalizeExtension)
            .toSet()

    /**
     * Sibling names are taken from the configured basename beside the canonical
     * parent. Following a symlink at the configured path would protect the
     * target's `.N` and `.lock` siblings and leave the configured ones exposed.
     */
    private val protectedAuditFile: Path? = props.audit.file.trim().takeIf { it.isNotEmpty() }?.let { raw ->
        val configured = platformPaths.resolveApplicationPath(raw, "server-mode.audit.file")
            .toAbsolutePath()
            .normalize()
        val parent = configured.parent
        val name = configured.fileName
        if (parent == null || name == null) {
            canonicalizeForComparison(configured)
        } else {
            canonicalizeForComparison(parent).resolve(name)
        }
    }

    /**
     * TDLib sessions and internal MCP stores remain private even when an
     * operator includes an ancestor of those directories in [allowedRoots].
     */
    private val protectedDirectories: List<Path> =
        // Path is Iterable<Path>; adding it directly would append its segments
        // instead of the absolute protected directory.
        sessionDirectories(tdLibProperties, telegramProperties) + listOfNotNull(
            // One file rather than a directory; the overlap check treats both alike.
            props.audit.file.trim().takeIf { it.isNotEmpty() }
                ?.let { platformPaths.resolveApplicationPath(it, "server-mode.audit.file") },
            uploadSnapshotDirectory,
            platformPaths.applicationDataDirectory.resolve("tdlib-backups"),
            platformPaths.applicationDataDirectory.resolve("changes"),
            platformPaths.applicationDataDirectory.resolve("exports"),
            platformPaths.applicationDataDirectory.resolve("send-operations"),
            platformPaths.applicationDataDirectory.resolve("account-artifact-owners"),
            platformPaths.applicationDataDirectory.resolve(AntiSpamDailySendStore.DIRECTORY_NAME),
            platformPaths.applicationDataDirectory.resolve("daemon"),
        ).map(::canonicalizeForComparison)

    companion object {
        /** Characters forbidden in file paths. */
        private val FORBIDDEN_CHARS = setOf('*', '?', '[', ']', '{', '}', '~', '\u0000')
    }

    /**
     * Validates a file path for general file operations (send/download).
     *
     * @param rawPath  the user-supplied path string
     * @return resolved, canonical [Path] guaranteed to be within allowed roots
     * @throws FileSecurityException if the path fails any check
     */
    fun validatePath(rawPath: String): Path {
        if (allowedRoots.isEmpty()) {
            throw FileSecurityException(
                "File operations are disabled: no allowed roots configured. " +
                    "Set server-mode.file-security.allowed-roots in configuration.",
            )
        }

        if (rawPath.isBlank()) {
            throw FileSecurityException("Path must not be blank")
        }

        validateCharacters(rawPath)
        validateNoTraversal(rawPath)

        val resolved = resolvePath(rawPath)
        rejectForeignNetworkShare(resolved)
        val path = canonicalizeForComparison(resolved)
        validateWithinRoots(path)

        return path
    }

    /**
     * On Windows even an existence check on `\\host\share` opens a connection to
     * that host and may offer it the user's credentials. Refuse a share or device
     * path that no configured root lives on before touching the file system.
     */
    private fun rejectForeignNetworkShare(path: Path) {
        val share = path.root ?: return
        if (!share.toString().startsWith("\\\\")) return
        if (allowedRoots.none { it.root == share }) {
            log.warn("Refused a network path outside allowed roots")
            throw FileSecurityException("Path is outside allowed file system roots")
        }
    }

    /**
     * Validates a path for upload with default settings from configuration.
     * Convenience overload for the most common use case.
     */
    fun validateForUpload(rawPath: String): Path {
        return validateForUpload(rawPath, emptySet(), props.fileSecurity.maxFileSizeBytes)
    }

    /**
     * Validates a path for upload operations with extension and size constraints.
     *
     * @param rawPath           user-supplied path
     * @param allowedExtensions specific extension set (empty = any extension)
     * @param maxSizeBytes      max allowed file size in bytes
     * @return validated canonical [Path]
     * @throws FileSecurityException if any check fails
     */
    fun validateForUpload(
        rawPath: String,
        allowedExtensions: Set<String>,
        maxSizeBytes: Long,
    ): Path {
        val path = validatePath(rawPath)

        // Extension check
        if (allowedExtensions.isNotEmpty()) {
            val dotExt = extensionOf(path)
            if (dotExt !in allowedExtensions) {
                throw FileSecurityException(
                    "File extension '$dotExt' is not allowed. Allowed: ${allowedExtensions.joinToString()}",
                )
            }
        }

        // Global extension allowlist from config
        if (configExtensions.isNotEmpty()) {
            val dotExt = extensionOf(path)
            if (dotExt !in configExtensions) {
                throw FileSecurityException(
                    "File extension '$dotExt' is not in the global allowlist",
                )
            }
        }

        // File must exist for upload
        if (!Files.exists(path)) {
            throw FileSecurityException("File does not exist: $path")
        }

        if (!Files.isRegularFile(path)) {
            throw FileSecurityException("Path is not a regular file: $path")
        }

        if (!Files.isReadable(path)) {
            throw FileSecurityException("File is not readable: $path")
        }

        // POSIX exposes link count, unlike the Windows NIO provider. A second
        // hard link could alias a protected session file outside allowed roots.
        val links = runCatching { Files.getAttribute(path, "unix:nlink", java.nio.file.LinkOption.NOFOLLOW_LINKS) as Number }.getOrNull()
        if (links != null && links.toLong() > 1) {
            throw FileSecurityException("Upload source must not have multiple hard links")
        }

        // Size check
        val fileSize = Files.size(path)
        if (fileSize > maxSizeBytes) {
            val maxMb = maxSizeBytes / (1024 * 1024)
            throw FileSecurityException("File size (${fileSize / (1024 * 1024)}MB) exceeds maximum (${maxMb}MB)")
        }

        return path
    }

    /** Validates [rawPath], copies its opened bytes, and gives TDLib only the copy. */
    fun <T> withStagedUpload(rawPath: String, block: (Path) -> T): T =
        uploadSnapshots.use(validateForUpload(rawPath), ::validateSnapshotSource, block)

    /** Same as [withStagedUpload] for every member of an album. One unknown outcome retains every copy. */
    fun <T> withStagedUploads(rawPaths: List<String>, block: (List<Path>) -> T): T =
        uploadSnapshots.useAll(rawPaths.map { validateForUpload(it) }, ::validateSnapshotSource, block)

    private fun validateSnapshotSource(source: Path) {
        if (validateForUpload(source.toString()) != source) {
            throw FileSecurityException("Upload source changed during snapshot validation")
        }
    }

    /**
     * Validates a target directory for download operations.
     * Creates the directory if it doesn't exist but is within roots.
     *
     * @param rawPath target directory or full file path
     * @return validated canonical [Path] for the download destination
     * @throws FileSecurityException if the path fails any check
     */
    fun validateForDownload(rawPath: String): Path {
        val path = validatePath(rawPath)

        // Ensure parent directory exists (or create it)
        val parent = path.parent
        if (parent != null && !Files.exists(parent)) {
            try {
                Files.createDirectories(parent)
                log.debug("Created download directory: {}", parent)
            } catch (e: Exception) {
                throw FileSecurityException("Cannot create directory: ${e.message}")
            }
        }

        return path
    }

    // ── Internal validation steps ───────────────────────────────────────────

    private fun validateCharacters(rawPath: String) {
        for (ch in rawPath) {
            if (ch in FORBIDDEN_CHARS) {
                throw FileSecurityException("Path contains forbidden character: '$ch'")
            }
        }
    }

    private fun validateNoTraversal(rawPath: String) {
        // Split by both / and \ for cross-platform support
        val segments = rawPath.replace('\\', '/').split('/')
        if (segments.any { it == ".." }) {
            throw FileSecurityException("Path traversal (..) is not allowed")
        }
    }

    private fun resolvePath(rawPath: String): Path {
        return try {
            val path = Path.of(rawPath)
            if (path.isAbsolute) {
                path.toAbsolutePath().normalize()
            } else {
                // Resolve relative paths against the first allowed root
                allowedRoots.first().resolve(path).toAbsolutePath().normalize()
            }
        } catch (e: InvalidPathException) {
            throw FileSecurityException("Invalid path syntax: ${e.message}")
        }
    }

    private fun canonicalizeForComparison(path: Path): Path {
        val normalized = path.toAbsolutePath().normalize()
        if (Files.exists(normalized)) {
            return normalized.toRealPath()
        }

        val existingAncestor = generateSequence(normalized) { it.parent }
            .firstOrNull { Files.exists(it) }
            ?: normalized.root
            ?: normalized

        val realAncestor = if (Files.exists(existingAncestor)) {
            existingAncestor.toRealPath()
        } else {
            existingAncestor.toAbsolutePath().normalize()
        }

        return realAncestor.resolve(existingAncestor.relativize(normalized)).normalize()
    }

    private fun extensionOf(path: Path): String =
        normalizeExtension(path.fileName.toString().substringAfterLast('.', ""))

    private fun normalizeExtension(extension: String): String {
        val normalized = extension.trim().lowercase().removePrefix(".")
        return if (normalized.isBlank()) "." else ".$normalized"
    }

    private fun validateWithinRoots(canonicalPath: Path) {
        val isWithinRoots = allowedRoots.any { root ->
            canonicalPath.startsWith(root)
        }
        if (!isWithinRoots) {
            log.warn("Refused a path outside {} allowed root(s)", allowedRoots.size)
            throw FileSecurityException(
                "Path is outside allowed file system roots",
            )
        }
        val overlapsProtected = protectedDirectories.any { protected ->
            canonicalPath.startsWith(protected) || protected.startsWith(canonicalPath)
        } || overlapsProtectedAuditArtifact(canonicalPath)
        if (overlapsProtected) {
            log.warn("Refused a path that overlaps a protected server directory")
            throw FileSecurityException(
                "Path overlaps protected server state (TDLib session data or internal MCP storage)",
            )
        }
    }

    internal fun overlapsProtectedAuditArtifact(canonicalPath: Path): Boolean {
        val audit = protectedAuditFile ?: return false
        val auditParent = audit.parent ?: return false
        val auditName = audit.fileName?.toString() ?: return false
        if (audit.startsWith(canonicalPath)) return true
        if (!canonicalPath.startsWith(auditParent) || canonicalPath == auditParent) return false
        val firstSegment = auditParent.relativize(canonicalPath).getName(0).toString()
        return isProtectedAuditArtifactName(auditName, firstSegment)
    }

    /**
     * Treats the configured audit log, `<name>.<number>`, and `<name>.lock` as
     * protected ignoring case on every system without filesystem probing.
     */
    private fun isProtectedAuditArtifactName(auditFileName: String, candidateFileName: String): Boolean {
        if (candidateFileName.equals(auditFileName, ignoreCase = true)) return true
        if (candidateFileName.equals("$auditFileName.lock", ignoreCase = true)) return true
        val prefix = "$auditFileName."
        if (!candidateFileName.startsWith(prefix, ignoreCase = true)) return false
        val suffix = candidateFileName.substring(prefix.length)
        return suffix.isNotEmpty() && suffix[0] in '1'..'9' && suffix.all { it in '0'..'9' }
    }

    private fun sessionDirectories(
        tdLibProperties: TdLibProperties?,
        telegramProperties: TelegramProperties?,
    ): List<Path> {
        if (tdLibProperties == null && telegramProperties == null) return emptyList()
        val directories = mutableListOf<Path>()
        fun include(raw: String?, fallback: Path) {
            val path = if (raw.isNullOrBlank()) {
                fallback
            } else {
                platformPaths.resolveApplicationPath(raw, "TDLib session directory")
            }
            directories.add(canonicalizeForComparison(path))
        }
        val database = tdLibProperties?.database
        include(database?.directory, platformPaths.tdLibDatabaseDirectory("default"))
        include(database?.downloadsDirectory, platformPaths.tdLibDownloadsDirectory("default"))
        telegramProperties?.accounts.orEmpty().forEach { (rawLabel, account) ->
            val label = TelegramAccountRegistry.normalizeLabel(rawLabel)
            include(account.database.directory, platformPaths.tdLibDatabaseDirectory(label))
            include(account.database.downloadsDirectory, platformPaths.tdLibDownloadsDirectory(label))
        }
        return directories.distinct()
    }
}

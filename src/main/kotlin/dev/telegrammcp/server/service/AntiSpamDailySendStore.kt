package dev.telegrammcp.server.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.McpCallCancelledException
import dev.telegrammcp.server.exception.TelegramTimeoutException
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable per-account daily outgoing-message counter stored under the
 * application data directory using [DurableFiles].
 *
 * Each account gets an owner-private subdirectory keyed by the SHA-256 digest
 * of its label, holding only `store.lock` and `daily-send-count.json` with
 * strictly two fields: `date` (ISO-8601 UTC date) and `count` (non-negative
 * integer).
 *
 * Any unreadable, malformed, symlinked, future-dated, or unsavable state fails
 * closed via [DailySendStoreException] rather than silently resetting to zero.
 */
internal class AntiSpamDailySendStore(
    private val paths: PlatformPaths,
    private val syncDirectory: (Path) -> Unit = ::syncDirectoryEntries,
) {
    // Reject ambiguous files: with a repeated key or a second document, a lenient
    // parser would silently pick one of two counts.
    private val mapper: ObjectMapper = jacksonObjectMapper()
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val preparedDirectories = ConcurrentHashMap.newKeySet<Path>()

    internal val rootDirectory: Path
        get() = paths.applicationDataDirectory.resolve(DIRECTORY_NAME)

    internal fun stateFileFor(account: String): Path =
        accountDirectory(account).resolve(STATE_FILE_NAME)

    internal sealed interface ConsumeResult {
        data class Admitted(val newCount: Long, val timestamp: Instant) : ConsumeResult
        data class Rejected(
            val currentCount: Long,
            val remaining: Long,
            val timestamp: Instant,
        ) : ConsumeResult
    }

    /**
     * Acquires the per-account file lock, reads the current UTC time from
     * [clock] AFTER waiting on the lock, verifies the persisted count for that
     * UTC day stays within [cap] when adding [cost], and durably writes the
     * updated count before returning [ConsumeResult.Admitted].
     */
    fun tryConsume(account: String, clock: Clock, cost: Int, cap: Int): ConsumeResult {
        require(cost > 0) { "Message cost must be positive" }
        require(cap > 0) { "Global daily send cap must be positive" }

        val root = rootDirectory
        val accountDir = accountDirectory(account)
        val stateFile = accountDir.resolve(STATE_FILE_NAME)

        return try {
            prepareAccountDirectory(root, accountDir)

            DurableFiles.lockedPrepared(accountDir) {
                val nowInstant = clock.instant()
                val today = nowInstant.atOffset(ZoneOffset.UTC).toLocalDate()
                val stored = readState(stateFile)
                val current = when {
                    stored == null -> 0L
                    stored.date.isBefore(today) -> 0L
                    stored.date == today -> stored.count
                    else -> throw DailySendStoreException(
                        "account-wide daily send cap state has future date ${stored.date} ahead of UTC $today; " +
                            "refusing send rather than resetting count",
                    )
                }

                val capLong = cap.toLong()
                val costLong = cost.toLong()
                if (current >= capLong || costLong > capLong - current) {
                    val remaining = (capLong - current).coerceAtLeast(0L)
                    ConsumeResult.Rejected(currentCount = current, remaining = remaining, timestamp = nowInstant)
                } else {
                    val updated = current + costLong
                    writeState(stateFile, DailySendRecord(date = today, count = updated))
                    ConsumeResult.Admitted(newCount = updated, timestamp = nowInstant)
                }
            }
        } catch (error: DailySendStoreException) {
            throw error
        } catch (error: McpCallCancelledException) {
            throw error
        } catch (error: TelegramTimeoutException) {
            throw error
        } catch (error: Exception) {
            throw DailySendStoreException(
                "account-wide daily send cap state could not be read or saved; refusing send rather than resetting count",
                error,
            )
        }
    }

    private fun prepareAccountDirectory(root: Path, accountDir: Path) {
        ensureRegularDirectoryIfExists(root)
        ensureRegularDirectoryIfExists(accountDir)
        if (accountDir in preparedDirectories && Files.isDirectory(accountDir, NOFOLLOW_LINKS)) {
            return
        }
        DurableFiles.privateDirectory(root)
        DurableFiles.privateDirectory(accountDir)
        // The directories may be new: persist their own entries before the first counter relies on them.
        syncDirectory(root.parent)
        syncDirectory(root)
        if (preparedDirectories.size >= MAX_PREPARED_CACHE_SIZE) {
            preparedDirectories.clear()
        }
        preparedDirectories.add(accountDir)
    }

    private fun readState(file: Path): DailySendRecord? {
        if (Files.notExists(file, NOFOLLOW_LINKS)) return null
        try {
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                throw IOException("State path is not a regular file")
            }
            val size = Files.size(file)
            if (size <= 0L || size > MAX_STATE_FILE_BYTES) {
                throw IOException("State file size $size is outside valid bounds")
            }
            val raw = Files.readString(file, Charsets.UTF_8)
            val tree = mapper.readTree(raw) as? ObjectNode
                ?: throw IOException("State JSON must be an object")

            val keys = tree.fieldNames().asSequence().toSet()
            if (keys != ALLOWED_KEYS) {
                throw IOException("State JSON must contain only date and count")
            }
            val dateNode = tree.get("date")
            val countNode = tree.get("count")
            if (dateNode == null || !dateNode.isTextual) {
                throw IOException("State JSON date must be a string")
            }
            if (countNode == null || !countNode.isIntegralNumber || !countNode.canConvertToLong()) {
                throw IOException("State JSON count must be an integer")
            }
            val date = LocalDate.parse(dateNode.asText())
            val count = countNode.longValue()
            if (count < 0L) {
                throw IOException("State JSON count must be non-negative")
            }
            return DailySendRecord(date = date, count = count)
        } catch (error: Exception) {
            throw DailySendStoreException(
                "account-wide daily send cap state could not be read; refusing send rather than resetting count",
                error,
            )
        }
    }

    private fun writeState(file: Path, record: DailySendRecord) {
        try {
            if (Files.exists(file, NOFOLLOW_LINKS) && (Files.isSymbolicLink(file) || !Files.isRegularFile(file, NOFOLLOW_LINKS))) {
                throw IOException("State target is not a regular file")
            }
            val payload = linkedMapOf<String, Any>(
                "date" to record.date.toString(),
                "count" to record.count,
            )
            DurableFiles.write(file, mapper.writeValueAsBytes(payload))
            // The rename is durable only once the directory is synced; without this a
            // power loss after the send could bring the old count back.
            syncDirectory(file.parent)
        } catch (error: Exception) {
            throw DailySendStoreException(
                "account-wide daily send cap state could not be saved; refusing send rather than resetting count",
                error,
            )
        }
    }

    private fun ensureRegularDirectoryIfExists(path: Path) {
        if (Files.exists(path, NOFOLLOW_LINKS) && (Files.isSymbolicLink(path) || !Files.isDirectory(path, NOFOLLOW_LINKS))) {
            throw IOException("Expected regular directory at ${path.fileName}")
        }
    }

    private fun accountDirectory(account: String): Path =
        rootDirectory.resolve(accountDigest(account))

    private data class DailySendRecord(
        val date: LocalDate,
        val count: Long,
    )

    internal class DailySendStoreException(
        override val message: String,
        cause: Throwable? = null,
    ) : RuntimeException(message, cause)

    companion object {
        const val DIRECTORY_NAME = "anti-spam-daily-sends"
        private const val STATE_FILE_NAME = "daily-send-count.json"
        private const val MAX_STATE_FILE_BYTES = 256L
        private const val MAX_PREPARED_CACHE_SIZE = 1_024
        private val ALLOWED_KEYS = setOf("date", "count")

        /**
         * Forces a directory's entries to disk on POSIX systems. Windows offers no
         * such call (a directory cannot be opened as a file), so there a power loss
         * right after the rename can still restore the previous count.
         */
        private fun syncDirectoryEntries(directory: Path) {
            if ("posix" !in directory.fileSystem.supportedFileAttributeViews()) return
            FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
        }

        internal fun accountDigest(account: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(account.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

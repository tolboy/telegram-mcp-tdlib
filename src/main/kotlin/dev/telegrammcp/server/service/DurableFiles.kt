package dev.telegrammcp.server.service

import dev.telegrammcp.server.client.McpCallCancellation
import dev.telegrammcp.server.client.McpCallCancelledException
import dev.telegrammcp.server.client.ToolCallDeadline
import dev.telegrammcp.server.exception.TelegramTimeoutException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock

/** Never publish a cursor before its data. Fail closed if atomic replacement is unavailable. */
internal object DurableFiles {
    private class LocalLock(val lock: ReentrantLock = ReentrantLock(), var refs: Int = 0)

    /**
     * Per-directory in-JVM locks prevent two threads in the same JVM from
     * opening concurrent FileChannels to the same `store.lock` (which would
     * trigger OverlappingFileLockException polling and on POSIX could release
     * another thread's fcntl lock on channel close). Refcounted under CHM's
     * per-key compute lock so idle entries are always removed without a
     * delete/recreate race.
     */
    private val localLocks = ConcurrentHashMap<Path, LocalLock>()

    internal fun activeLocalLockCount(): Int = localLocks.size

    fun privateDirectory(path: Path) {
        Files.createDirectories(path)
        val posix = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        if (posix != null) posix.setPermissions(PosixFilePermissions.fromString("rwx------"))
        else {
            val acl = requireNotNull(Files.getFileAttributeView(path, AclFileAttributeView::class.java)) { "Private state requires filesystem ACL support" }
            acl.acl = listOf(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(acl.owner)
                .setPermissions(*AclEntryPermission.entries.toTypedArray())
                .setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT).build())
        }
    }

    fun <T> locked(directory: Path, action: () -> T): T {
        val key = lockKey(directory)
        val local = checkNotNull(acquireLocalLock(key) { Long.MAX_VALUE })
        return try {
            privateDirectory(directory)
            FileChannel.open(directory.resolve("store.lock"), CREATE, WRITE).use { channel ->
                checkNotNull(acquireStoreLock(channel) { Long.MAX_VALUE }).use { action() }
            }
        } finally {
            releaseLocalLock(key, local)
        }
    }

    /** Cross-process lock for a directory already secured by [privateDirectory]. */
    fun <T> lockedPrepared(directory: Path, action: () -> T): T {
        val key = lockKey(directory)
        val local = checkNotNull(acquireLocalLock(key) { Long.MAX_VALUE })
        return try {
            FileChannel.open(directory.resolve("store.lock"), CREATE, WRITE).use { channel ->
                checkNotNull(acquireStoreLock(channel) { Long.MAX_VALUE }).use { action() }
            }
        } finally {
            releaseLocalLock(key, local)
        }
    }

    /** An immediate try is allowed even if the caller's wait budget is exhausted. */
    fun <T : Any> tryLockedPrepared(directory: Path, remainingNanos: () -> Long, action: () -> T): T? {
        val key = lockKey(directory)
        val local = acquireLocalLock(key, remainingNanos) ?: return null
        return try {
            FileChannel.open(directory.resolve("store.lock"), CREATE, WRITE).use { channel ->
                acquireStoreLock(channel, remainingNanos)?.use { action() }
            }
        } finally {
            releaseLocalLock(key, local)
        }
    }

    private fun lockKey(directory: Path): Path = directory.toAbsolutePath().normalize()

    private fun acquireLocalLock(key: Path, remainingNanos: () -> Long): LocalLock? {
        val entry = checkNotNull(localLocks.compute(key) { _, existing ->
            (existing ?: LocalLock()).apply { refs++ }
        })
        var acquired = false
        try {
            acquired = tryAcquireReentrantLock(entry.lock, remainingNanos)
            return if (acquired) entry else null
        } finally {
            if (!acquired) releaseLocalLockRef(key, entry)
        }
    }

    private fun releaseLocalLock(key: Path, entry: LocalLock) {
        try {
            entry.lock.unlock()
        } finally {
            releaseLocalLockRef(key, entry)
        }
    }

    private fun releaseLocalLockRef(key: Path, entry: LocalLock) {
        localLocks.computeIfPresent(key) { _, current ->
            if (current !== entry) current
            else {
                current.refs--
                if (current.refs == 0) null else current
            }
        }
    }

    private fun tryAcquireReentrantLock(lock: ReentrantLock, remainingNanos: () -> Long): Boolean {
        val started = System.nanoTime()
        while (true) {
            McpCallCancellation.throwIfLocalWait("state-store")
            val remaining = ToolCallDeadline.remainingNanos() ?: Long.MAX_VALUE
            if (remaining <= 0) {
                throw TelegramTimeoutException(
                    "state-store", TelegramTimeoutException.Reason.TOOL_DEADLINE,
                    requestSent = false, retryable = !ToolCallDeadline.writeDispatched(),
                    waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                ).apply { healthFailure = false }
            }
            if (lock.tryLock()) return true
            val left = minOf(remaining, remainingNanos())
            if (left <= 0) return false
            try {
                if (lock.tryLock(minOf(left, 50_000_000L), TimeUnit.NANOSECONDS)) return true
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                McpCallCancellation.throwIfLocalWait("state-store")
                throw interrupted
            }
        }
    }

    /** Wait only for the lock; cancellation never interrupts already-started disk writes. */
    private fun acquireStoreLock(channel: FileChannel, remainingNanos: () -> Long): FileLock? {
        val started = System.nanoTime()
        val pause = CompletableFuture<Unit>()
        while (true) {
            McpCallCancellation.throwIfLocalWait("state-store")
            val remaining = ToolCallDeadline.remainingNanos() ?: Long.MAX_VALUE
            if (remaining <= 0) {
                throw TelegramTimeoutException(
                    "state-store", TelegramTimeoutException.Reason.TOOL_DEADLINE,
                    requestSent = false, retryable = !ToolCallDeadline.writeDispatched(),
                    waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                ).apply { healthFailure = false }
            }
            val acquired = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            if (acquired != null) return acquired
            val left = minOf(remaining, remainingNanos())
            if (left <= 0) return null
            try {
                McpCallCancellation.await(pause, minOf(left, 50_000_000L))
            } catch (_: TimeoutException) {
                // Another process or another local store instance still owns it.
            } catch (cancelled: McpCallCancelledException) {
                McpCallCancellation.throwIfLocalWait("state-store")
                throw cancelled
            }
        }
    }

    /** Append and flush. A failed write is cut back so no torn record precedes later appends. */
    fun append(path: Path, bytes: ByteArray) {
        FileChannel.open(path, WRITE, APPEND).use { channel ->
            val start = channel.size()
            try {
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            } catch (failure: IOException) {
                runCatching { channel.truncate(start) }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
    }

    fun write(path: Path, bytes: ByteArray) {
        Files.createDirectories(path.parent)
        val temporary = Files.createTempFile(path.parent, ".pending-", ".tmp")
        try {
            FileChannel.open(temporary, WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temporary) }
    }
}

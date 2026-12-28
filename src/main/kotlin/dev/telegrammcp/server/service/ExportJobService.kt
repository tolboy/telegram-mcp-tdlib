package dev.telegrammcp.server.service

import com.fasterxml.jackson.databind.ObjectMapper
import dev.telegrammcp.server.client.TelegramAccountContext
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.client.ToolCallDeadline
import dev.telegrammcp.server.exception.TelegramBusyException
import dev.telegrammcp.server.exception.TelegramTimeoutException
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.security.AccessPermissionService
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ExportJob(val jobId: String, val chatId: Long, val status: String = "PAUSED", val cursor: Long = 0,
    val pages: Int = 0, val messageCount: Long = 0, val reason: String? = null)
data class ExportJobResult(val job: ExportJob, val messages: List<TelegramMessage> = emptyList(),
    val page: Int? = null, val scope: String = "accessible_history_at_fetch_time")

/** Pull-driven jobs: each resume commits at most one page under the caller's current authority. */
@Service
class ExportJobService(private val paths: PlatformPaths, private val mapper: ObjectMapper,
    private val accounts: TelegramAccountContext, private val client: TelegramClientService,
    private val guard: GuardrailService) {

    private data class JobKey(val scopeDirectory: Path, val jobId: String)

    /**
     * In-flight resumes in this JVM, keyed by (scope directory, jobId).
     * Bounded by active concurrent resumes; added under store.lock before the
     * Telegram fetch and always removed in finally, avoiding delete/recreate races.
     */
    private val activeResumes: MutableSet<JobKey> = ConcurrentHashMap.newKeySet()

    internal fun activeResumeCount(): Int = activeResumes.size

    private fun directory(): Path = paths.applicationDataDirectory.resolve("exports").resolve(
        MessageDigest.getInstance("SHA-256").digest(
            (accounts.currentAccount() + "\u0000" + AccessPermissionService.clientIdentity()).toByteArray()
        ).joinToString("") { "%02x".format(it) })

    fun create(chatId: Long): ExportJobResult {
        guard.validateChatAccess(chatId)
        val root = directory()
        return DurableFiles.locked(root) {
            // Access can change while this call waits for store.lock, for example when a
            // chat is registered as sensitive. Recheck before the job consumes a slot.
            guard.validateChatAccess(chatId)
            require(Files.list(root).use { it.filter { p -> p.fileName.toString().endsWith(".json") }.count() } < 100) {
                "Export job limit reached (100); remove old jobs with action=delete"
            }
            val job = ExportJob(UUID.randomUUID().toString(), chatId)
            save(root, job)
            ExportJobResult(job)
        }
    }

    fun operate(id: String, action: String, page: Int? = null): ExportJobResult {
        require(id.matches(JOB_ID_PATTERN)) { "Invalid job_id" }
        val root = directory()
        if (action == "resume") return resume(root, id)
        return DurableFiles.locked(root) {
            val (file, job) = loadAuthorizedJob(root, id)
            when (action) {
                "status" -> ExportJobResult(job)
                "cancel" -> ExportJobResult(job.copy(status = "CANCELLED").also { save(root, it) })
                "delete" -> {
                    // All names are derived from a validated UUID and bounded committed page count.
                    for (index in 0..job.pages) Files.deleteIfExists(root.resolve("$id-$index.page"))
                    Files.delete(file)
                    ExportJobResult(job.copy(status = "DELETED"))
                }
                "page" -> {
                    require(page != null && page in 0 until job.pages) { "page must identify a committed page (zero based)" }
                    @Suppress("UNCHECKED_CAST")
                    val messages = mapper.readValue(Files.readAllBytes(root.resolve("$id-$page.page")),
                        mapper.typeFactory.constructCollectionType(List::class.java, TelegramMessage::class.java)) as List<TelegramMessage>
                    ExportJobResult(job, messages, page)
                }
                else -> throw IllegalArgumentException("action must be start, resume, status, cancel, page or delete")
            }
        }
    }

    private fun resume(root: Path, id: String): ExportJobResult {
        val key = JobKey(root.toAbsolutePath().normalize(), id)
        var reserved = false
        try {
            val preparation = DurableFiles.locked(root) {
                val (_, job) = loadAuthorizedJob(root, id)
                require(job.status != "CANCELLED") { "Cancelled jobs cannot resume" }
                if (job.status == "COMPLETE") return@locked null to ExportJobResult(job)
                require(job.pages < 10_000) { "Export page limit reached" }
                reserved = activeResumes.add(key)
                if (!reserved) {
                    throw resumeBusy(
                        id,
                        "Export job '$id' already has a resume in progress; retry after it finishes",
                    )
                }
                job to null
            }
            preparation.second?.let { return it }
            val snapshot = checkNotNull(preparation.first)

            // No store-wide or JVM-wide lock is held during the Telegram read so
            // status/page/cancel/delete and other jobs remain responsive.
            // TDLib OrderedMessages::get_history excludes the anchor at offset=0.
            // Keep its ID intact: subtracting one can produce an invalid TDLib message ID.
            val raw = client.getHistory(snapshot.chatId, snapshot.cursor, 0, 100)
            require(raw.all { it.chatId == snapshot.chatId && it.messageId > 0 }) {
                "History returned an unexpected chat or message ID"
            }
            val messages = raw.filter { snapshot.cursor == 0L || it.messageId < snapshot.cursor }.distinctBy { it.messageId }

            var enteredCommitLock = false
            return try {
                DurableFiles.locked(root) {
                    enteredCommitLock = true
                    val (_, current) = loadAuthorizedJob(root, id)
                    require(current.status != "CANCELLED") { "Cancelled jobs cannot resume" }
                    if (current != snapshot) {
                        throw resumeBusy(
                            id,
                            "Export job '$id' changed after history was fetched; another resume committed first",
                            STALE_RESUME_NEXT_ACTION,
                        )
                    }
                    if (raw.isEmpty()) {
                        return@locked ExportJobResult(
                            current.copy(status = "COMPLETE", reason = "empty_history_page").also { save(root, it) },
                        )
                    }
                    if (messages.isEmpty()) {
                        return@locked ExportJobResult(
                            current.copy(reason = "cursor_did_not_advance").also { save(root, it) },
                        )
                    }
                    DurableFiles.write(root.resolve("$id-${current.pages}.page"), mapper.writeValueAsBytes(messages))
                    val updated = current.copy(
                        cursor = messages.minOf { it.messageId },
                        pages = current.pages + 1,
                        messageCount = current.messageCount + messages.size,
                        reason = null,
                    )
                    save(root, updated)
                    ExportJobResult(updated)
                }
            } catch (error: TelegramTimeoutException) {
                if (enteredCommitLock) throw error
                throw commitLockWaitFailed(id, error)
            }
        } finally {
            if (reserved) activeResumes.remove(key)
        }
    }

    private fun loadAuthorizedJob(root: Path, id: String): Pair<Path, ExportJob> {
        val file = root.resolve("$id.json")
        require(Files.exists(file)) { "Unknown job in this account/client scope" }
        val job = mapper.readValue(Files.readAllBytes(file), ExportJob::class.java)
        guard.validateChatAccess(job.chatId)
        return file to job
    }

    private fun resumeBusy(id: String, message: String, nextAction: String? = null) = TelegramBusyException(
        account = "export-job:$id",
        maxConcurrentCalls = 1,
        retryable = !ToolCallDeadline.writeDispatched(),
        message = message,
        nextAction = nextAction,
    )

    private fun commitLockWaitFailed(id: String, error: TelegramTimeoutException): TelegramTimeoutException {
        val cancelled = error.reason == TelegramTimeoutException.Reason.LOCAL_CANCEL
        return TelegramTimeoutException(
            request = "export-job:$id",
            reason = error.reason,
            requestSent = true,
            retryable = error.retryable,
            waitedMillis = error.waitedMillis,
            cause = error,
            nextAction = if (cancelled) COMMIT_LOCK_CANCELLED_NEXT_ACTION else COMMIT_LOCK_TIMEOUT_NEXT_ACTION,
            message = if (cancelled) {
                "Export job '$id' fetched history, then the local wait for the job store lock was cancelled before saving"
            } else {
                "Export job '$id' fetched history, then timed out waiting for the job store lock before saving"
            },
        ).apply { healthFailure = false }
    }

    private fun save(root: Path, job: ExportJob) =
        DurableFiles.write(root.resolve("${job.jobId}.json"), mapper.writeValueAsBytes(job))

    companion object {
        private val JOB_ID_PATTERN = Regex("[a-f0-9-]{36}")
        private const val STALE_RESUME_NEXT_ACTION =
            "History was fetched, then another resume updated this job, so this result was not saved. " +
                "Check status before retrying resume."
        private const val COMMIT_LOCK_TIMEOUT_NEXT_ACTION =
            "History was fetched, then waiting for the job store lock timed out, so nothing was saved by this call. " +
                "Check status before resuming."
        private const val COMMIT_LOCK_CANCELLED_NEXT_ACTION =
            "History was fetched, then the local wait for the job store lock was cancelled, so nothing was saved by this call. " +
                "Check status before resuming."
    }
}

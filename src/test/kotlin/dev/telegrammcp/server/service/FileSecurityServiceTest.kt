package dev.telegrammcp.server.service

import dev.telegrammcp.server.config.ServerModeProperties
import dev.telegrammcp.server.config.TdLibProperties
import dev.telegrammcp.server.exception.FileSecurityException
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileSecurityServiceTest {

    @TempDir
    lateinit var tempDir: Path

    private fun serviceWithRoots(vararg roots: String): FileSecurityService {
        val props = ServerModeProperties(
            fileSecurity = ServerModeProperties.FileSecurityProps(
                allowedRoots = roots.toList(),
            ),
        )
        return FileSecurityService(props)
    }

    private fun serviceWithNoRoots(): FileSecurityService {
        val props = ServerModeProperties(
            fileSecurity = ServerModeProperties.FileSecurityProps(
                allowedRoots = emptyList(),
            ),
        )
        return FileSecurityService(props)
    }

    // ── Deny all when no roots ──────────────────────────────────────────────

    @Test
    fun `rejects all paths when no roots configured`() {
        val service = serviceWithNoRoots()
        val ex = assertThrows<FileSecurityException> {
            service.validatePath("/any/path/file.txt")
        }
        assertTrue(ex.message.contains("no allowed roots"))
    }

    // ── Forbidden characters ────────────────────────────────────────────────

    @Test
    fun `rejects path with asterisk`() {
        val service = serviceWithRoots(tempDir.toString())
        assertThrows<FileSecurityException> {
            service.validatePath("$tempDir/*.txt")
        }
    }

    @Test
    fun `rejects path with question mark`() {
        val service = serviceWithRoots(tempDir.toString())
        assertThrows<FileSecurityException> {
            service.validatePath("$tempDir/file?.txt")
        }
    }

    @Test
    fun `rejects path with tilde`() {
        val service = serviceWithRoots(tempDir.toString())
        assertThrows<FileSecurityException> {
            service.validatePath("~/file.txt")
        }
    }

    // ── Path traversal ──────────────────────────────────────────────────────

    @Test
    fun `rejects path traversal with double dots`() {
        val service = serviceWithRoots(tempDir.toString())
        assertThrows<FileSecurityException> {
            service.validatePath("$tempDir/../../../etc/passwd")
        }
    }

    @Test
    fun `rejects path traversal with backslashes`() {
        val service = serviceWithRoots(tempDir.toString())
        assertThrows<FileSecurityException> {
            service.validatePath("$tempDir\\..\\..\\etc\\passwd")
        }
    }

    // ── Allowed roots enforcement ───────────────────────────────────────────

    @Test
    fun `accepts path within allowed root`() {
        val service = serviceWithRoots(tempDir.toString())
        val file = tempDir.resolve("test.txt")

        val result = service.validatePath(file.toString())

        assertEquals(file.toAbsolutePath().normalize(), result)
    }

    @Test
    fun `rejects path outside allowed root`() {
        val service = serviceWithRoots(tempDir.resolve("subdir").toString())
        assertThrows<FileSecurityException> {
            service.validatePath(tempDir.resolve("outside.txt").toString())
        }
    }

    // ── Upload validation ───────────────────────────────────────────────────

    @Test
    fun `upload validation rejects non-existent file`() {
        val service = serviceWithRoots(tempDir.toString())
        assertThrows<FileSecurityException> {
            service.validateForUpload("$tempDir/nonexistent.txt")
        }
    }

    @Test
    fun `upload validation rejects oversized file`() {
        val service = serviceWithRoots(tempDir.toString())
        val file = tempDir.resolve("big.txt")
        // Create a file larger than 1 byte limit for testing
        Files.writeString(file, "hello world content here")

        assertThrows<FileSecurityException> {
            service.validateForUpload(file.toString(), emptySet(), 1)
        }
    }

    @Test
    fun `upload validation rejects wrong extension`() {
        val service = serviceWithRoots(tempDir.toString())
        val file = tempDir.resolve("file.exe")
        Files.writeString(file, "test")

        assertThrows<FileSecurityException> {
            service.validateForUpload(file.toString(), setOf(".txt", ".pdf"), Long.MAX_VALUE)
        }
    }

    @Test
    fun `upload validation accepts correct extension`() {
        val service = serviceWithRoots(tempDir.toString())
        val file = tempDir.resolve("note.ogg")
        Files.writeString(file, "test audio content")

        val result = service.validateForUpload(
            file.toString(),
            setOf(".ogg", ".opus"),
            Long.MAX_VALUE,
        )

        assertTrue(result.toString().endsWith("note.ogg"))
    }

    @Test
    fun `upload validation rejects directories`() {
        val service = serviceWithRoots(tempDir.toString())
        val directory = Files.createDirectory(tempDir.resolve("folder"))

        val ex = assertThrows<FileSecurityException> {
            service.validateForUpload(directory.toString())
        }

        assertTrue(ex.message.contains("regular file"))
    }

    @Test
    fun `a file inside the TDLib database directory is rejected even under an allowed root`() {
        val session = tempDir.resolve("tdlib-session")
        val secret = session.resolve("td.binlog")
        Files.createDirectories(session)
        Files.writeString(secret, "session")
        val upload = tempDir.resolve("uploads").resolve("note.txt")
        Files.createDirectories(upload.parent)
        Files.writeString(upload, "ok")
        val props = ServerModeProperties(
            fileSecurity = ServerModeProperties.FileSecurityProps(
                allowedRoots = listOf(tempDir.toString()),
            ),
        )
        val service = FileSecurityService(
            props,
            tdLibProperties = TdLibProperties(
                database = TdLibProperties.Database(directory = session.toString()),
            ),
        )

        val rejected = assertThrows<FileSecurityException> {
            service.validatePath(secret.toString())
        }
        assertTrue(rejected.message.contains("TDLib session"))
        assertEquals(upload.toRealPath(), service.validateForUpload(upload.toString()))
    }

    @Test
    fun `snapshot copies cannot be read through upload or download paths under a broad allowed root`() {
        val state = tempDir.resolve("state")
        val staged = state.resolve("upload-snapshots/pending/content/private.pdf")
        Files.createDirectories(staged.parent)
        Files.writeString(staged, "another call's private upload")
        val paths = mockk<PlatformPaths> {
            every { applicationDataDirectory } returns state
            every { resolveApplicationPath(any(), any()) } answers { Path.of(firstArg<String>()).toAbsolutePath().normalize() }
        }
        val service = FileSecurityService(ServerModeProperties(fileSecurity = ServerModeProperties.FileSecurityProps(
            allowedRoots = listOf(tempDir.toString()))), paths)
        assertThrows<FileSecurityException> { service.validateForUpload(staged.toString()) }
        assertThrows<FileSecurityException> { service.validateForDownload(staged.resolveSibling("new.pdf").toString()) }
    }

    @Test
    fun `session backup secrets cannot be uploaded or overwritten even under a broad allowed root`() {
        val state = tempDir.resolve("state")
        val backup = state.resolve("tdlib-backups/work/test-backup/td.binlog")
        Files.createDirectories(backup.parent)
        Files.writeString(backup, "synthetic backup bytes")
        val paths = mockk<PlatformPaths> {
            every { applicationDataDirectory } returns state
            every { resolveApplicationPath(any(), any()) } answers { Path.of(firstArg<String>()).toAbsolutePath().normalize() }
        }
        val service = FileSecurityService(ServerModeProperties(fileSecurity = ServerModeProperties.FileSecurityProps(
            allowedRoots = listOf(tempDir.toString()))), paths)
        assertThrows<FileSecurityException> { service.validateForUpload(backup.toString()) }
        assertThrows<FileSecurityException> { service.validateForDownload(backup.toString()) }
        assertThrows<FileSecurityException> { service.validateForDownload(backup.resolveSibling("new-backup.bin").toString()) }
        assertEquals("synthetic backup bytes", Files.readString(backup))
    }

    @Test
    fun `the audit file is private while its neighbours stay available`() {
        val audit = Files.writeString(tempDir.resolve("mcp-audit.jsonl"), "synthetic record")
        val report = Files.writeString(tempDir.resolve("report.txt"), "synthetic report")
        val service = FileSecurityService(ServerModeProperties(
            fileSecurity = ServerModeProperties.FileSecurityProps(allowedRoots = listOf(tempDir.toString())),
            audit = ServerModeProperties.AuditProps(file = audit.toString()),
        ))
        assertThrows<FileSecurityException> { service.validateForUpload(audit.toString()) }
        assertThrows<FileSecurityException> { service.validateForDownload(audit.toString()) }
        service.validateForUpload(report.toString())
    }

    @Test
    fun `rotated audit files and audit lock file are blocked for upload and download while neighbours stay available`() {
        val audit = Files.writeString(tempDir.resolve("mcp-audit.jsonl"), "active record")
        val rotated1 = Files.writeString(tempDir.resolve("mcp-audit.jsonl.1"), "rotated 1")
        val rotated10 = Files.writeString(tempDir.resolve("mcp-audit.jsonl.10"), "rotated 10")
        val lock = Files.writeString(tempDir.resolve("mcp-audit.jsonl.lock"), "")
        val neighbour = Files.writeString(tempDir.resolve("mcp-audit.jsonl.notes.txt"), "safe neighbour")
        val service = FileSecurityService(ServerModeProperties(
            fileSecurity = ServerModeProperties.FileSecurityProps(allowedRoots = listOf(tempDir.toString())),
            audit = ServerModeProperties.AuditProps(file = audit.toString()),
        ))
        for (protected in listOf(audit, rotated1, rotated10, lock)) {
            assertThrows<FileSecurityException>("upload should block ${protected.fileName}") {
                service.validateForUpload(protected.toString())
            }
            assertThrows<FileSecurityException>("download should block ${protected.fileName}") {
                service.validateForDownload(protected.toString())
            }
        }
        assertThrows<FileSecurityException>("download should block future rotated file") {
            service.validateForDownload(tempDir.resolve("mcp-audit.jsonl.2").toString())
        }
        assertThrows<FileSecurityException>("case-variant rotated file should be blocked on every system") {
            service.validateForDownload(tempDir.resolve("MCP-AUDIT.JSONL.3").toString())
        }
        assertThrows<FileSecurityException>("case-variant lock file should be blocked on every system") {
            service.validateForDownload(tempDir.resolve("MCP-AUDIT.JSONL.LOCK").toString())
        }
        service.validateForUpload(neighbour.toString())
    }

    @Test
    fun `case-variant audit siblings are blocked for upload and on case-sensitive filesystems`() {
        val uploadRoot = Files.createDirectory(tempDir.resolve("case-upload"))
        val existingCaseArchive = Files.writeString(uploadRoot.resolve("Audit.jsonl.1"), "retained audit")
        val existingCaseLock = Files.writeString(uploadRoot.resolve("Audit.jsonl.LOCK"), "lock")
        val allowedNeighbour = Files.writeString(uploadRoot.resolve("Audit.jsonl.notes.txt"), "safe neighbour")
        val configured = uploadRoot.resolve("audit.jsonl")
        val diskService = FileSecurityService(ServerModeProperties(
            fileSecurity = ServerModeProperties.FileSecurityProps(allowedRoots = listOf(uploadRoot.toString())),
            audit = ServerModeProperties.AuditProps(file = configured.toString()),
        ))
        assertThrows<FileSecurityException>("upload should block case-variant rotated archive") {
            diskService.validateForUpload(existingCaseArchive.toString())
        }
        assertThrows<FileSecurityException>("upload should block case-variant lock file") {
            diskService.validateForUpload(existingCaseLock.toString())
        }
        assertEquals(allowedNeighbour.toRealPath(), diskService.validateForUpload(allowedNeighbour.toString()))

        val archiveZip = tempDir.resolve("case-sensitive.zip")
        java.nio.file.FileSystems.newFileSystem(
            java.net.URI.create("jar:${archiveZip.toUri()}"),
            mapOf("create" to "true"),
        ).use { zipFs ->
            val uploads = Files.createDirectories(zipFs.getPath("/uploads"))
            val zipConfigured = uploads.resolve("audit.jsonl")
            val caseSibling = Files.writeString(uploads.resolve("Audit.jsonl.1"), "retained audit")
            val caseLock = Files.writeString(uploads.resolve("AUDIT.JSONL.LOCK"), "")
            val caseActive = Files.writeString(uploads.resolve("Audit.jsonl"), "active alias")
            val zipNeighbour = Files.writeString(uploads.resolve("Audit.jsonl.notes.txt"), "safe neighbour")
            assertTrue(uploads.resolve("a") != uploads.resolve("A"))

            val paths = mockk<PlatformPaths> {
                every { applicationDataDirectory } returns tempDir.resolve("state")
                every { resolveApplicationPath(any(), any()) } answers {
                    val raw = firstArg<String>()
                    if (raw == "audit.jsonl") zipConfigured else Path.of(raw).toAbsolutePath().normalize()
                }
            }
            val zipService = FileSecurityService(
                ServerModeProperties(
                    fileSecurity = ServerModeProperties.FileSecurityProps(allowedRoots = listOf(tempDir.toString())),
                    audit = ServerModeProperties.AuditProps(file = "audit.jsonl"),
                ),
                paths,
            )
            assertTrue(zipService.overlapsProtectedAuditArtifact(caseSibling), "Audit.jsonl.1 must be blocked")
            assertTrue(zipService.overlapsProtectedAuditArtifact(caseLock), "AUDIT.JSONL.LOCK must be blocked")
            assertTrue(zipService.overlapsProtectedAuditArtifact(caseActive), "Audit.jsonl must be blocked")
            assertTrue(!zipService.overlapsProtectedAuditArtifact(zipNeighbour), "Unrelated neighbour must stay allowed")
        }
    }

    @Test
    fun `configured audit siblings stay protected when the active file is a symlink`() {
        val root = Files.createDirectory(tempDir.resolve("uploads"))
        val current = Files.writeString(root.resolve("current.log"), "live target")
        val archive = Files.writeString(root.resolve("audit.jsonl.1"), "rotated archive")
        val lock = Files.writeString(root.resolve("audit.jsonl.lock"), "lock")
        val unrelatedSibling = Files.writeString(root.resolve("current.log.1"), "not a configured sibling")
        val notes = Files.writeString(root.resolve("notes.txt"), "notes")
        val link = root.resolve("audit.jsonl")
        val created = runCatching { Files.createSymbolicLink(link, current.fileName) }.isSuccess
        assumeTrue(created, "Symbolic links are unavailable for this test user")

        val service = FileSecurityService(ServerModeProperties(
            fileSecurity = ServerModeProperties.FileSecurityProps(allowedRoots = listOf(root.toString())),
            audit = ServerModeProperties.AuditProps(file = link.toString()),
        ))
        assertThrows<FileSecurityException>("rotated sibling of the configured name") {
            service.validateForUpload(archive.toString())
        }
        assertThrows<FileSecurityException>("lock sibling of the configured name") {
            service.validateForUpload(lock.toString())
        }
        assertThrows<FileSecurityException>("future rotated sibling of the configured name") {
            service.validateForDownload(root.resolve("audit.jsonl.2").toString())
        }
        service.validateForUpload(notes.toString())
        service.validateForUpload(unrelatedSibling.toString())
    }

    @Test
    fun `internal MCP state is private when its parent is allowed for file operations`() {
        val state = Files.createDirectory(tempDir.resolve("state"))
        val paths = mockk<PlatformPaths> {
            every { applicationDataDirectory } returns state
            every { resolveApplicationPath(any(), any()) } answers { Path.of(firstArg<String>()).toAbsolutePath().normalize() }
        }
        val service = FileSecurityService(ServerModeProperties(fileSecurity = ServerModeProperties.FileSecurityProps(
            allowedRoots = listOf(tempDir.toString()))), paths)

        val internalFiles = listOf(
            "changes/default.jsonl",
            "exports/account-scope/job-0.page",
            "send-operations/scope/receipts.jsonl",
            "account-artifact-owners/default.owner",
            "anti-spam-daily-sends/scope/daily-send-count.json",
            "daemon/api-key",
        )
        for (relativePath in internalFiles) {
            val file = state.resolve(relativePath)
            Files.createDirectories(file.parent)
            Files.writeString(file, "synthetic state")
            assertThrows<FileSecurityException>("upload: $relativePath") { service.validateForUpload(file.toString()) }
            assertThrows<FileSecurityException>("overwrite: $relativePath") { service.validateForDownload(file.toString()) }
            val newTarget = file.parent.resolve("new/target.txt")
            assertThrows<FileSecurityException>("new destination: $relativePath") {
                service.validateForDownload(newTarget.toString())
            }
            assertTrue(Files.notExists(newTarget.parent))
        }

        val media = Files.createDirectory(state.resolve("media"))
        val upload = Files.writeString(media.resolve("source.txt"), "user media")
        assertEquals(upload.toRealPath(), service.validateForUpload(upload.toString()))
        val destination = media.resolve("target.txt")
        assertEquals(media.toRealPath().resolve("target.txt"), service.validateForDownload(destination.toString()))
    }

    @Test
    fun `POSIX hard links cannot alias an outside file into an allowed upload root`() {
        assumeTrue("unix" in tempDir.fileSystem.supportedFileAttributeViews(), "POSIX link-count policy is unavailable")
        val allowed = Files.createDirectory(tempDir.resolve("allowed"))
        val outside = Files.writeString(tempDir.resolve("outside.bin"), "protected test bytes")
        val alias = Files.createLink(allowed.resolve("looks-safe.pdf"), outside)
        assertThrows<FileSecurityException> { serviceWithRoots(allowed.toString()).validateForUpload(alias.toString()) }
    }

    // ── Download validation ─────────────────────────────────────────────────

    @Test
    fun `download validation creates parent directory`() {
        val service = serviceWithRoots(tempDir.toString())
        val targetDir = tempDir.resolve("downloads/subdir/file.txt")

        service.validateForDownload(targetDir.toString())

        assertTrue(Files.isDirectory(targetDir.parent))
    }

    @Test
    fun `download validation rejects symlink escapes outside allowed roots`() {
        val outsideDir = Files.createTempDirectory("telegram-mcp-outside-")
        val link = tempDir.resolve("escape")
        assumeTrue(createSymlinkIfSupported(link, outsideDir), "Symbolic links are not supported in this environment")

        val service = serviceWithRoots(tempDir.toString())

        assertThrows<FileSecurityException> {
            service.validateForDownload(link.resolve("secret.txt").toString())
        }
    }

    private fun createSymlinkIfSupported(link: Path, target: Path): Boolean {
        return try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: FileSystemException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: IOException) {
            false
        }
    }
}

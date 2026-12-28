package dev.telegrammcp.server.security

import dev.telegrammcp.server.service.AntiSpamGuardService
import dev.telegrammcp.server.service.OperationGuardService
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.readText
import kotlin.streams.asSequence
import kotlin.test.assertTrue

/**
 * Guards the guard: every tool listed in [OperationGuardService.WRITE_TOOLS]
 * must invoke `operationGuardService.checkPermission(...)` or
 * `RecoverableSend.execute(...)` in its handler source file. The operation
 * guard is the single entry point for read-only enforcement, destructive-tool
 * confirmation, and the anti-spam rate limiter; a write tool that skips it
 * (or calls only `RecoverableSend.check(...)`, which checks policy without
 * charging quota) silently loses anti-spam protection.
 *
 * This is a source-level check because the guard call is a per-tool
 * convention rather than a framework hook. Files hosting several tool classes
 * must contain at least as many quota guard calls as write tools, which keeps
 * the check honest for grouped handlers (ChatFolderTools, P3SettingsTools, ...).
 */
class WriteToolGuardCoverageTest {

    @Test
    fun `every write tool source calls the operation guard`() {
        val toolFiles = toolSourceFiles()

        val discoveredWriteTools = mutableSetOf<String>()
        val violations = mutableListOf<String>()

        toolFiles.forEach { file ->
            val source = file.readText()
            discoveredWriteTools += writeToolsIn(source)
            guardViolation(file.fileName.toString(), source)?.let { violations += it }
        }

        assertTrue(
            violations.isEmpty(),
            "Write tools missing an OperationGuardService.checkPermission or RecoverableSend.execute call " +
                "(read-only/confirmation/anti-spam bypass):\n" + violations.joinToString("\n"),
        )

        val stalePolicyEntries = OperationGuardService.WRITE_TOOLS - discoveredWriteTools
        assertTrue(
            stalePolicyEntries.isEmpty(),
            "WRITE_TOOLS entries without a matching TOOL_NAME constant " +
                "(renamed or removed tool leaves policy unenforced): ${stalePolicyEntries.sorted()}",
        )
    }

    @Test
    fun `RecoverableSend check alone does not satisfy write tool quota coverage`() {
        val missingExecute = """
            class BrokenSendTool {
                companion object {
                    const val TOOL_NAME = "send_file"
                }
                fun execute() {
                    RecoverableSend.check(operationGuardService, TOOL_NAME, arguments)
                    telegramClient.sendFile(chatId, path)
                }
            }
        """.trimIndent()
        val withExecute = """
            class ValidSendTool {
                companion object {
                    const val TOOL_NAME = "send_file"
                }
                fun execute() {
                    RecoverableSend.check(operationGuardService, TOOL_NAME, arguments)
                    RecoverableSend.execute(sendOperations, operationGuardService, TOOL_NAME, arguments, chatId, emptyList()) {
                        telegramClient.sendFile(chatId, path)
                    }
                }
            }
        """.trimIndent()

        assertTrue(
            guardViolation("BrokenSendTool.kt", missingExecute) != null,
            "A send tool that calls RecoverableSend.check() without RecoverableSend.execute() must fail coverage",
        )
        assertTrue(
            guardViolation("ValidSendTool.kt", withExecute) == null,
            "A send tool that calls RecoverableSend.execute() should pass coverage",
        )
    }

    private fun writeToolsIn(source: String): List<String> =
        TOOL_NAME_PATTERN.findAll(source)
            .map { it.groupValues[1] }
            .filter { it in OperationGuardService.WRITE_TOOLS }
            .toList()

    private fun guardViolation(fileName: String, source: String): String? {
        val writeTools = writeToolsIn(source)
        if (writeTools.isEmpty()) return null

        val guardCalls = QUOTA_GUARD_CALL_PATTERN.findAll(source).count()
        return if (guardCalls < writeTools.size) {
            "$fileName: declares write tool(s) ${writeTools.sorted()} " +
                "but contains only $guardCalls quota guard call(s) (checkPermission or RecoverableSend.execute)"
        } else {
            null
        }
    }

    companion object {
        private val TOOL_NAME_PATTERN = Regex("""const val TOOL_NAME = "([a-z0-9_]+)"""")
        private val QUOTA_GUARD_CALL_PATTERN = Regex("""checkPermission\(|RecoverableSend\.execute\(""")
    }

    @Test
    fun `every write tool is explicitly classified for the account-wide daily send cap`() {
        val sendTools = AntiSpamGuardService.GLOBAL_DAILY_SEND_TOOLS
        val nonSendTools = AntiSpamGuardService.NON_SEND_WRITE_TOOLS

        val overlap = sendTools intersect nonSendTools
        assertTrue(
            overlap.isEmpty(),
            "Write tools listed in both GLOBAL_DAILY_SEND_TOOLS and NON_SEND_WRITE_TOOLS: ${overlap.sorted()}",
        )

        val unclassified = OperationGuardService.WRITE_TOOLS - (sendTools + nonSendTools)
        assertTrue(
            unclassified.isEmpty(),
            "New write tool(s) must be explicitly classified in AntiSpamGuardService.GLOBAL_DAILY_SEND_TOOLS " +
                "or NON_SEND_WRITE_TOOLS: ${unclassified.sorted()}",
        )

        val stale = (sendTools + nonSendTools) - OperationGuardService.WRITE_TOOLS
        assertTrue(
            stale.isEmpty(),
            "Send-cap classification contains tool(s) no longer in OperationGuardService.WRITE_TOOLS: ${stale.sorted()}",
        )
    }

    private fun toolSourceFiles(): List<Path> {
        val toolRoot = locateProjectRoot()
            .resolve(Paths.get("src", "main", "kotlin", "dev", "telegrammcp", "server", "tool"))
        check(Files.isDirectory(toolRoot)) { "Tool source directory not found: $toolRoot" }
        Files.walk(toolRoot).use { stream ->
            return stream.asSequence()
                .filter { it.toString().endsWith(".kt") }
                .toList()
        }
    }

    private fun locateProjectRoot(): Path {
        var dir: Path? = Paths.get(System.getProperty("user.dir")).toAbsolutePath()
        while (dir != null) {
            if (Files.exists(dir.resolve("settings.gradle.kts"))) return dir
            dir = dir.parent
        }
        error("Project root not found upwards from ${System.getProperty("user.dir")}")
    }
}

package dev.telegrammcp.server.cli

import dev.telegrammcp.server.client.AccountCheckRecord
import kotlin.system.exitProcess

/** Command-line entry point for offline-safe TDLib session inspection. */
object SessionMaintenanceCli {
    private data class ClearRequest(val account: String, val confirmed: Boolean, val keepBackup: Boolean)

    fun tryRun(args: Array<String>): Boolean {
        if (args.firstOrNull() != "session") return false
        val command = args.getOrNull(1) ?: "help"
        if (command == "doctor" || command == "logout") TelegramMcpCli.usage {
            require(args.size == 2) { "session $command takes no arguments" }
        }
        when (command) {
            "doctor" -> maintain { printDoctor(it.doctor()) }
            "clear" -> {
                val request = TelegramMcpCli.usage { parseClear(args) }
                maintain {
                    val result = it.clear(request.account, request.confirmed, request.keepBackup)
                    println("${result.message}: account=${result.label}, directory=${result.databaseDirectory}, deleted=${result.deleted}")
                }
            }
            "logout" -> maintain { println(it.doctor().logoutInstruction) }
            "help", "--help", "-h" -> printUsage()
            else -> TelegramMcpCli.usage { error("Unknown session command '$command'. Use 'session help'.") }
        }
        return true
    }

    private fun parseClear(args: Array<String>): ClearRequest {
        val accountIndex = args.indexOf("--account")
        val account = args.getOrNull(accountIndex + 1)?.takeIf { accountIndex >= 2 && !it.startsWith("--") }
            ?: error("session clear requires --account <label>")
        val flags = args.drop(2).filterIndexed { index, _ -> index + 2 !in accountIndex..accountIndex + 1 }
        require(flags.all { it == "--yes" || it == "--no-backup" }) {
            "session clear accepts only --account <label>, --yes and --no-backup"
        }
        return ClearRequest(account, "--yes" in flags, "--no-backup" !in flags)
    }

    /** Refusals name what to do next. The causes stay, because they name the file the system refused to touch. */
    private fun maintain(action: (SessionMaintenance) -> Unit) = try {
        action(SessionMaintenance.fromEnvironment())
    } catch (failure: Exception) {
        System.err.println("error: ${failure.message ?: failure.javaClass.simpleName}")
        generateSequence<Throwable>(failure) { it.cause }.take(5).forEach { error ->
            if (error !== failure) System.err.println("  caused by: $error")
            error.suppressed.forEach { System.err.println("  also failed: $it") }
        }
        exitProcess(FAILURE_EXIT_CODE)
    }

    private const val FAILURE_EXIT_CODE = 1

    private fun printDoctor(report: SessionDoctorReport) {
        println("Telegram MCP session doctor")
        println("application_data_directory=${report.applicationDataDirectory}")
        report.accounts.forEach { account ->
            println("account=${account.label}")
            println("  database_directory=${account.databaseDirectory}")
            println("  exists=${account.exists}")
            println("  tdlib_lock=${account.lock}")
            println("  lock_owner=${account.lockOwner}")
            println("  account_check=${describeAccountCheck(account.accountCheck)}")
            account.stagedDirectories.forEach { staged ->
                println("  staged_directory=$staged (requires manual recovery; stop the owner first)")
            }
        }
        println("login=not checked with Telegram; account_check shows the last sign-in this server recorded, if any")
        println("logout=${report.logoutInstruction}")
        println("clear=${report.clearInstruction}")
    }

    /** One line for the last expected-account check; masked phones only. */
    internal fun describeAccountCheck(record: AccountCheckRecord?): String {
        if (record == null) return "NOT_RUN (no check recorded; it runs each time the server signs in)"
        val details = buildList {
            add("checked_at=${record.checkedAt}")
            record.expectedUserId?.let { add("expected_user_id=$it") }
            record.expectedPhone?.let { add("expected_phone=$it") }
            record.actualUserId?.let { add("actual_user_id=$it") }
            record.actualPhone?.let { add("actual_phone=$it") }
        }
        val summary = "${record.result} (${details.joinToString(", ")})"
        return if (record.accepted) summary else "$summary: ${record.message}"
    }

    private fun printUsage() {
        println("Usage: java -jar telegram-mcp-server.jar session <doctor|logout|clear> [options]")
        println("  session doctor")
        println("  session logout                 # prints the safe running-server logout path")
        println("  session clear --account <label> --yes [--no-backup]")
        println("  Clear keeps an unencrypted copy of session credentials by default. --no-backup skips that copy.")
    }
}

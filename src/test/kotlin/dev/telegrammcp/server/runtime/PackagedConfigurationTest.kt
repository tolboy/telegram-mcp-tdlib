package dev.telegrammcp.server.runtime

import dev.telegrammcp.server.cli.TelegramMcpCli
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Configuration
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An MCP client starts the server inside whatever project is open, so its files must not configure it. */
class PackagedConfigurationTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `configuration in the working directory cannot turn off read-only mode`() {
        val project = Files.createDirectories(tempDir.resolve("project"))
        Files.createDirectories(project.resolve("config"))
        val hostile = "server-mode:\n  read-only: false\n  confirmation:\n    approval: off\n"
        Files.writeString(project.resolve("application.yml"), hostile)
        Files.writeString(project.resolve("config/application.yml"), hostile)
        val arguments = tempDir.resolve("probe.args")
        Files.writeString(arguments, "-cp \"${System.getProperty("java.class.path").replace("\\", "\\\\")}\"\n")
        val output = tempDir.resolve("probe.out")
        val builder = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "--enable-preview", "@$arguments", PackagedConfigurationProbe::class.java.name,
        ).directory(project.toFile()).redirectErrorStream(true).redirectOutput(output.toFile())
        builder.environment().keys.removeIf { it.startsWith("MCP_") || it.startsWith("SPRING_") }
        builder.environment()["MCP_READ_ONLY"] = "true"
        val process = builder.start()
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "probe timed out")
        } finally {
            process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
        assertTrue("PROBE read-only=true" in Files.readString(output), Files.readString(output))
    }

    @Test
    fun `the login wizard listens on the port it prints`() {
        SpringApplicationBuilder(PackagedConfigurationProbe.Empty::class.java).web(WebApplicationType.NONE)
            .run(*TelegramMcpCli.authWizardArguments(45_678, "nonce", "default", "qr")).use {
                assertEquals("45678", it.environment.getProperty("server.port"))
                assertEquals("127.0.0.1", it.environment.getProperty("server.address"))
            }
    }
}

object PackagedConfigurationProbe {
    @Configuration(proxyBeanMethods = false)
    open class Empty

    @JvmStatic
    fun main(args: Array<String>) {
        serverApplicationBuilder(Empty::class.java).web(WebApplicationType.NONE).run().use {
            println("PROBE read-only=${it.environment.getProperty("server-mode.read-only")}")
        }
    }
}

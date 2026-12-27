package dev.telegrammcp.server.security

import dev.telegrammcp.server.TelegramMcpApplication
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.test.context.ActiveProfiles
import org.springframework.web.context.support.StandardServletEnvironment
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Only the global cap is overridden. The omitted per-principal limit must follow it. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = ["mcp.sessions.max-sessions=100"],
)
@ActiveProfiles("test")
class McpSessionLimitDefaultsTest {
    @Autowired lateinit var properties: McpSessionProperties

    @Test fun `omitted per-principal limit is derived from the global cap`() {
        assertEquals(100, properties.maxSessions)
        assertEquals(0, properties.maxPerPrincipal)
        assertEquals(100, properties.resolvedMaxPerPrincipal)
    }

    @Test fun `zero or negative keep-alive-interval fails startup for env var and Spring property`() {
        for (badValue in listOf("0s", "-1s")) {
            val envFailure = assertThrows<Exception>(
                "Expected startup failure for MCP_KEEP_ALIVE_INTERVAL=$badValue",
            ) {
                startHttpContext(env = mapOf("MCP_KEEP_ALIVE_INTERVAL" to badValue))
            }
            assertTrue(
                hasCauseMentioning(envFailure, "keep-alive-interval"),
                "Unexpected startup failure for MCP_KEEP_ALIVE_INTERVAL=$badValue: $envFailure",
            )

            val propFailure = assertThrows<Exception>(
                "Expected startup failure for keep-alive-interval=$badValue",
            ) {
                startHttpContext(
                    properties = mapOf("spring.ai.mcp.server.streamable-http.keep-alive-interval" to badValue),
                )
            }
            assertTrue(
                hasCauseMentioning(propFailure, "keep-alive-interval"),
                "Unexpected startup failure for keep-alive-interval=$badValue: $propFailure",
            )
        }
    }

    private fun startHttpContext(
        env: Map<String, Any> = emptyMap(),
        properties: Map<String, Any> = emptyMap(),
    ) {
        val environment = object : StandardServletEnvironment() {
            override fun customizePropertySources(propertySources: MutablePropertySources) {
                super.customizePropertySources(propertySources)
                val merged = HashMap<String, Any>(systemEnvironment)
                merged.remove("MCP_KEEP_ALIVE_INTERVAL")
                merged.putAll(env)
                propertySources.replace(
                    SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    SystemEnvironmentPropertySource(SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, merged),
                )
            }
        }
        val args = mutableListOf("--server.port=0")
        properties.forEach { (key, value) -> args += "--$key=$value" }
        SpringApplicationBuilder(TelegramMcpApplication::class.java)
            .environment(environment)
            .web(WebApplicationType.SERVLET)
            .profiles("test")
            .run(*args.toTypedArray())
            .close()
    }

    private fun hasCauseMentioning(failure: Throwable, token: String): Boolean {
        var current: Throwable? = failure
        while (current != null) {
            if (current.message?.contains(token, ignoreCase = true) == true) return true
            current = current.cause
        }
        return false
    }
}

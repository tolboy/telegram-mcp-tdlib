package dev.telegrammcp.server.security

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import kotlin.test.assertEquals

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
}

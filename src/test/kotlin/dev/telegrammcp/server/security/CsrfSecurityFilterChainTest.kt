package dev.telegrammcp.server.security

import dev.telegrammcp.server.auth.AuthWizardProperties
import dev.telegrammcp.server.config.McpAuthMode
import dev.telegrammcp.server.config.McpSecurityProperties
import dev.telegrammcp.server.service.PlatformPaths
import jakarta.servlet.Filter
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.springframework.security.oauth2.jwt.BadJwtException
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import kotlin.test.assertEquals

/** Exercise the real security chain, including authentication/CSRF filter ordering. */
class CsrfSecurityFilterChainTest {
    @Test
    fun `loopback form posts cannot log out or invoke keyless MCP`() = withChain(apiKey = "") { chain ->
        for (path in listOf("/auth/logout", "/auth/resend-code", "/mcp")) {
            assertEquals(403, request(chain, path, origin = "https://attacker.example"))
            assertEquals(403, request(chain, path)) // Origin/Referer can be absent.
        }
        assertEquals(204, request(chain, "/auth/logout", csrfToken = true))
        assertEquals(204, request(chain, "/mcp", csrfToken = true, issuedSessionId = "local-sess"))
        assertEquals(403, request(chain, "/mcp", method = "DELETE", sessionId = "local-sess"))
        assertEquals(204, request(chain, "/mcp", method = "DELETE", sessionId = "local-sess", csrfToken = true))
        assertEquals(404, request(chain, "/mcp", sessionId = "local-sess", csrfToken = true))
        assertEquals(204, request(chain, "/actuator/health", method = "GET"))
    }

    @Test
    fun `validated API headers work without CSRF and forged credentials fail`() = withChain { chain ->
        for (path in listOf("/mcp", "/auth/logout")) {
            assertEquals(204, request(chain, path, "Authorization" to "Bearer secret-key"))
            assertEquals(204, request(chain, path, "X-MCP-API-Key" to "secret-key"))
            assertEquals(401, request(chain, path, "Authorization" to "Bearer wrong"))
            assertEquals(401, request(chain, path, "X-MCP-API-Key" to "wrong"))
            assertEquals(
                403,
                request(chain, path, "Authorization" to "Bearer secret-key", origin = "https://attacker.example"),
            )
            assertEquals(
                204,
                request(chain, path, "Authorization" to "Bearer secret-key", origin = "http://127.0.0.1:6274"),
            )
            assertEquals(
                403,
                request(chain, path, "Authorization" to "Bearer secret-key", host = "attacker.example"),
            )
            assertEquals(
                204,
                request(chain, path, "Authorization" to "Bearer secret-key", host = "127.0.0.1:8080"),
            )
            assertEquals(if (path == "/mcp") 401 else 403, request(chain, path, "X-Auth-Wizard-Nonce" to "forged"),
                "A forged wizard nonce must not exempt an unauthenticated auth request")
        }
    }

    @Test
    fun `an MCP session id cannot move to another authenticated client`() = withChain(
        apiKey = "",
        clients = listOf(
            McpSecurityProperties.ClientKeyProps(id = "client-a", apiKey = "key-a"),
            McpSecurityProperties.ClientKeyProps(id = "client-b", apiKey = "key-b"),
        ),
    ) { chain ->
        assertEquals(204, request(chain, "/mcp", "Authorization" to "Bearer key-a", issuedSessionId = "sess-1"))
        assertEquals(403, request(chain, "/mcp", "Authorization" to "Bearer key-b", sessionId = "sess-1"))
        assertEquals(403, request(chain, "/mcp", "Authorization" to "Bearer key-b", method = "DELETE", sessionId = "sess-1"))
        assertEquals(204, request(chain, "/mcp", "Authorization" to "Bearer key-a", sessionId = "sess-1"))
        assertEquals(204, request(chain, "/mcp", "Authorization" to "Bearer key-a", method = "DELETE", sessionId = "sess-1"))
        assertEquals(404, request(chain, "/mcp", "Authorization" to "Bearer key-b", sessionId = "sess-1"))
    }

    @Test
    fun `wizard nonce remains required and works without an additional CSRF token`() =
        withChain(wizard = AuthWizardProperties(enabled = true, nonce = "wizard-secret")) { chain ->
            assertEquals(204, request(chain, "/auth/logout", "X-Auth-Wizard-Nonce" to "wizard-secret"))
            assertEquals(403, request(chain, "/auth/state", "X-Auth-Wizard-Nonce" to "wizard-secret", method = "GET", remoteAddress = "203.0.113.10"))
            assertEquals(403, request(chain, "/auth/state", "X-Auth-Wizard-Nonce" to "wizard-secret", method = "GET", origin = "https://attacker.example"))
            assertEquals(403, request(chain, "/auth/state", "X-Auth-Wizard-Nonce" to "wizard-secret", method = "GET", host = "attacker.example"))
            assertEquals(403, request(chain, "/auth/logout", "X-Auth-Wizard-Nonce" to "wrong"))
            assertEquals(403, request(chain, "/auth/logout"))
        }

    @Test
    fun `OAuth bearer requests work but missing and invalid tokens cannot bypass protection`() =
        withChain(mode = McpAuthMode.OAUTH) { chain ->
            assertEquals(204, request(chain, "/mcp", "Authorization" to "Bearer valid-jwt"))
            assertEquals(401, request(chain, "/mcp", "Authorization" to "Bearer invalid-jwt"))
            assertEquals(403, request(chain, "/auth/logout"))
            assertEquals(401, request(chain, "/auth/logout", "Authorization" to "Bearer invalid-jwt"))
        }

    @Test
    fun `valid API credentials do not grant remote Telegram login administration`() = withChain { chain ->
        for (path in listOf("/auth/credentials", "/auth/request-qr", "/auth/submit-code", "/auth/submit-password", "/auth/resend-code", "/auth/logout")) {
            assertEquals(403, request(chain, path, "Authorization" to "Bearer secret-key", remoteAddress = "203.0.113.10"), path)
            assertEquals(204, request(chain, path, "Authorization" to "Bearer secret-key"), path)
        }
        assertEquals(403, request(chain, "/auth/state", "Authorization" to "Bearer secret-key", method = "GET", remoteAddress = "203.0.113.10"))
        assertEquals(204, request(chain, "/auth/state", "Authorization" to "Bearer secret-key", method = "GET"))
        assertEquals(403, request(chain, "/auth/state", "Authorization" to "Bearer secret-key", method = "GET", origin = "https://attacker.example"))
        assertEquals(403, request(chain, "/auth/state", "Authorization" to "Bearer secret-key", method = "GET", host = "attacker.example"))
    }

    @Test
    fun `scoped named MCP keys cannot mutate login through a loopback proxy`() = withChain(
        apiKey = "",
        clients = listOf(McpSecurityProperties.ClientKeyProps(id = "reader", apiKey = "reader-key", allowedAccounts = listOf("work"))),
    ) { chain ->
        assertEquals(403, request(chain, "/auth/logout", "Authorization" to "Bearer reader-key", forwardingHeader = "X-Forwarded-For" to "203.0.113.10"))
        assertEquals(403, request(chain, "/auth/submit-code", "Authorization" to "Bearer reader-key", forwardingHeader = "Forwarded" to "for=203.0.113.10"))
        assertEquals(403, request(chain, "/auth/logout", "Authorization" to "Bearer reader-key", forwardingHeader = "X-Real-IP" to ""))
        assertEquals(403, request(chain, "/auth/state", "Authorization" to "Bearer reader-key", method = "GET", forwardingHeader = "X-Forwarded-For" to "203.0.113.10"))
    }

    @Test
    fun `OAuth bearer credentials do not grant remote Telegram login administration`() = withChain(mode = McpAuthMode.OAUTH) { chain ->
        assertEquals(403, request(chain, "/auth/logout", "Authorization" to "Bearer valid-jwt", remoteAddress = "203.0.113.10"))
        assertEquals(403, request(chain, "/auth/credentials", "Authorization" to "Bearer valid-jwt", forwardingHeader = "Forwarded" to "for=203.0.113.10"))
        assertEquals(204, request(chain, "/auth/logout", "Authorization" to "Bearer valid-jwt"))
        assertEquals(403, request(chain, "/auth/state", "Authorization" to "Bearer valid-jwt", method = "GET", remoteAddress = "203.0.113.10"))
        assertEquals(204, request(chain, "/auth/state", "Authorization" to "Bearer valid-jwt", method = "GET"))
    }

    private fun withChain(
        apiKey: String = "secret-key",
        mode: McpAuthMode = McpAuthMode.API_KEY,
        wizard: AuthWizardProperties = AuthWizardProperties(),
        clients: List<McpSecurityProperties.ClientKeyProps> = emptyList(),
        test: (Filter) -> Unit,
    ) {
        AnnotationConfigWebApplicationContext().use { context ->
            context.servletContext = MockServletContext()
            val props = McpSecurityProperties(security = McpSecurityProperties.SecurityProps(
                apiKey = apiKey, mode = mode, clients = clients,
                oauth = McpSecurityProperties.OAuthProps(resourceUri = "https://mcp.example/mcp"),
            ))
            context.addBeanFactoryPostProcessor { factory ->
                factory.registerSingleton("mcpProperties", props)
                factory.registerSingleton("apiKeyAuthFilter", ApiKeyAuthFilter(props, SecretResolver(PlatformPaths()), wizard))
                factory.registerSingleton("jwtDecoder", JwtDecoder { token ->
                    if (token != "valid-jwt") throw BadJwtException("Invalid test token")
                    Jwt.withTokenValue(token).header("alg", "RS256").subject("test-client").build()
                })
            }
            context.register(SecurityConfig::class.java)
            context.refresh()
            test(context.getBean("springSecurityFilterChain", Filter::class.java))
        }
    }

    private fun request(
        chain: Filter,
        path: String,
        header: Pair<String, String>? = null,
        method: String = "POST",
        origin: String? = null,
        host: String? = null,
        sessionId: String? = null,
        issuedSessionId: String? = null,
        csrfToken: Boolean = false,
        remoteAddress: String = "127.0.0.1",
        forwardingHeader: Pair<String, String>? = null,
    ): Int {
        val request = MockHttpServletRequest(method, path).also {
            it.servletPath = path
            it.remoteAddr = remoteAddress
            it.contentType = "application/x-www-form-urlencoded"
            header?.let { (name, value) -> it.addHeader(name, value) }
            origin?.let { value -> it.addHeader("Origin", value) }
            host?.let { value -> it.addHeader("Host", value) }
            sessionId?.let { value -> it.addHeader(McpSessionPrincipalBinder.HEADER, value) }
            forwardingHeader?.let { (name, value) -> it.addHeader(name, value) }
        }
        val response = MockHttpServletResponse()
        if (csrfToken) {
            val repository = HttpSessionCsrfTokenRepository()
            val token = repository.generateToken(request)
            repository.saveToken(token, request, response)
            XorCsrfTokenRequestAttributeHandler().handle(request, response) { token }
            val maskedToken = request.getAttribute(CsrfToken::class.java.name) as CsrfToken
            request.addHeader(token.headerName, maskedToken.token)
        }
        chain.doFilter(request, response) { _, downstream ->
            (downstream as jakarta.servlet.http.HttpServletResponse).status = 204
            issuedSessionId?.let { downstream.setHeader(McpSessionPrincipalBinder.HEADER, it) }
        }
        return response.status
    }
}

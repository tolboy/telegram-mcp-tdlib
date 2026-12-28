package dev.telegrammcp.server.security

import io.mockk.every
import io.mockk.mockk
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.spec.McpStreamableServerSession
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.servlet.function.ServerRequest
import reactor.core.publisher.Mono
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertEquals

/**
 * The router reads an `initialize` body itself when no servlet filter cached it.
 * The transport reads the servlet stream since Spring AI 2.1.1, so the request
 * it gets must replay that stream.
 */
class McpInitializeBodyForwardingTest {
    @BeforeEach
    fun authenticate() {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("alpha", null, "ROLE_USER")
    }

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    @Test
    fun `initialize body reaches the transport when no filter cached it`() {
        val configuration = McpHttpSecurityConfiguration()
        val mapper = JsonMapper.builder().build()
        val properties = McpServerStreamableHttpProperties()
        val transport = configuration.webMvcStreamableServerTransportProvider(mapper, properties, McpSessionProperties())
        val versions = mutableListOf<String>()
        val session = mockk<McpStreamableServerSession>(relaxed = true) { every { id } returns "session-1" }
        transport.setSessionFactory { initialize ->
            versions += initialize.protocolVersion()
            McpStreamableServerSession.McpStreamableServerSessionInit(
                session,
                Mono.just(
                    McpSchema.InitializeResult(
                        initialize.protocolVersion(),
                        McpSchema.ServerCapabilities.builder().build(),
                        McpSchema.Implementation("test", "1"),
                        null,
                    ),
                ),
            )
        }
        val router = configuration.webMvcStreamableServerRouterFunction(
            transport, mapper, properties, McpSessionPrincipalBinder(),
        )
        val servletRequest = MockHttpServletRequest("POST", "/mcp").apply {
            contentType = "application/json"
            addHeader("Accept", "application/json, text/event-stream")
            setContent(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}"""
                    .toByteArray(),
            )
        }
        val request = ServerRequest.create(servletRequest, listOf(StringHttpMessageConverter()))

        val response = router.route(request).orElseThrow().handle(request)

        assertEquals(200, response.statusCode().value())
        assertEquals("session-1", response.headers().getFirst(McpSessionPrincipalBinder.HEADER))
        assertEquals(listOf("2025-06-18"), versions)
    }
}

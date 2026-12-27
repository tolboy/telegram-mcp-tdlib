package dev.telegrammcp.server.tool.chat

import dev.telegrammcp.server.tool.executeChecked

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.service.OperationGuardService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SetForumTopicsEnabledToolTest {

    private lateinit var telegramClient: TelegramClientService
    private lateinit var entityResolver: EntityResolverService
    private lateinit var guardrailService: GuardrailService
    private lateinit var operationGuardService: OperationGuardService
    private lateinit var auditService: AuditService
    private lateinit var objectMapper: ObjectMapper
    private lateinit var tool: SetForumTopicsEnabledTool
    private lateinit var exchange: McpSyncServerExchange

    @BeforeEach
    fun setUp() {
        telegramClient = mockk()
        entityResolver = mockk()
        guardrailService = mockk(relaxed = true)
        operationGuardService = mockk(relaxed = true)
        auditService = mockk(relaxed = true)
        objectMapper = jacksonObjectMapper().findAndRegisterModules()
        exchange = mockk(relaxed = true)

        tool = SetForumTopicsEnabledTool(
            telegramClient = telegramClient,
            entityResolver = entityResolver,
            guardrailService = guardrailService,
            operationGuardService = operationGuardService,
            auditService = auditService,
            objectMapper = objectMapper,
            meterRegistry = SimpleMeterRegistry(),
        )
    }

    @Test
    fun `definition returns correct tool name`() {
        assertEquals("set_forum_topics_enabled", tool.definition().name())
    }

    @Test
    fun `enables forum topics by default`() {
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.setForumTopicsEnabled(42L, true, true) } returns true

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42))

        assertFalse(result.isError)
        verify { operationGuardService.checkPermission("set_forum_topics_enabled", mapOf("chat_id" to 42L)) }
        verify { guardrailService.validateChatAccess(42L) }
        verify { telegramClient.setForumTopicsEnabled(42L, true, true) }
    }

    @Test
    fun `passes explicit disabled state`() {
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { telegramClient.setForumTopicsEnabled(42L, false, false) } returns true

        val result = tool.executeChecked(
            exchange,
            mapOf("chat_id" to 42, "enabled" to false, "has_forum_tabs" to false),
        )

        assertFalse(result.isError)
        verify { telegramClient.setForumTopicsEnabled(42L, false, false) }
    }

    @Test
    fun `returns error when chat_id is missing`() {
        val result = tool.executeChecked(exchange, emptyMap())

        assertTrue(result.isError)
        val text = (result.content.first() as McpSchema.TextContent).text()
        assertTrue(text.contains("chat_id is required"))
    }
}

package dev.telegrammcp.server.service

import dev.telegrammcp.server.tool.McpToolHandler
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import kotlin.test.assertEquals

/**
 * The anti-spam guard scopes a call by the tool's destination field. An entry that
 * disagrees with the tool's schema would let an ignored argument pick the window.
 */
@SpringBootTest
@ActiveProfiles("test")
class AntiSpamDestinationFieldTest {

    @Autowired
    private lateinit var handlers: List<McpToolHandler>

    @Test
    fun `every write tool's destination field is the one its schema declares`() {
        val definitions = handlers.map { it.definition() }.filter { it.name() in OperationGuardService.WRITE_TOOLS }
        assertEquals(OperationGuardService.WRITE_TOOLS, definitions.map { it.name() }.toSet())
        val declared = definitions.associate { tool ->
            // set_bot_commands reads chat_id for chat scopes only, so it cannot scope every call.
            val fields = if (tool.name() == "set_bot_commands") emptyList() else (tool.inputSchema()["properties"] as Map<*, *>).keys.filter { it == "chat_id" || it == "to_chat_id" }
            tool.name() to fields.joinToString().ifEmpty { null }
        }
        assertEquals(declared, declared.keys.associateWith(AntiSpamGuardService::destinationField))
        assertEquals(emptySet<String>(), AntiSpamGuardService.TOOLS_WITHOUT_DESTINATION - OperationGuardService.WRITE_TOOLS)
    }
}

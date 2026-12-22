package dev.telegrammcp.server.tool.media

import dev.telegrammcp.server.tool.executeChecked

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.exception.FileSecurityException
import dev.telegrammcp.server.exception.ReadOnlyModeException
import dev.telegrammcp.server.model.AlbumItemType
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.service.FileSecurityService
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
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SendFileToolTest {

    private lateinit var telegramClient: TelegramClientService
    private lateinit var entityResolver: EntityResolverService
    private lateinit var guardrailService: GuardrailService
    private lateinit var fileSecurityService: FileSecurityService
    private lateinit var operationGuardService: OperationGuardService
    private lateinit var auditService: AuditService
    private lateinit var objectMapper: ObjectMapper
    private lateinit var tool: SendFileTool
    private lateinit var exchange: McpSyncServerExchange

    @BeforeEach
    fun setUp() {
        telegramClient = mockk()
        entityResolver = mockk()
        guardrailService = mockk(relaxed = true)
        fileSecurityService = mockk()
        every { fileSecurityService.validateForUpload(any()) } answers { Path.of(firstArg<String>()) }
        operationGuardService = mockk(relaxed = true)
        auditService = mockk(relaxed = true)
        objectMapper = jacksonObjectMapper().findAndRegisterModules()
        exchange = mockk(relaxed = true)

        tool = SendFileTool(
            telegramClient = telegramClient,
            entityResolver = entityResolver,
            guardrailService = guardrailService,
            fileSecurityService = fileSecurityService,
            operationGuardService = operationGuardService,
            auditService = auditService,
            objectMapper = objectMapper,
            meterRegistry = SimpleMeterRegistry(),
        )
    }

    @Test
    fun `sends file successfully`() {
        val sentMsg = TelegramMessage(
            messageId = 100, chatId = 42, chatTitle = "Test",
            senderName = "Bot", text = "[Document: test.pdf]", date = Instant.now(),
            mediaType = "document",
        )
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { fileSecurityService.withStagedUpload<Any?>("/data/test.pdf", any()) } answers {
            @Suppress("UNCHECKED_CAST")
            (args[1] as (java.nio.file.Path) -> Any?).invoke(java.nio.file.Path.of("/data/test.pdf"))
        }
        every { telegramClient.sendFile(42L, any(), null) } returns sentMsg

        val result = tool.executeChecked(
            exchange,
            mapOf("chat_id" to 42, "file_path" to "/data/test.pdf"),
        )

        assertFalse(result.isError)
        verify { operationGuardService.checkPermission("send_file", any()) }
        verify { guardrailService.validateChatAccess(42L) }
    }

    @Test
    fun `sends an image as a photo to the selected forum topic`() {
        val photo = TelegramMessage(
            messageId = 100, chatId = 42, chatTitle = "Test",
            senderName = "Bot", text = "Example", date = Instant.now(),
            mediaType = "photo",
        )
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { fileSecurityService.withStagedUpload<Any?>("/data/example.jpg", any()) } answers {
            @Suppress("UNCHECKED_CAST")
            (secondArg<Any>() as (Path) -> Any?).invoke(Path.of("/data/example.jpg"))
        }
        every {
            telegramClient.sendFile(42L, Path.of("/data/example.jpg").toString(), "Example", 123L, AlbumItemType.PHOTO)
        } returns photo

        val result = tool.executeChecked(
            exchange,
            mapOf("chat_id" to 42, "file_path" to "/data/example.jpg", "caption" to "Example",
                "media_type" to "photo", "message_thread_id" to "123"),
        )

        assertFalse(result.isError)
        assertTrue(result.content.filterIsInstance<McpSchema.TextContent>().any {
            it.text().contains("photo")
        })
    }

    @Test
    fun `rejects an invalid topic or media type before opening the file`() {
        every { entityResolver.resolve(42 as Any) } returns 42L
        val base = mapOf("chat_id" to 42, "file_path" to "/data/example.jpg")
        for (invalid in listOf(
            mapOf("message_thread_id" to 0),
            mapOf("message_thread_id" to "2147483648"),
            mapOf("media_type" to "video"),
        )) {
            assertTrue(tool.executeChecked(exchange, base + invalid).isError)
        }
        verify(exactly = 0) { fileSecurityService.validateForUpload(any()) }
    }

    @Test
    fun `blocked by read-only mode`() {
        every { operationGuardService.checkPermission("send_file", any()) } throws
            ReadOnlyModeException("send_file")

        val result = tool.executeChecked(
            exchange,
            mapOf("chat_id" to 42, "file_path" to "/data/test.pdf"),
        )

        assertTrue(result.isError)
        val text = (result.content.first() as McpSchema.TextContent).text()
        assertTrue(text.contains("read-only"))
    }

    @Test
    fun `blocked by file security violation`() {
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { fileSecurityService.withStagedUpload<Any?>("/etc/passwd", any()) } throws FileSecurityException("denied")
            FileSecurityException("Path is outside allowed file system roots")

        val result = tool.executeChecked(
            exchange,
            mapOf("chat_id" to 42, "file_path" to "/etc/passwd"),
        )

        assertTrue(result.isError)
        val text = (result.content.first() as McpSchema.TextContent).text()
        assertTrue(text.contains("security violation"))
    }

    @Test
    fun `returns error when file_path is missing`() {
        every { entityResolver.resolve(42 as Any) } returns 42L

        val result = tool.executeChecked(exchange, mapOf("chat_id" to 42))

        assertTrue(result.isError)
        val text = (result.content.first() as McpSchema.TextContent).text()
        assertTrue(text.contains("file_path is required"))
    }

    @Test
    fun `sends file with caption`() {
        val sentMsg = TelegramMessage(
            messageId = 100, chatId = 42, chatTitle = "Test",
            senderName = "Bot", text = "See this file", date = Instant.now(),
            mediaType = "document",
        )
        every { entityResolver.resolve(42 as Any) } returns 42L
        every { fileSecurityService.withStagedUpload<Any?>("/data/doc.pdf", any()) } answers {
            @Suppress("UNCHECKED_CAST")
            (args[1] as (java.nio.file.Path) -> Any?).invoke(java.nio.file.Path.of("/data/doc.pdf"))
        }
        every { telegramClient.sendFile(42L, any(), "See this file") } returns sentMsg

        val result = tool.executeChecked(
            exchange,
            mapOf("chat_id" to 42, "file_path" to "/data/doc.pdf", "caption" to "See this file"),
        )

        assertFalse(result.isError)
        verify { guardrailService.validateInput("See this file") }
    }
}

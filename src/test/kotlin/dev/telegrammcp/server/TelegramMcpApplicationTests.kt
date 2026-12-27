package dev.telegrammcp.server

import dev.telegrammcp.server.tool.McpToolHandler
import dev.telegrammcp.server.tool.message.RescheduleMessageTool
import dev.telegrammcp.server.tool.message.ScheduleMessageTool
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.modelcontextprotocol.spec.McpStreamableServerTransportProvider
import it.tdlight.client.GenericUpdateHandler
import it.tdlight.client.SimpleTelegramClientBuilder
import it.tdlight.jni.TdApi
import org.junit.jupiter.api.Test
import org.springframework.aop.framework.AopProxyUtils
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.core.env.Environment
import org.springframework.test.context.ActiveProfiles
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Integration smoke tests for application auto-configuration, security, MCP
 * transport, and the documented tool inventory.
 *
 * TDLib is not configured in the test profile, so the account registry exposes
 * supplies a no-op `TelegramClientService`. Tools return a clear unavailable
 * error if invoked without a real Telegram client.
 */
@SpringBootTest(properties = ["TELEGRAM_BLOCKED_CHAT_IDS=-10024680,13579"])
@ActiveProfiles("test")
class TelegramMcpApplicationTests {

    @Autowired
    private lateinit var applicationContext: ApplicationContext

    @Autowired
    private lateinit var handlers: List<McpToolHandler>

    @Autowired
    private lateinit var environment: Environment

    @Test
    fun contextLoads() {
        // The injected dependencies verify that the full application boots.
    }

    @Test
    fun `list and press inline button tools share one token signer`() {
        val signer = applicationContext.getBean(dev.telegrammcp.server.tool.message.InlineButtonTokens::class.java)
        fun field(bean: Any) = bean.javaClass.getDeclaredField("buttonTokens").apply { isAccessible = true }.get(bean)
        val list = applicationContext.getBean(dev.telegrammcp.server.tool.message.ListInlineButtonsTool::class.java)
        val press = applicationContext.getBean(dev.telegrammcp.server.tool.message.PressInlineButtonTool::class.java)
        assertTrue(field(org.springframework.aop.framework.AopProxyUtils.getSingletonTarget(list) ?: list) === signer)
        assertTrue(field(org.springframework.aop.framework.AopProxyUtils.getSingletonTarget(press) ?: press) === signer)
    }

    @Test
    fun `schedule tools read the Telegram time that the client factory follows`() {
        val factory = applicationContext.getBean(dev.telegrammcp.server.client.TdLibClientServiceFactory::class.java)
        val context = applicationContext.getBean(dev.telegrammcp.server.client.TelegramAccountContext::class.java)
        val builder = mockk<SimpleTelegramClientBuilder>(relaxed = true)
        val handler = slot<GenericUpdateHandler<TdApi.UpdateOption>>()
        every { builder.addUpdateHandler(TdApi.UpdateOption::class.java, capture(handler)) } returns Unit
        factory.attach(builder, "default")
        try {
            val telegram = Instant.now().plusSeconds(1_000)
            handler.captured.onUpdate(TdApi.UpdateOption("unix_time", TdApi.OptionValueInteger(telegram.epochSecond)))
            context.withAccount("default") {
                for (type in listOf(ScheduleMessageTool::class.java, RescheduleMessageTool::class.java)) {
                    val bean = applicationContext.getBean(type)
                    val clock = when (val tool = AopProxyUtils.getSingletonTarget(bean) ?: bean) {
                        is ScheduleMessageTool -> tool.clock
                        is RescheduleMessageTool -> tool.clock
                        else -> error("unexpected ${tool.javaClass}")
                    }
                    assertTrue(clock.instant() >= telegram.minusSeconds(1), type.simpleName)
                }
            }
        } finally {
            factory.release("default")
        }
    }

    @Test
    fun `raw HTTP binds to loopback by default`() {
        assertEquals("127.0.0.1", environment.getProperty("server.address"))
    }

    @Test
    fun `binds the configured chat deny-list to the application guard`() {
        val guard = applicationContext.getBean(dev.telegrammcp.server.service.GuardrailService::class.java)
        assertFalse(guard.isChatAllowed(-10024680))
        assertFalse(guard.isChatAllowed(13579))
        assertTrue(guard.isChatAllowed(42))
    }

    @Test
    fun `registers the documented tool inventory on Streamable HTTP`() {
        val names = handlers.map { it.definition().name() }

        assertEquals(134, names.size)
        assertTrue(names.containsAll(listOf("translate_message", "summarize_message", "prepare_reply",
            "list_text_styles", "get_rich_message", "get_telegram_capabilities", "validate_widget")))
        assertEquals(names.toSet(), dev.telegrammcp.server.tool.ToolContractCatalog.schemas.keys,
            "Every registered tool must have an explicit output contract")
        assertTrue("get_send_operation" in names)
        assertTrue("wait_for_changes" in names)
        assertTrue("wait_for_settled_messages" in names)
        assertEquals(names.size, names.toSet().size)
        assertTrue("search_public_messages" in names)
        assertFalse("get_chat_promotion_policy" in names)
        assertTrue("discover_public_chats" in names)
        assertTrue("list_accounts" in names)
        assertTrue("transcribe_voice_note" in names)
        assertTrue("get_message_link" in names)
        assertTrue("configure_chat_folder" in names)
        assertTrue("list_scheduled_messages" in names)
        assertTrue("schedule_message" in names)
        assertTrue("set_privacy_settings" in names)
        assertTrue("set_bot_commands" in names)
        assertTrue("set_group_permissions" in names)
        assertTrue("set_admin_rights" in names)
        assertTrue("vote_poll" in names)
        assertTrue("close_poll" in names)
        assertTrue("get_message_viewers" in names)
        assertTrue("set_chat_description" in names)
        assertTrue("set_slow_mode" in names)
        assertTrue("list_invite_links" in names)
        assertTrue("revoke_invite_link" in names)
        assertTrue("reorder_chat_folders" in names)
        assertTrue("get_common_chats" in names)
        assertTrue(
            applicationContext.getBeansOfType(McpStreamableServerTransportProvider::class.java).isNotEmpty(),
        )
    }
}

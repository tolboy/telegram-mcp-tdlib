package dev.telegrammcp.server.cli

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TelegramMcpCliTest {

    @Test
    fun `CLI transport takes precedence over environment`() {
        val invocation = TelegramMcpCli.resolveServerInvocation(
            listOf("--transport", "stdio", "--spring.profiles.active=test"),
            "streamable-http",
        )

        assertEquals(TelegramMcpCli.Transport.STDIO, invocation.transport)
        assertEquals(listOf("--spring.profiles.active=test"), invocation.remaining)
    }

    @Test
    fun `environment selects stdio when CLI flag is absent`() {
        val invocation = TelegramMcpCli.resolveServerInvocation(emptyList(), "stdio")

        assertEquals(TelegramMcpCli.Transport.STDIO, invocation.transport)
    }

    @Test
    fun `legacy default stays streamable HTTP`() {
        val invocation = TelegramMcpCli.resolveServerInvocation(emptyList(), null)

        assertEquals(TelegramMcpCli.Transport.HTTP, invocation.transport)
    }

    @Test
    fun `a mistyped server argument is refused instead of being ignored by Spring`() {
        for (arguments in listOf(listOf("stdio"), listOf("--transprot", "stdio"), listOf("--transprot"), listOf("-x"))) {
            assertFailsWith<IllegalArgumentException>(arguments.toString()) {
                TelegramMcpCli.resolveServerInvocation(arguments, null)
            }
        }
        assertEquals(TelegramMcpCli.Transport.HTTP, TelegramMcpCli.resolveServerInvocation(emptyList(), " ").transport)
        val spring = listOf("--debug", "--server.port=1", "--spring.main.lazy-initialization", "--daemon.instance=a b")
        assertEquals(spring, TelegramMcpCli.resolveServerInvocation(spring, null).remaining)
    }

    @Test
    fun `unknown transport fails closed`() {
        assertFailsWith<IllegalStateException> {
            TelegramMcpCli.resolveServerInvocation(listOf("--transport=websocket"), null)
        }
    }
}

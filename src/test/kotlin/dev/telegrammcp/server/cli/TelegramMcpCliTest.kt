package dev.telegrammcp.server.cli

import dev.telegrammcp.server.auth.AuthState
import dev.telegrammcp.server.auth.RuntimeCredentialsHolder
import dev.telegrammcp.server.auth.TelegramAuthOrchestrator
import dev.telegrammcp.server.auth.TelegramAuthStateHolder
import dev.telegrammcp.server.client.DelegatingTelegramClientService
import dev.telegrammcp.server.client.MessageSendTracker
import dev.telegrammcp.server.client.TdLibClientServiceFactory
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.client.TelegramConnectionStates
import dev.telegrammcp.server.config.TdLibProperties
import dev.telegrammcp.server.service.PlatformPaths
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.ratelimiter.RateLimiter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import it.tdlight.client.SimpleTelegramClient
import it.tdlight.client.SimpleTelegramClientFactory
import org.junit.jupiter.api.Test
import org.springframework.context.ConfigurableApplicationContext
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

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

    @Test
    fun `console auth exits as cancelled when QR login resets back to Idle`() {
        val stateHolder = TelegramAuthStateHolder()
        val credentials = RuntimeCredentialsHolder()
        val orchestrator = mockk<TelegramAuthOrchestrator>(relaxed = true)
        every { orchestrator.initAuth(any(), any(), any()) } answers {
            credentials.set(RuntimeCredentialsHolder.Credentials(123, "hash"))
            stateHolder.reset()
        }
        every { orchestrator.requestQr() } answers {
            stateHolder.setState(AuthState.WaitingQr("tg://login?token=demo"))
        }

        val context = mockk<ConfigurableApplicationContext>(relaxed = true)
        every { context.isActive } returns true
        every { context.getBean(TelegramAuthOrchestrator::class.java) } returns orchestrator
        every { context.getBean(TelegramAuthStateHolder::class.java) } returns stateHolder
        every { context.getBean(RuntimeCredentialsHolder::class.java) } returns credentials

        val method = TelegramMcpCli::class.java.getDeclaredMethod(
            "runConsoleAuth",
            ConfigurableApplicationContext::class.java,
            String::class.java,
        ).apply { isAccessible = true }

        val originalIn = System.`in`
        val executor = Executors.newSingleThreadExecutor()
        try {
            System.setIn(ByteArrayInputStream("123\ntest-hash\n".toByteArray(StandardCharsets.UTF_8)))
            val future = executor.submit<Throwable?> {
                try {
                    method.invoke(TelegramMcpCli, context, "qr")
                    null
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    e.targetException
                }
            }
            // Wait until WaitingQr is set, then simulate POST /auth/logout local cancellation.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (stateHolder.getState() !is AuthState.WaitingQr && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue(stateHolder.getState() is AuthState.WaitingQr)
            credentials.clear()
            stateHolder.reset()

            val thrown = try {
                future.get(1500, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                fail("runConsoleAuth kept polling after local cancellation reset state to Idle")
            }
            assertTrue(thrown is IllegalStateException, "Expected IllegalStateException, got $thrown")
            assertTrue(thrown.message.orEmpty().contains("cancelled", ignoreCase = true))
        } finally {
            System.setIn(originalIn)
            executor.shutdownNow()
        }
    }

    @Test
    fun `browser auth wait exits on LogoutFailed with manual revoke message`() {
        val stateHolder = TelegramAuthStateHolder()
        val credentials = RuntimeCredentialsHolder()
        val context = mockk<ConfigurableApplicationContext>(relaxed = true)
        every { context.isActive } returns true
        every { context.getBean(TelegramAuthStateHolder::class.java) } returns stateHolder
        every { context.getBean(RuntimeCredentialsHolder::class.java) } returns credentials

        val method = TelegramMcpCli::class.java.getDeclaredMethod(
            "waitForCompletion",
            ConfigurableApplicationContext::class.java,
        ).apply { isAccessible = true }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Throwable?> {
                try {
                    method.invoke(TelegramMcpCli, context)
                    null
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    e.targetException
                }
            }
            stateHolder.setState(
                AuthState.LogoutFailed(
                    errorMessage = "Telegram did not confirm logout. Revoke it in Telegram > Settings > Devices.",
                    timedOut = true,
                ),
            )
            val thrown = try {
                future.get(1500, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                fail("waitForCompletion kept polling after AuthState.LogoutFailed")
            }
            assertTrue(thrown is IllegalStateException, "Expected IllegalStateException, got $thrown")
            assertTrue(thrown.message.orEmpty().contains("Telegram > Settings > Devices"))
            verify(exactly = 1) { context.close() }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `console auth does not mistake initial Idle from initAuth for cancellation and completes on Ready`() {
        val stateHolder = TelegramAuthStateHolder()
        val orchestrator = mockk<TelegramAuthOrchestrator>(relaxed = true)
        every { orchestrator.initAuth(any(), any(), any()) } answers {
            stateHolder.reset()
        }

        val context = mockk<ConfigurableApplicationContext>(relaxed = true)
        every { context.isActive } returns true
        every { context.getBean(TelegramAuthOrchestrator::class.java) } returns orchestrator
        every { context.getBean(TelegramAuthStateHolder::class.java) } returns stateHolder

        val method = TelegramMcpCli::class.java.getDeclaredMethod(
            "runConsoleAuth",
            ConfigurableApplicationContext::class.java,
            String::class.java,
        ).apply { isAccessible = true }

        val originalIn = System.`in`
        val executor = Executors.newSingleThreadExecutor()
        try {
            System.setIn(ByteArrayInputStream("123\ntest-hash\n".toByteArray(StandardCharsets.UTF_8)))
            val future = executor.submit<Throwable?> {
                try {
                    method.invoke(TelegramMcpCli, context, "qr")
                    null
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    e.targetException
                }
            }
            // Let console auth poll through multiple iterations while state stays the initial Idle.
            Thread.sleep(600)
            assertTrue(!future.isDone, "runConsoleAuth must not treat initial Idle from initAuth() as cancelled")

            stateHolder.setState(AuthState.Ready())
            assertNull(future.get(1500, TimeUnit.MILLISECONDS))
            verify(exactly = 1) { context.close() }
        } finally {
            System.setIn(originalIn)
            executor.shutdownNow()
        }
    }

    @Test
    fun `console auth exits with errorMessage on LogoutFailed`() {
        val stateHolder = TelegramAuthStateHolder()
        val orchestrator = mockk<TelegramAuthOrchestrator>(relaxed = true)
        val initDone = CountDownLatch(1)
        every { orchestrator.initAuth(any(), any(), any()) } answers {
            stateHolder.reset()
            stateHolder.setState(AuthState.VerifyingAccount())
            initDone.countDown()
        }

        val context = mockk<ConfigurableApplicationContext>(relaxed = true)
        every { context.isActive } returns true
        every { context.getBean(TelegramAuthOrchestrator::class.java) } returns orchestrator
        every { context.getBean(TelegramAuthStateHolder::class.java) } returns stateHolder

        val method = TelegramMcpCli::class.java.getDeclaredMethod(
            "runConsoleAuth",
            ConfigurableApplicationContext::class.java,
            String::class.java,
        ).apply { isAccessible = true }

        val originalIn = System.`in`
        val executor = Executors.newSingleThreadExecutor()
        try {
            System.setIn(ByteArrayInputStream("123\ntest-hash\n".toByteArray(StandardCharsets.UTF_8)))
            val future = executor.submit<Throwable?> {
                try {
                    method.invoke(TelegramMcpCli, context, "qr")
                    null
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    e.targetException
                }
            }
            assertTrue(initDone.await(2, TimeUnit.SECONDS))
            stateHolder.setState(
                AuthState.LogoutFailed(
                    errorMessage = "Telegram did not confirm logout; revoke it in Telegram > Settings > Devices.",
                    timedOut = false,
                ),
            )
            val thrown = future.get(1500, TimeUnit.MILLISECONDS)
            assertTrue(thrown is IllegalStateException, "Expected IllegalStateException, got $thrown")
            assertTrue(thrown.message.orEmpty().contains("Telegram > Settings > Devices"))
            verify(exactly = 1) { context.close() }
        } finally {
            System.setIn(originalIn)
            executor.shutdownNow()
        }
    }

    @Test
    fun `browser auth wait exits as cancelled on LoggedOut`() {
        val stateHolder = TelegramAuthStateHolder()
        val credentials = RuntimeCredentialsHolder()
        val context = mockk<ConfigurableApplicationContext>(relaxed = true)
        every { context.isActive } returns true
        every { context.getBean(TelegramAuthStateHolder::class.java) } returns stateHolder
        every { context.getBean(RuntimeCredentialsHolder::class.java) } returns credentials

        val method = TelegramMcpCli::class.java.getDeclaredMethod(
            "waitForCompletion",
            ConfigurableApplicationContext::class.java,
        ).apply { isAccessible = true }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Throwable?> {
                try {
                    method.invoke(TelegramMcpCli, context)
                    null
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    e.targetException
                }
            }
            stateHolder.setState(AuthState.LoggedOut())
            val thrown = future.get(1500, TimeUnit.MILLISECONDS)
            assertTrue(thrown is IllegalStateException, "Expected IllegalStateException, got $thrown")
            assertTrue(thrown.message.orEmpty().contains("cancelled", ignoreCase = true))
            verify(exactly = 1) { context.close() }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `browser auth wait distinguishes initial Idle and retry initAuth from local cancellation`() {
        val stateHolder = TelegramAuthStateHolder()
        val credentials = RuntimeCredentialsHolder()
        val context = mockk<ConfigurableApplicationContext>(relaxed = true)
        every { context.isActive } returns true
        every { context.getBean(TelegramAuthStateHolder::class.java) } returns stateHolder
        every { context.getBean(RuntimeCredentialsHolder::class.java) } returns credentials

        val method = TelegramMcpCli::class.java.getDeclaredMethod(
            "waitForCompletion",
            ConfigurableApplicationContext::class.java,
        ).apply { isAccessible = true }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Throwable?> {
                try {
                    method.invoke(TelegramMcpCli, context)
                    null
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    e.targetException
                }
            }
            // Initial Idle before browser submits credentials: must keep waiting.
            Thread.sleep(350)
            assertTrue(!future.isDone)

            // Browser submits /auth/credentials -> sets credentials and resets to a new Idle: must keep waiting.
            credentials.set(RuntimeCredentialsHolder.Credentials(123, "hash"))
            stateHolder.reset()
            Thread.sleep(350)
            assertTrue(!future.isDone)

            // Login advances to WaitingQr, then POST /auth/logout clears credentials and resets to Idle.
            stateHolder.setState(AuthState.WaitingQr("tg://login?token=demo"))
            Thread.sleep(350)
            assertTrue(!future.isDone)

            credentials.clear()
            stateHolder.reset()
            val thrown = future.get(1500, TimeUnit.MILLISECONDS)
            assertTrue(thrown is IllegalStateException, "Expected IllegalStateException, got $thrown")
            assertTrue(thrown.message.orEmpty().contains("cancelled", ignoreCase = true))
            verify(exactly = 1) { context.close() }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `browser auth wait detects a fast credentials-plus-logout cancellation between two polls`() {
        val stateHolder = TelegramAuthStateHolder()
        val credentials = RuntimeCredentialsHolder()
        val meters = SimpleMeterRegistry()
        val orchestrator = TelegramAuthOrchestrator(
            props = TdLibProperties(),
            authStateHolder = stateHolder,
            runtimeCredentials = credentials,
            rateLimiter = RateLimiter.ofDefaults("cli-cancel-test"),
            circuitBreaker = CircuitBreaker.ofDefaults("cli-cancel-test"),
            meterRegistry = meters,
            delegatingClient = DelegatingTelegramClientService.wrapping(mockk<TelegramClientService>(relaxed = true)),
            platformPaths = PlatformPaths(),
            clientServices = TdLibClientServiceFactory(TelegramConnectionStates(), meters),
        )
        orchestrator.clientBuilder = { _, _, _, _ ->
            TelegramAuthOrchestrator.BuiltClient(
                mockk<SimpleTelegramClientFactory>(relaxed = true),
                mockk<SimpleTelegramClient>(relaxed = true),
                MessageSendTracker(),
            )
        }

        val context = mockk<ConfigurableApplicationContext>(relaxed = true)
        every { context.isActive } returns true
        every { context.getBean(TelegramAuthStateHolder::class.java) } returns stateHolder
        every { context.getBean(RuntimeCredentialsHolder::class.java) } returns credentials

        val method = TelegramMcpCli::class.java.getDeclaredMethod(
            "waitForCompletion",
            ConfigurableApplicationContext::class.java,
        ).apply { isAccessible = true }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Throwable?> {
                try {
                    method.invoke(TelegramMcpCli, context)
                    null
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    e.targetException
                }
            }
            // Let waitForCompletion enter its 250ms sleep on initial Idle, then submit
            // credentials and immediately cancel within a few milliseconds (inside one poll interval).
            Thread.sleep(50)
            orchestrator.initAuth(123, "test-hash", null)
            orchestrator.logout()

            val thrown = try {
                future.get(1500, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                fail("waitForCompletion missed a fast credentials+logout cancellation between polls")
            }
            assertTrue(thrown is IllegalStateException, "Expected IllegalStateException, got $thrown")
            assertTrue(thrown.message.orEmpty().contains("cancelled", ignoreCase = true))
            verify(exactly = 1) { context.close() }
        } finally {
            orchestrator.shutdownLifecycleExecutor()
            executor.shutdownNow()
        }
    }
}

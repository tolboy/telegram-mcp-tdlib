package dev.telegrammcp.server.client

import dev.telegrammcp.server.config.ResilienceConfig
import dev.telegrammcp.server.exception.TelegramApiException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import io.github.resilience4j.ratelimiter.RateLimiter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import it.tdlight.client.GenericResultHandler
import it.tdlight.client.Result
import it.tdlight.client.SimpleTelegramClient
import it.tdlight.jni.TdApi
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TdLibHistoryPagingTest {
    private val client = mockk<SimpleTelegramClient>()
    private val requests = mutableListOf<TdApi.GetChatHistory>()
    private val service = TdLibClientService(
        client, RateLimiter.ofDefaults("history"),
        CircuitBreaker.of("history", ResilienceConfig.ignoringNonHealthFailures(CircuitBreakerConfig.ofDefaults())),
        SimpleMeterRegistry(),
    )

    /** Answers like TDLib: message IDs below the cursor, newest first, capped by [pageSize] for each request. */
    private fun history(newest: Long, pageSize: (request: Int) -> Int, failAt: Int = Int.MAX_VALUE) {
        every { client.send(any<TdApi.Function<TdApi.Object>>(), any<GenericResultHandler<TdApi.Object>>()) } answers {
            val response = when (val request = firstArg<TdApi.Function<*>>()) {
                is TdApi.GetChatHistory -> {
                    requests += request
                    if (requests.size >= failAt) TdApi.Error(429, "Too Many Requests: retry after 9") else {
                        val from = if (request.fromMessageId == 0L) newest else request.fromMessageId - 1
                        val ids = (from downTo 1L).take(minOf(request.limit, pageSize(requests.size)))
                        TdApi.Messages(ids.size, ids.map { TdApi.Message().apply { id = it; chatId = 42 } }.toTypedArray())
                    }
                }
                else -> TdApi.Error(404, "Not Found")
            }
            secondArg<GenericResultHandler<TdApi.Object>>().onResult(Result.of(response))
        }
    }

    @Test
    fun `first read of a chat is refilled past the single locally known message`() {
        history(newest = 500, pageSize = { if (it == 1) 1 else 50 })
        val messages = service.getHistory(42, 0, 0, 100)
        assertEquals((500L downTo 401L).toList(), messages.map { it.messageId })
        assertEquals(listOf(0L to 100, 500L to 99, 450L to 49), requests.map { it.fromMessageId to it.limit })
    }

    @Test
    fun `a filled page costs one request and a short chat stops when TDLib has nothing older`() {
        history(newest = 500, pageSize = { 50 })
        assertEquals(20, service.getHistory(42, 0, 0, 20).size)
        assertEquals(1, requests.size)
        requests.clear()
        history(newest = 3, pageSize = { 50 })
        assertEquals(listOf(3L, 2L, 1L), service.getHistory(42, 0, 0, 20).map { it.messageId })
        assertEquals(2, requests.size)
    }

    @Test
    fun `refill is bounded and leaves an anchored window alone`() {
        history(newest = 500, pageSize = { 1 })
        assertEquals(5, service.getHistory(42, 0, 0, 100).size)
        assertEquals(5, requests.size)
        requests.clear()
        service.getHistory(42, 300, -5, 11)
        assertEquals(listOf(-5), requests.map { it.offset })
    }

    @Test
    fun `flood wait during a refill cannot produce a successful short page`() {
        history(newest = 500, pageSize = { 1 }, failAt = 2)
        assertEquals(9L, assertFailsWith<TelegramApiException> { service.getHistory(42, 0, 0, 20) }.retryAfterSeconds)
    }
}

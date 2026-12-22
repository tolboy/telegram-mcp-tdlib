package dev.telegrammcp.server.client

import io.github.resilience4j.circuitbreaker.CircuitBreaker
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

class TdLibMemberPagingTest {
    private val client = mockk<SimpleTelegramClient>()
    private val service = TdLibClientService(
        client, RateLimiter.ofDefaults("members"), CircuitBreaker.ofDefaults("members"), SimpleMeterRegistry(),
    )
    private val requests = mutableListOf<TdApi.Function<*>>()

    private fun chat(type: TdApi.ChatType, total: Long) {
        fun members(ids: Iterable<Long>) = ids.map {
            TdApi.ChatMember().apply { memberId = TdApi.MessageSenderUser(it); status = TdApi.ChatMemberStatusMember() }
        }.let { TdApi.ChatMembers(total.toInt(), it.toTypedArray()) }
        every { client.send(any<TdApi.Function<TdApi.Object>>(), any<GenericResultHandler<TdApi.Object>>()) } answers {
            val request = firstArg<TdApi.Function<TdApi.Object>>()
            requests += request
            val response = when (request) {
                is TdApi.GetChat -> TdApi.Chat().apply { id = 42; this.type = type }
                is TdApi.GetSupergroupMembers -> members((1L..total).drop(request.offset).take(request.limit))
                is TdApi.SearchChatMembers -> members((1L..total).take(request.limit))
                else -> TdApi.Error(404, "Not Found")
            }
            secondArg<GenericResultHandler<TdApi.Object>>().onResult(Result.of(response))
        }
    }

    private fun page(offset: Int, limit: Int) = service.getChatMembers(42, "an", offset, limit).map { it.userId }

    @Test
    fun `supergroup pages continue instead of repeating the first one`() {
        chat(TdApi.ChatTypeSupergroup().apply { supergroupId = 7 }, total = 5)
        assertEquals(listOf(1L, 2L), page(0, 2))
        assertEquals(listOf(3L, 4L), page(2, 2))
        assertEquals(listOf(5L), page(4, 2))
        val request = requests.filterIsInstance<TdApi.GetSupergroupMembers>().first()
        assertEquals(7, request.supergroupId)
        assertEquals("an", (request.filter as TdApi.SupergroupMembersFilterSearch).query)
    }

    @Test
    fun `basic group pages are cut from one search`() {
        chat(TdApi.ChatTypeBasicGroup(7), total = 5)
        assertEquals(listOf(3L, 4L), page(2, 2))
        assertEquals(emptyList(), page(10, 2))
    }
}

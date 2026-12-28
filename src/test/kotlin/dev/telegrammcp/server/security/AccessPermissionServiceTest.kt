package dev.telegrammcp.server.security

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.telegrammcp.server.client.*
import dev.telegrammcp.server.config.*
import dev.telegrammcp.server.exception.ChatNotAllowedException
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.service.PlatformPaths
import dev.telegrammcp.server.service.OperationGuardService
import io.mockk.*
import io.modelcontextprotocol.common.McpTransportContext
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.server.McpSyncListFilter
import io.modelcontextprotocol.spec.McpSchema
import kotlinx.coroutines.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import org.springframework.security.core.context.SecurityContextHolder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class AccessPermissionServiceTest {
    @TempDir lateinit var directory: Path
    private val mapper = jacksonObjectMapper()
    @AfterEach fun cleanIdentity() { SecurityContextHolder.clearContext() }

    private fun policy(grants: List<PermissionGrant>): AccessPermissionService {
        val file = directory.resolve("permissions.json")
        Files.writeString(file, mapper.writeValueAsString(PermissionDocument(1, grants)))
        return AccessPermissionService(McpSecurityProperties(permissionsFile = file.toString()), PlatformPaths(), mapper)
    }

    private fun customize(
        permissions: AccessPermissionService,
        stdio: Boolean,
        builder: McpServer.SyncSpecification<*> = mockk(relaxed = true),
    ): McpServer.SyncSpecification<*> {
        val accounts = mockk<AccountAccessPolicy>()
        every { accounts.visibleAccounts() } returns listOf("work")
        val environment = MockEnvironment()
        if (stdio) environment.setActiveProfiles("stdio")
        McpHttpSecurityConfiguration().permissionToolFilter(permissions, accounts, environment).customize(builder)
        return builder
    }

    @Test
    fun `stdio without a permissions file installs no tool filter`() {
        val builder = customize(AccessPermissionService(McpSecurityProperties(), PlatformPaths(), mapper), stdio = true)
        verify(exactly = 0) { builder.addToolFilter(any()) }
        verify(exactly = 0) { builder.immediateExecution(true) }
    }

    @Test
    fun `a stdio-profile server without the single-session transport keeps the SDK filter`() {
        val permissions = policy(listOf(
            PermissionGrant("stdio", "work", setOf("read"), null),
            PermissionGrant("stdio", "personal", setOf("mutate"), null),
        ))
        val builder = customize(permissions, stdio = true)
        verify(exactly = 0) { builder.immediateExecution(true) }
        val filter = slot<McpSyncListFilter<McpSchema.Tool>>()
        verify(exactly = 1) { builder.addToolFilter(capture(filter)) }
        fun visible(name: String) = filter.captured.isVisible(
            McpTransportContext.EMPTY, McpSchema.Tool.builder(name, mapOf("type" to "object")).build(),
        )
        assertTrue(visible("get_history"))
        assertFalse(visible("send_message"))
    }

    @Test
    fun `a single-session stdio server with a permissions file installs no SDK filter because its transport filters`() {
        val builder = mockk<McpServer.SingleSessionSyncSpecification>(relaxed = true)
        customize(policy(emptyList()), stdio = true, builder)
        verify(exactly = 0) { builder.addToolFilter(any()) }
        verify(exactly = 0) { builder.immediateExecution(true) }
    }

    @Test
    fun `HTTP keeps immediate execution and the tool filter with or without a permissions file`() {
        val noFile = AccessPermissionService(McpSecurityProperties(), PlatformPaths(), mapper)
        for (permissions in listOf(noFile, policy(emptyList()))) {
            val builder = customize(permissions, stdio = false)
            verify(exactly = 1) { builder.immediateExecution(true) }
            verify(exactly = 1) { builder.addToolFilter(any()) }
        }
    }

    @Test
    fun `grants are an intersection with global chat policy and deny missing invocation context`() {
        val policy = policy(listOf(PermissionGrant("stdio", "work", setOf("read", "download"), setOf(42, 43))))
        val guard = GuardrailService(McpSecurityProperties(), TelegramProperties(
            security = TelegramProperties.SecurityProperties(allowedChatIds = listOf(42))), policy)
        assertFalse(guard.isChatAllowed(42))
        policy.withPermission("get_history", "work") {
            assertTrue(guard.isChatAllowed(42))
            assertFalse(guard.isChatAllowed(43))
            assertFailsWith<ChatNotAllowedException> { guard.validateChatAccess(44) }
            assertTrue(guard.hasRestrictedChatScope())
        }
        policy.withPermission("download_media", "work") { guard.validateChatAccess(42) }
        for (tool in listOf("send_message", "transcribe_voice_note", "register_internal_chat", "get_me")) {
            assertFailsWith<PermissionDeniedException>(tool) { policy.withPermission(tool, "work") { fail("must not execute") } }
        }
        assertFalse(guard.isChatAllowed(42))
        assertNull(AccessPermissionContext.current())
    }

    @Test
    fun `text processing requires quota in the permitted account and chat`() {
        val policy = policy(listOf(
            PermissionGrant("stdio", "work", setOf("quota"), setOf(42)),
            PermissionGrant("stdio", "personal", setOf("read", "mutate"), setOf(44)),
        ))
        val guard = GuardrailService(McpSecurityProperties(), TelegramProperties(), policy)
        for (tool in listOf("translate_message", "summarize_message", "prepare_reply")) {
            assertTrue(policy.allowsListedTool(tool, setOf("work")))
            assertFalse(policy.allowsListedTool(tool, setOf("personal")))
            policy.withPermission(tool, "work") {
                guard.validateChatAccess(42)
                assertFailsWith<ChatNotAllowedException> { guard.validateChatAccess(44) }
            }
            assertFailsWith<PermissionDeniedException> { policy.withPermission(tool, "personal") { fail() } }
        }
        // Neither returns chat data; without them the documented workflow cannot start.
        assertTrue(policy.allowsListedTool("list_text_styles"))
        assertTrue(policy.allowsListedTool("get_telegram_capabilities"))
        assertTrue(policy.allowsListedTool("validate_widget", setOf("work")))
        assertTrue(policy.allowsListedTool("get_rich_message"))
    }

    @Test
    fun `account discovery is listed for chat-scoped and quota-only clients`() {
        val policy = policy(listOf(
            PermissionGrant("scoped", "work", setOf("read"), setOf(42)),
            PermissionGrant("quota", "work", setOf("quota"), null),
        ))
        for (client in listOf("scoped", "quota")) {
            SecurityContextHolder.getContext().authentication = ApiKeyAuthToken(client)
            assertTrue(policy.allowsListedTool("list_accounts", setOf("work")), client)
            assertFalse(policy.allowsListedTool("list_accounts", emptySet()), client)
        }
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("stranger")
        assertFalse(policy.allowsListedTool("list_accounts", setOf("work")))
    }

    @Test
    fun `listed tools follow the client grants and hide account-wide tools from a chat scope`() {
        val policy = policy(listOf(
            PermissionGrant("reader", "work", setOf("read"), setOf(42)),
            PermissionGrant("writer", "*", setOf("mutate"), null),
        ))
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("reader")
        assertTrue(policy.allowsListedTool("get_history"))
        assertFalse(policy.allowsListedTool("get_me"))
        assertFalse(policy.allowsListedTool("send_message"))
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("writer")
        assertTrue(policy.allowsListedTool("send_message"))
        assertFalse(policy.allowsListedTool("get_history"))
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("stranger")
        assertFalse(policy.allowsListedTool("get_history"))
    }

    @Test
    fun `client account and action scopes cannot substitute for each other`() {
        val policy = policy(listOf(
            PermissionGrant("reader", "work", setOf("read"), null),
            PermissionGrant("writer", "personal", setOf("mutate"), setOf(42)),
        ))
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("reader")
        assertTrue(policy.isAccountVisible("work"))
        assertFalse(policy.isAccountVisible("personal"))
        policy.withPermission("get_me", "work") { assertNull(policy.requestChatIds()) }
        assertFailsWith<PermissionDeniedException> { policy.withPermission("send_message", "work") {} }
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("writer")
        policy.withPermission("send_message", "personal") { assertEquals(setOf(42L), policy.requestChatIds()) }
        assertFailsWith<PermissionDeniedException> { policy.withPermission("get_history", "personal") {} }
        assertFailsWith<PermissionDeniedException> { policy.withPermission("send_message", "work") {} }
    }

    @Test
    fun `account listings respect both API key scopes and grants`() {
        val policy = policy(listOf(PermissionGrant("agent", "work", setOf("read"), null)))
        val registry = TelegramAccountRegistry().also {
            for (label in listOf("work", "personal")) it.register(TelegramAccountRegistry.AccountHandle(label, mockk(relaxed = true)))
        }
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("agent", setOf("work", "personal"))
        val access = AccountAccessPolicy(registry, permissions = policy)
        assertEquals(listOf("work"), access.visibleAccounts())
        assertFailsWith<dev.telegrammcp.server.exception.AccountAccessDeniedException> { access.selectAccount(mapOf("account" to "personal")) }
        SecurityContextHolder.getContext().authentication = ApiKeyAuthToken("agent", setOf("personal"))
        assertTrue(access.visibleAccounts().isEmpty())
    }

    @Test
    fun `all writes have separate capabilities and scoped unknown tools fail closed`() {
        for (tool in OperationGuardService.WRITE_TOOLS) assertNotEquals("read", AccessPermissionService.actionFor(tool), tool)
        assertEquals("download", AccessPermissionService.actionFor("download_media"))
        assertEquals("quota", AccessPermissionService.actionFor("transcribe_voice_note"))
        assertEquals("policy", AccessPermissionService.actionFor("register_internal_chat"))
        val policy = policy(listOf(PermissionGrant("stdio", "work", setOf("read"), setOf(42))))
        assertFailsWith<PermissionDeniedException> { policy.withPermission("future_unreviewed_tool", "work") {} }
    }

    @Test
    fun `invalid configuration never silently falls back to permissive mode`() {
        for (json in listOf(
            "{\"version\":2,\"grants\":[]}",
            "{\"version\":1,\"grants\":[{\"client\":\"stdio\",\"account\":\"work\",\"actions\":[\"read\"]}]}",
            "{\"version\":1,\"grants\":[{\"client\":\"stdio\",\"account\":\"work\",\"actions\":[\"typo\"],\"chat_ids\":null}]}",
            "{\"version\":1,\"grants\":[],\"typo\":true}",
        )) {
            val file = Files.writeString(directory.resolve("bad.json"), json)
            assertFails { AccessPermissionService(McpSecurityProperties(permissionsFile = file.toString()), PlatformPaths(), mapper) }
        }
        val denyAll = policy(emptyList())
        assertFailsWith<PermissionDeniedException> { denyAll.withPermission("get_me", "work") {} }
    }

    @Test
    fun `permission file must be a regular file that other local users cannot rewrite`() {
        val real = directory.resolve("permissions.json")
        Files.writeString(real, mapper.writeValueAsString(PermissionDocument(1, emptyList())))
        val link = directory.resolve("permissions-link.json")
        if (runCatching { Files.createSymbolicLink(link, real) }.isSuccess) {
            val error = assertFails {
                AccessPermissionService(McpSecurityProperties(permissionsFile = link.toString()), PlatformPaths(), mapper)
            }
            assertContains(error.message.orEmpty(), "symbolic link")
        }

        val shared = runCatching {
            Files.setPosixFilePermissions(
                real,
                setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                    java.nio.file.attribute.PosixFilePermission.GROUP_WRITE,
                ),
            )
        }.isSuccess
        if (shared) {
            val error = assertFails {
                AccessPermissionService(McpSecurityProperties(permissionsFile = real.toString()), PlatformPaths(), mapper)
            }
            assertContains(error.message.orEmpty(), "MCP_PERMISSIONS_FILE")
        }
    }

    @Test
    fun `account and grants propagate into reused coroutine workers without leaking between requests`() {
        val registry = TelegramAccountRegistry().also {
            for (label in listOf("work", "personal")) it.register(TelegramAccountRegistry.AccountHandle(label, mockk(relaxed = true)))
        }
        val account = TelegramAccountContext(registry)
        for ((label, chat) in listOf("work" to 42L, "personal" to 43L)) {
            account.withAccount(label) {
                AccessPermissionContext.withScope(AccessPermissionContext.Scope(setOf(chat))) {
                    runBlocking(account.coroutineContext() + AccessPermissionContext.coroutineContext()) {
                        (1..12).map {
                            async(Dispatchers.IO) {
                                runInterruptible {
                                    assertEquals(label, account.currentAccount())
                                    assertEquals(setOf(chat), AccessPermissionContext.current()?.chatIds)
                                }
                            }
                        }.awaitAll()
                    }
                }
            }
            assertNull(AccessPermissionContext.current())
            assertFails { account.currentAccount() }
        }
    }
}

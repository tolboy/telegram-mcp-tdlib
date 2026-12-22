package dev.telegrammcp.server.tool.research

import com.fasterxml.jackson.databind.ObjectMapper
import dev.telegrammcp.server.client.TelegramClientService
import dev.telegrammcp.server.client.ToolCallDeadline
import dev.telegrammcp.server.config.PublicSearchProperties
import dev.telegrammcp.server.exception.ChatNotAllowedException
import dev.telegrammcp.server.exception.InvalidToolInputException
import dev.telegrammcp.server.model.TelegramMessage
import dev.telegrammcp.server.service.AuditService
import dev.telegrammcp.server.service.EntityResolverService
import dev.telegrammcp.server.service.GuardrailService
import dev.telegrammcp.server.tool.McpToolHandler
import dev.telegrammcp.server.tool.ToolNumbers
import dev.telegrammcp.server.tool.ToolSupport
import dev.telegrammcp.server.util.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import io.modelcontextprotocol.server.McpSyncServerExchange
import io.modelcontextprotocol.spec.McpSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale

/**
 * MCP tool: **search_public_messages** (read-only).
 *
 * Fans out [TelegramClientService.searchMessages] across a list of public chats
 * and returns flattened hits. Scoring or workflow decisions intentionally live
 * outside this standalone connector.
 *
 * The per-chat message cap is clamped to [PublicSearchProperties.LimitsProps.maxMessagesPerChat].
 */
@Component
class SearchMessagesForIntentTool(
    private val telegramClient: TelegramClientService,
    private val entityResolver: EntityResolverService,
    private val publicSearchProps: PublicSearchProperties,
    private val guardrailService: GuardrailService,
    private val auditService: AuditService,
    private val objectMapper: ObjectMapper,
    private val meterRegistry: MeterRegistry,
    private val accountContext: dev.telegrammcp.server.client.TelegramAccountContext? = null,
) : McpToolHandler {

    private val log = StructuredLogger.forClass<SearchMessagesForIntentTool>()

    companion object {
        const val TOOL_NAME = "search_public_messages"
        private const val MAX_CHATS = 25
        private const val MAX_QUERY_LENGTH = 256
        private const val MAX_QUERY_VARIANTS = 8

        @Suppress("JsonStandardCompliance")
        private val INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "chats": {
              "type": "array",
              "description": "Chat identifiers (numeric IDs or @usernames).",
              "items": { "type": ["string", "integer"] }
            },
            "query": { "type": "string", "description": "Primary search query in any language." },
            "query_variants": {
              "type": "array",
              "description": "Optional equivalent spellings, synonyms, or translations supplied by the caller; each is searched independently.",
              "items": { "type": "string" }
            },
            "limit_per_chat": { "type": "integer", "description": "Max messages per chat (clamped by public-search config)." }
          },
          "required": ["chats", "query"]
        }
        """.trimIndent()
    }

    override fun definition(): McpSchema.Tool = ToolSupport.definition(
        name = TOOL_NAME,
        description = "Read-only search across multiple chats using a primary query and optional caller-supplied multilingual variants.",
        inputSchema = INPUT_SCHEMA,
        objectMapper = objectMapper,
        dataSchema = dev.telegrammcp.server.tool.ToolOutputSchemas.search,
    )

    override fun execute(
        exchange: McpSyncServerExchange,
        arguments: Map<String, Any>,
    ): McpSchema.CallToolResult = ToolSupport.execute(
        toolName = TOOL_NAME,
        arguments = arguments,
        objectMapper = objectMapper,
        meterRegistry = meterRegistry,
        log = log,
        failureMessage = "Failed to search public messages",
        auditService = auditService,
    ) {
        if (!publicSearchProps.enabled) {
            throw InvalidToolInputException("Public search is disabled (public-search.enabled=false)")
        }
        val rawChats = arguments["chats"] as? List<*>
            ?: throw InvalidToolInputException("chats must be a JSON array")
        if (rawChats.isEmpty()) throw InvalidToolInputException("chats must not be empty")
        if (rawChats.size > MAX_CHATS) {
            throw InvalidToolInputException("chats exceeds maximum of $MAX_CHATS")
        }
        if (rawChats.any { it == null }) throw InvalidToolInputException("chats must not contain null")
        val query = arguments["query"]?.toString()?.takeIf { it.isNotBlank() }
            ?: throw InvalidToolInputException("query is required")
        if (query.length > MAX_QUERY_LENGTH) {
            throw InvalidToolInputException("query exceeds maximum length of $MAX_QUERY_LENGTH")
        }
        val requested = ToolNumbers.optionalInt(arguments, "limit_per_chat")
            ?: publicSearchProps.limits.maxMessagesPerChat
        val limit = requested.coerceIn(1, publicSearchProps.limits.maxMessagesPerChat)

        guardrailService.validateInput(query)
        val searchQueries = parseQueryVariants(query, arguments)
        searchQueries.forEach(guardrailService::validateInput)
        meterRegistry.counter("telegram.mcp.public_search.queries_total").increment(searchQueries.size.toDouble())
        log.withTool(TOOL_NAME).info(
            "Searching {} chats (limit_per_chat={}, query_variants={})",
            rawChats.size,
            limit,
            searchQueries.size,
        )

        // Phase 5: fan out per-chat searches in parallel under a bounded
        // semaphore, with a wall-clock timeout so a single slow chat cannot
        // block the entire tool call. Partial results are preserved on timeout.
        val fanout = publicSearchProps.fanout
        val timeoutMillis = minOf(
            fanout.toolCallTimeoutMs,
            ToolCallDeadline.remainingNanos()?.let { java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(it).coerceAtLeast(0) }
                ?: Long.MAX_VALUE,
        )
        val chatSemaphore = Semaphore(fanout.maxConcurrentChats.coerceAtLeast(1))
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val completedResults = ConcurrentHashMap<Int, Map<String, Any>>()
        val requestContext = (accountContext?.coroutineContext() ?: kotlin.coroutines.EmptyCoroutineContext) +
            dev.telegrammcp.server.security.AccessPermissionContext.coroutineContext() +
            ToolCallDeadline.coroutineContext() +
            dev.telegrammcp.server.client.McpCallCancellation.coroutineContext()
        val results: List<Map<String, Any>> = runBlocking(requestContext) {
            try {
                withTimeout(timeoutMillis) {
                    coroutineScope {
                        rawChats.mapIndexed { idx, raw ->
                            async(Dispatchers.IO) {
                                chatSemaphore.withPermit {
                                    searchChat(raw, searchQueries, limit)?.let { completedResults[idx] = it }
                                }
                            }
                        }.awaitAll().filterNotNull()
                    }
                }
            } catch (ex: TimeoutCancellationException) {
                timedOut.set(true)
                log.withTool(TOOL_NAME).warn(
                    "Tool call timed out after {}ms (chats={}, query_variants={})",
                    timeoutMillis, rawChats.size, searchQueries.size,
                )
            }
            completedResults.toSortedMap().values.toList()
        }

        val incompleteChats = rawChats.mapIndexedNotNull { index, raw ->
            if (completedResults.containsKey(index)) null else mapOf(
                "index" to index,
                "chat" to raw.toString(),
                "reason" to "timeout",
            )
        }
        val payload = linkedMapOf<String, Any>(
            "query" to query,
            "search_queries" to searchQueries,
            "limit_per_chat" to limit,
            "chats" to results,
            "complete" to (!timedOut.get() && results.all { it["complete"] == true }),
            "completion_scope" to "requested_query_pages",
            "incomplete_chats" to incompleteChats,
        )
        if (timedOut.get()) {
            payload["timed_out"] = true
            payload["timeout_ms"] = timeoutMillis
        }
        payload
    }

    /**
     * Resolve a single chat and run the parallel per-query fan-out inside it.
     * Returns `null` only when the input value itself is null. Resolution and
     * search failures are surfaced as an `error` entry so the model sees that
     * the chat was attempted.
     */
    private suspend fun searchChat(
        raw: Any?,
        expandedQueries: List<String>,
        limit: Int,
    ): Map<String, Any>? {
        val candidate = raw ?: return null
        val chatId = try {
            runInterruptible(Dispatchers.IO) { entityResolver.resolve(candidate) }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            log.withTool(TOOL_NAME).warn("Skipping an unresolved chat: {}", ex.javaClass.simpleName)
            return mapOf(
                "chat" to candidate.toString(),
                "error" to (ex.message ?: "resolution failed"),
                "messages" to emptyList<Any>(),
                "complete" to false,
                "partial_reasons" to listOf("resolution_failed"),
            )
        }
        return try {
            guardrailService.validateChatAccess(chatId)
            val outcome = searchExpandedMessages(chatId, expandedQueries, limit)
            val reasons = buildList {
                if (outcome.failedQueries.isNotEmpty()) add("query_failed")
                if (outcome.truncated) add("result_limit")
            }
            mapOf(
                "chat" to candidate.toString(),
                "chat_id" to chatId,
                "messages" to outcome.messages,
                "complete" to reasons.isEmpty(),
                "partial_reasons" to reasons,
                "failed_queries" to outcome.failedQueries,
                "truncated" to outcome.truncated,
                "scanned_count" to outcome.scannedCount,
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            log.withTool(TOOL_NAME).warn("Search failed in chat {}: {}", chatId, ex.message)
            // A refusal must not reveal which ID a username or phone resolved to.
            val identity = if (ex is ChatNotAllowedException) emptyMap() else mapOf("chat_id" to chatId)
            mapOf("chat" to candidate.toString()) + identity + mapOf(
                "error" to (ex.message ?: "search failed"),
                "messages" to emptyList<Any>(),
                "complete" to false,
                "partial_reasons" to listOf("chat_failed"),
            )
        }
    }

    /**
     * Fan out caller-supplied query variants inside one chat. Per-query results
     * are deduplicated by [TelegramMessage.dedupeKey] and reported through
     * low-cardinality aggregate metrics.
     */
    private data class QueryOutcome(
        val query: String,
        val messages: List<TelegramMessage> = emptyList(),
        val error: String? = null,
    )

    private data class SearchOutcome(
        val messages: List<TelegramMessage>,
        val failedQueries: List<Map<String, String>>,
        val truncated: Boolean,
        val scannedCount: Int,
    )

    private suspend fun searchExpandedMessages(
        chatId: Long,
        queries: List<String>,
        limit: Int,
    ): SearchOutcome = coroutineScope {
        val fanout = publicSearchProps.fanout
        val querySemaphore = Semaphore(fanout.maxConcurrentQueriesPerChat.coerceAtLeast(1))
        val outcomes = queries.map { q ->
            async(Dispatchers.IO) {
                querySemaphore.withPermit {
                    try {
                        val hits = runInterruptible(Dispatchers.IO) {
                            telegramClient.searchMessages(chatId, q, 0L, limit)
                        }
                        meterRegistry.counter("telegram.mcp.public_search.hits_total").increment(hits.size.toDouble())
                        QueryOutcome(q, hits)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        log.withTool(TOOL_NAME).debug(
                            "Per-query search failed (chat={}, {} characters): {}", chatId, q.length, ex.message,
                        )
                        QueryOutcome(q, error = ex.message ?: "search failed")
                    }
                }
            }
        }.awaitAll()

        val deduped = linkedMapOf<String, TelegramMessage>()
        outcomes.forEach { outcome ->
            outcome.messages.forEach { message -> deduped.putIfAbsent(message.dedupeKey(), message) }
        }
        SearchOutcome(
            messages = deduped.values.take(limit),
            failedQueries = outcomes.mapNotNull { outcome ->
                outcome.error?.let { mapOf("query" to outcome.query, "error" to it) }
            },
            truncated = deduped.size > limit || outcomes.any { it.messages.size >= limit },
            scannedCount = outcomes.sumOf { it.messages.size },
        )
    }

    private fun TelegramMessage.dedupeKey(): String =
        if (messageId > 0) {
            "$chatId:$messageId"
        } else {
            listOf(chatId.toString(), senderId?.toString().orEmpty(), date.toString(), text.orEmpty().take(160))
                .joinToString("\u001f")
        }

    private fun parseQueryVariants(primaryQuery: String, arguments: Map<String, Any>): List<String> {
        if (!arguments.containsKey("query_variants")) return listOf(primaryQuery)
        val variants = arguments["query_variants"] as? List<*>
            ?: throw InvalidToolInputException("query_variants must be a JSON array")
        val extra = variants.mapIndexed { index, raw ->
            val text = raw as? String
                ?: throw InvalidToolInputException("query_variants[$index] must be a non-blank string")
            val trimmed = text.trim()
            if (trimmed.isBlank()) throw InvalidToolInputException("query_variants[$index] must be a non-blank string")
            if (trimmed.length > MAX_QUERY_LENGTH) {
                throw InvalidToolInputException("query variants must be $MAX_QUERY_LENGTH characters or fewer")
            }
            trimmed
        }
        return sequenceOf(primaryQuery)
            .plus(extra.asSequence().take(MAX_QUERY_VARIANTS - 1))
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(MAX_QUERY_VARIANTS)
            .toList()
    }
}

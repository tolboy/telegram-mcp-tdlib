package dev.telegrammcp.server.security

import dev.telegrammcp.server.resource.ResourceSubscriptionRegistry
import io.modelcontextprotocol.common.McpTransportContext
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.spec.McpError
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.spec.McpStreamableServerSession
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletRequestWrapper
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpSession
import jakarta.servlet.http.Part
import org.slf4j.LoggerFactory
import org.springframework.ai.mcp.customizer.McpSyncServerCustomizer
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStreamableServerTransportProvider
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import org.springframework.core.ParameterizedTypeReference
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpRange
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.server.RequestPath
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.MultiValueMap
import org.springframework.validation.BindException
import org.springframework.web.accept.ApiVersionStrategy
import org.springframework.web.bind.WebDataBinder
import org.springframework.web.servlet.function.HandlerFunction
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.ServerRequest
import org.springframework.web.servlet.function.ServerResponse
import org.springframework.web.util.UriBuilder
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.Charset
import java.security.Principal
import java.time.Duration
import java.util.Locale
import java.util.Optional
import java.util.OptionalLong
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/** HTTP MCP session limits and idle reclamation settings (`mcp.sessions.*`). */
@ConfigurationProperties(prefix = "mcp.sessions")
data class McpSessionProperties(
    val maxSessions: Int = McpSessionPrincipalBinder.MAX_SESSIONS,
    /**
     * `0` derives [resolvedMaxPerPrincipal] as `min(256, maxSessions)`.
     * An explicit value must be in `1..maxSessions`.
     */
    val maxPerPrincipal: Int = 0,
    val idleTimeout: Duration = McpSessionPrincipalBinder.IDLE_TIMEOUT,
) {
    val resolvedMaxPerPrincipal: Int =
        if (maxPerPrincipal == 0) {
            minOf(McpSessionPrincipalBinder.MAX_SESSIONS_PER_PRINCIPAL, maxSessions)
        } else {
            maxPerPrincipal
        }

    init {
        require(maxSessions in 1..MAX_SESSIONS_CEILING) {
            "mcp.sessions.max-sessions must be in 1..$MAX_SESSIONS_CEILING"
        }
        require(resolvedMaxPerPrincipal in 1..maxSessions) {
            "mcp.sessions.max-per-principal must be in 1..mcp.sessions.max-sessions ($maxSessions)"
        }
        require(!idleTimeout.isNegative && !idleTimeout.isZero && idleTimeout <= MAX_IDLE_TIMEOUT) {
            "mcp.sessions.idle-timeout must be positive and at most 24h"
        }
    }

    fun sweepInterval(): Duration {
        val quarter = idleTimeout.dividedBy(4)
        return when {
            quarter < MIN_SWEEP_INTERVAL -> MIN_SWEEP_INTERVAL
            quarter > MAX_SWEEP_INTERVAL -> MAX_SWEEP_INTERVAL
            else -> quarter
        }
    }

    companion object {
        const val MAX_SESSIONS_CEILING = 65_536
        val MAX_IDLE_TIMEOUT: Duration = Duration.ofHours(24)
        val MIN_SWEEP_INTERVAL: Duration = Duration.ofMillis(25)
        val MAX_SWEEP_INTERVAL: Duration = Duration.ofSeconds(30)
    }
}

@Configuration
class McpHttpSecurityConfiguration {
    private val log = LoggerFactory.getLogger(McpHttpSecurityConfiguration::class.java)
    private val initSessionTracker = ThreadLocal<String?>()

    @Bean
    @Profile("!stdio")
    @ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = ["enabled"], havingValue = "true", matchIfMissing = true)
    fun webMvcStreamableServerTransportProvider(
        @Qualifier("mcpServerJsonMapper") mapper: JsonMapper,
        properties: McpServerStreamableHttpProperties,
        sessionProperties: McpSessionProperties,
    ): WebMvcStreamableServerTransportProvider {
        validateKeepAliveInterval(properties.keepAliveInterval)
        return WebMvcStreamableServerTransportProvider.builder()
            .jsonMapper(JacksonMcpJsonMapper(mapper))
            .mcpEndpoint(properties.mcpEndpoint)
            .keepAliveInterval(properties.keepAliveInterval)
            // Keep internal DELETE available so expired sessions are closed and removed
            // from the SDK transport; external DELETE honors properties.isDisallowDelete
            // in webMvcStreamableServerRouterFunction.
            .disallowDelete(false)
            // Disable Spring AI's internal Flux.interval(T, T) idle sweep: it runs at
            // period T (so slots can linger up to ~2T) and evicts active GET SSE streams
            // that send no further requests. McpSessionPrincipalBinder + sweeper own expiry.
            .sessionIdleTimeout(null)
            .maxSessions(sessionProperties.maxSessions.toLong())
            .contextExtractor { request ->
                if (request is InternalDeleteServerRequest) McpTransportContext.EMPTY
                else McpRequestIdentity.capture()
            }
            .build()
    }

    @Bean
    @Profile("!stdio")
    @ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = ["enabled"], havingValue = "true", matchIfMissing = true)
    fun mcpSessionFactoryTrackingInitializer(
        transport: WebMvcStreamableServerTransportProvider,
    ): SmartInitializingSingleton = SmartInitializingSingleton {
        installInitSessionTracker(transport)
    }

    @Bean
    @Profile("!stdio")
    @ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = ["enabled"], havingValue = "true", matchIfMissing = true)
    fun webMvcStreamableServerRouterFunction(
        transport: WebMvcStreamableServerTransportProvider,
        @Qualifier("mcpServerJsonMapper") mcpJsonMapper: JsonMapper,
        properties: McpServerStreamableHttpProperties,
        binder: McpSessionPrincipalBinder,
    ): RouterFunction<ServerResponse> {
        val sdkJsonMapper = JacksonMcpJsonMapper(mcpJsonMapper)
        return transport.routerFunction.filter { request, next ->
            if (properties.isDisallowDelete && request.method() == HttpMethod.DELETE) {
                return@filter ServerResponse.status(HttpStatus.METHOD_NOT_ALLOWED).build()
            }
            if (request.method() == HttpMethod.POST &&
                request.headers().header(McpSessionPrincipalBinder.HEADER).isEmpty()
            ) {
                // No legitimate sessionless MCP request (only `initialize`) exceeds 1 MiB.
                // Enforce the limit consistently for both declared Content-Length and chunked
                // bodies (including truncated CachedBodyRequest from McpCancellationFilter)
                // before reaching the SDK transport.
                if (request.servletRequest().contentLengthLong > McpRoutingHeaderPolicy.MAX_BODY_BYTES) {
                    return@filter payloadTooLargeResponse()
                }
                val cached = findCachedBody(request.servletRequest())
                val (bytes, forwarded) = if (cached != null) {
                    if (cached.size > McpRoutingHeaderPolicy.MAX_BODY_BYTES) {
                        return@filter payloadTooLargeResponse()
                    }
                    cached to request
                } else {
                    val read = request.servletRequest().inputStream.readNBytes(McpRoutingHeaderPolicy.MAX_BODY_BYTES + 1)
                    if (read.size > McpRoutingHeaderPolicy.MAX_BODY_BYTES) {
                        return@filter payloadTooLargeResponse()
                    }
                    // Since Spring AI 2.1.1 the transport reads the servlet stream, not the
                    // ServerRequest body, so the consumed bytes must be replayed there.
                    read to ServerRequest.create(CachedBodyRequest(request.servletRequest(), read), request.messageConverters())
                }
                // Spring AI 2.1.0 + MCP SDK 2.2.1 insert the session into transport.sessions
                // before initResult.block(), where missing params or null protocolVersion throw
                // and leak an unowned session. Reject early with 400 using the same JSON mapper.
                if (isInvalidInitializeRequest(bytes, mcpJsonMapper)) {
                    return@filter ServerResponse.badRequest()
                        .body(
                            McpError.builder(McpSchema.ErrorCodes.INVALID_PARAMS)
                                .message("Invalid initialize request: protocolVersion is required")
                                .build(),
                        )
                }
                // Defense in depth: track any session created during handleInitRequest and
                // evict it immediately if initialize fails via any other SDK failure path.
                initSessionTracker.remove()
                try {
                    val response = next.handle(forwarded)
                    val startedId = initSessionTracker.get()
                    val headerId = response.headers().getFirst(McpSessionPrincipalBinder.HEADER)
                    val succeeded = response.statusCode().is2xxSuccessful && headerId != null
                    if (!succeeded) {
                        val orphanId = startedId ?: headerId
                        if (orphanId != null) {
                            binder.evictOrphanSession(orphanId)
                        }
                    } else {
                        request.servletRequest().setAttribute(McpSessionPrincipalFilter.STARTED_SESSION_ATTR, headerId)
                        if (startedId != null && startedId != headerId) {
                            binder.evictOrphanSession(startedId)
                        }
                    }
                    return@filter response
                } catch (failure: Throwable) {
                    val orphanId = initSessionTracker.get()
                    if (orphanId != null) {
                        runCatching { binder.evictOrphanSession(orphanId) }
                    }
                    throw failure
                } finally {
                    initSessionTracker.remove()
                }
            }
            // MCP SDK 2.2.1's replay() is always empty, and Spring AI's Last-Event-ID
            // branch never installs a listening stream or completes async, which would
            // pin the slot without pings. Hide Last-Event-ID so a reconnecting GET
            // attaches as the session's normal listening stream.
            val effectiveRequest = if (request.method() == HttpMethod.GET &&
                request.headers().header(LAST_EVENT_ID_HEADER).isNotEmpty()
            ) {
                ServerRequest.from(request).headers { it.remove(LAST_EVENT_ID_HEADER) }.build()
            } else {
                request
            }
            val response = next.handle(effectiveRequest)
            // A late reply to a timed-out server request (for example a keep-alive ping
            // after client sleep) fails inside McpStreamableServerSession.accept with an
            // unknown request id, making Spring AI return 500. Answer 202 so clients and
            // the bundled HTTP-to-STDIO bridge stay connected.
            if (request.method() == HttpMethod.POST &&
                request.headers().header(McpSessionPrincipalBinder.HEADER).isNotEmpty() &&
                response.statusCode().value() == HttpServletResponse.SC_INTERNAL_SERVER_ERROR
            ) {
                val cached = findCachedBody(request.servletRequest())
                if (cached != null && isJsonRpcResponseWithId(cached, sdkJsonMapper)) {
                    return@filter ServerResponse.accepted().build()
                }
            }
            // The transport's own 404 means the SDK no longer has this session.
            // A routing miss never enters this router, so it does not set the attribute.
            if (response.statusCode().value() == HttpServletResponse.SC_NOT_FOUND &&
                request.headers().header(McpSessionPrincipalBinder.HEADER).isNotEmpty()
            ) {
                request.servletRequest().setAttribute(McpSessionPrincipalFilter.SESSION_MISSING_ATTR, true)
            }
            response
        }
    }

    @Bean
    @Profile("!stdio")
    fun mcpSessionPrincipalBinder(
        sessionProperties: McpSessionProperties,
        streamableProperties: ObjectProvider<McpServerStreamableHttpProperties>,
        transportProvider: ObjectProvider<WebMvcStreamableServerTransportProvider>,
        resourceSubscriptions: ObjectProvider<ResourceSubscriptionRegistry>,
    ): McpSessionPrincipalBinder {
        val endpoint = streamableProperties.ifAvailable?.mcpEndpoint ?: "/mcp"
        val cachedDeleteHandler = AtomicReference<HandlerFunction<ServerResponse>?>()
        fun resolveDeleteHandler(): HandlerFunction<ServerResponse>? {
            cachedDeleteHandler.get()?.let { return it }
            val transport = transportProvider.ifAvailable ?: return null
            val handler = transport.routerFunction.route(InternalDeleteServerRequest(endpoint, "")).orElse(null)
            if (handler != null) cachedDeleteHandler.compareAndSet(null, handler)
            return cachedDeleteHandler.get()
        }
        return McpSessionPrincipalBinder(
            maxSessions = sessionProperties.maxSessions,
            maxSessionsPerPrincipal = sessionProperties.resolvedMaxPerPrincipal,
            idleTimeout = sessionProperties.idleTimeout,
            onSessionExpired = { sessionId ->
                val released = try {
                    val handler = resolveDeleteHandler()
                    if (handler == null) {
                        true
                    } else {
                        val response = handler.handle(InternalDeleteServerRequest(endpoint, sessionId))
                        val status = response.statusCode().value()
                        if (status !in 200..299 && status != HttpServletResponse.SC_NOT_FOUND) {
                            log.warn("Unexpected HTTP {} while evicting expired MCP session {}", status, sessionId)
                        }
                        status in 200..299 || status == HttpServletResponse.SC_NOT_FOUND
                    }
                } catch (failure: Exception) {
                    log.warn("Failed to evict expired MCP session {}: {}", sessionId, failure.message, failure)
                    false
                }
                if (released) {
                    resourceSubscriptions.ifAvailable?.forget(sessionId)
                }
                released
            },
            onSessionActive = { sessionId ->
                resourceSubscriptions.ifAvailable?.touch(sessionId)
            },
            onSessionClosed = { sessionId ->
                resourceSubscriptions.ifAvailable?.forget(sessionId)
            },
        )
    }

    @Bean
    @Profile("!stdio")
    fun mcpSessionSweepLifecycle(
        binder: McpSessionPrincipalBinder,
        sessionProperties: McpSessionProperties,
    ): McpSessionSweepLifecycle = McpSessionSweepLifecycle(binder, sessionProperties.sweepInterval())

    @Bean
    @Primary
    fun permissionToolFilter(
        permissions: AccessPermissionService,
        accounts: AccountAccessPolicy,
        environment: Environment,
    ): McpSyncServerCustomizer = McpSyncServerCustomizer { builder ->
        val stdio = environment.acceptsProfiles(Profiles.of("stdio"))
        // Off immediate execution the SDK joins filter answers across threads and can drop a tool in
        // filterWhen, even for a pass-through filter. StdioToolListTransport filters STDIO lists instead;
        // a server that does not use that single-session transport keeps the SDK filter.
        if (stdio && (!permissions.enabled || builder is McpServer.SingleSessionSyncSpecification)) {
            return@McpSyncServerCustomizer
        }

        // Spring AI's servlet customizer also does this. It accepts only one
        // customizer, so retain that behavior in our primary customization.
        if (!stdio) builder.immediateExecution(true)
        builder.addToolFilter { context, tool ->
            McpRequestIdentity.withIdentity(context) {
                permissions.allowsListedTool(tool.name(), accounts.visibleAccounts().toSet())
            }
        }
    }

    private fun installInitSessionTracker(transport: WebMvcStreamableServerTransportProvider) {
        val field = WebMvcStreamableServerTransportProvider::class.java.getDeclaredField("sessionFactory")
        field.isAccessible = true
        val current = field.get(transport) as? McpStreamableServerSession.Factory
            ?: error("MCP transport sessionFactory is missing; a failed initialize would leak an SDK session")
        if (current is TrackingSessionFactory) return
        transport.setSessionFactory(TrackingSessionFactory(current, initSessionTracker))
    }

    private class TrackingSessionFactory(
        private val delegate: McpStreamableServerSession.Factory,
        private val tracker: ThreadLocal<String?>,
    ) : McpStreamableServerSession.Factory {
        override fun startSession(
            initializeRequest: McpSchema.InitializeRequest?,
        ): McpStreamableServerSession.McpStreamableServerSessionInit {
            val init = delegate.startSession(initializeRequest)
            tracker.set(init.session().id)
            return init
        }
    }

    companion object {
        private const val LAST_EVENT_ID_HEADER = "Last-Event-ID"

        internal fun validateKeepAliveInterval(interval: Duration?) {
            if (interval != null) {
                require(!interval.isNegative && !interval.isZero) {
                    "spring.ai.mcp.server.streamable-http.keep-alive-interval must be positive"
                }
            }
        }

        private fun payloadTooLargeResponse(): ServerResponse =
            ServerResponse.status(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(McpRoutingHeaderPolicy.TOO_LARGE_BYTES)

        internal fun isJsonRpcResponseWithId(bytes: ByteArray, mapper: JacksonMcpJsonMapper): Boolean {
            val message = runCatching {
                McpSchema.deserializeJsonRpcMessage(mapper, String(bytes, Charsets.UTF_8))
            }.getOrNull()
            return message is McpSchema.JSONRPCResponse && message.id() != null
        }

        private fun findCachedBody(request: ServletRequest): ByteArray? {
            var current: ServletRequest? = request
            while (current != null) {
                if (current is CachedBodyRequest) return current.cachedBody
                current = (current as? ServletRequestWrapper)?.request
            }
            return null
        }

        internal fun isInvalidInitializeRequest(bytes: ByteArray, mapper: JsonMapper): Boolean {
            val root = runCatching { mapper.readTree(bytes) }.getOrNull() ?: return false
            if (!root.isObject) return false
            if (root.path("method").takeIf { it.isString }?.asString() != McpSchema.METHOD_INITIALIZE) return false
            val params = root.get("params")
            if (params == null || !params.isObject) return true
            val protocolVersion = params.get("protocolVersion")
            return protocolVersion == null || !protocolVersion.isString || protocolVersion.asString().isBlank()
        }
    }
}

/**
 * Reclaims idle sessions that have no open GET stream. The sweep never writes
 * to a socket, so a stalled SSE client cannot delay it. Open streams are kept
 * alive by the SDK keep-alive ping; a failed write ends that stream, and the
 * next sweep then applies [McpSessionPrincipalBinder]'s idle timeout.
 */
class McpSessionSweepLifecycle(
    private val binder: McpSessionPrincipalBinder,
    private val sweepInterval: Duration,
) : SmartLifecycle {
    @Volatile
    private var scheduler: ScheduledExecutorService? = null

    @Synchronized
    override fun start() {
        if (scheduler != null) return
        val intervalMs = sweepInterval.toMillis().coerceAtLeast(1L)
        scheduler = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "mcp-session-reaper").apply { isDaemon = true }
        }.also {
            it.scheduleWithFixedDelay(
                { runCatching { binder.reclaimIdleSessions() } },
                intervalMs,
                intervalMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    @Synchronized
    override fun stop() {
        scheduler?.shutdownNow()
        scheduler = null
    }

    override fun isRunning(): Boolean = scheduler != null
}

/**
 * Minimal synthetic DELETE [ServerRequest] used only for internal idle-session
 * eviction through [WebMvcStreamableServerTransportProvider.getRouterFunction].
 */
private class InternalDeleteServerRequest(
    private val endpoint: String,
    sessionId: String,
) : ServerRequest {
    private val requestUri: URI = URI.create("http://localhost$endpoint")
    private val parsedPath: RequestPath = RequestPath.parse(endpoint, "")
    private val httpHeaders: HttpHeaders = HttpHeaders().apply {
        if (sessionId.isNotEmpty()) set(McpSessionPrincipalBinder.HEADER, sessionId)
    }
    private val requestHeaders = object : ServerRequest.Headers {
        override fun accept(): List<MediaType> = httpHeaders.accept
        override fun acceptCharset(): List<Charset> = httpHeaders.acceptCharset
        override fun acceptLanguage(): List<Locale.LanguageRange> = httpHeaders.acceptLanguage
        override fun contentLength(): OptionalLong = OptionalLong.empty()
        override fun contentType(): Optional<MediaType> = Optional.empty()
        override fun host(): InetSocketAddress? = null
        override fun range(): List<HttpRange> = emptyList()
        override fun header(headerName: String): List<String> = httpHeaders[headerName].orEmpty()
        override fun asHttpHeaders(): HttpHeaders = httpHeaders
    }
    private val attrs: MutableMap<String, Any> = HashMap()
    private val emptyParams: MultiValueMap<String, String> = LinkedMultiValueMap()
    private val emptyCookies: MultiValueMap<String, Cookie> = LinkedMultiValueMap()

    private val proxyServletRequest: HttpServletRequest = Proxy.newProxyInstance(
        HttpServletRequest::class.java.classLoader,
        arrayOf(HttpServletRequest::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "getMethod" -> HttpMethod.DELETE.name()
            "getRequestURI", "getServletPath" -> endpoint
            "getContextPath" -> ""
            "getAttribute" -> attrs[args?.get(0) as? String]
            "setAttribute" -> {
                val key = args?.get(0) as? String
                val value = args?.get(1)
                if (key != null) {
                    if (value == null) attrs.remove(key) else attrs[key] = value
                }
                null
            }
            "removeAttribute" -> {
                (args?.get(0) as? String)?.let(attrs::remove)
                null
            }
            "toString" -> "InternalDeleteServletRequest($endpoint)"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.get(0)
            else -> throw UnsupportedOperationException("Unsupported internal servlet request method: ${method.name}")
        }
    } as HttpServletRequest

    override fun method(): HttpMethod = HttpMethod.DELETE
    override fun uri(): URI = requestUri
    override fun uriBuilder(): UriBuilder = UriComponentsBuilder.fromUri(requestUri)
    override fun path(): String = endpoint
    override fun requestPath(): RequestPath = parsedPath
    override fun headers(): ServerRequest.Headers = requestHeaders
    override fun cookies(): MultiValueMap<String, Cookie> = emptyCookies
    override fun remoteAddress(): Optional<InetSocketAddress> = Optional.empty()
    override fun messageConverters(): List<HttpMessageConverter<*>> = emptyList()
    override fun apiVersionStrategy(): ApiVersionStrategy? = null
    override fun <T : Any> body(bodyType: Class<T>): T = throw UnsupportedOperationException()
    override fun <T : Any> body(bodyType: ParameterizedTypeReference<T>): T = throw UnsupportedOperationException()
    override fun <T : Any> bind(bindType: Class<T>, dataBinderCustomizer: Consumer<WebDataBinder>): T =
        throw UnsupportedOperationException()
    override fun attributes(): MutableMap<String, Any> = attrs
    override fun params(): MultiValueMap<String, String> = emptyParams
    override fun multipartData(): MultiValueMap<String, Part> = throw UnsupportedOperationException()
    override fun pathVariables(): Map<String, String> = emptyMap()
    override fun session(): HttpSession = throw UnsupportedOperationException()
    override fun principal(): Optional<Principal> = Optional.empty()
    override fun servletRequest(): HttpServletRequest = proxyServletRequest
}

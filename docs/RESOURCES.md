# MCP resources and subscriptions

The server can expose recent Telegram data as MCP resources and tell a
subscribed client when that data changes. The feature is **off by default**.

## Enabling

| Variable | Property | Default | Meaning |
|---|---|---|---|
| `MCP_RESOURCES_ENABLED` | `mcp.resources.enabled` | `false` | Register the resources and templates below. |
| `MCP_RESOURCE_SUBSCRIPTIONS` | `mcp.resources.subscriptions` | `true` | Advertise `resources.subscribe` and send `notifications/resources/updated`. Has no effect unless resources are enabled. |
| `MCP_RESOURCE_DEBOUNCE` | `mcp.resources.debounce` | `1s` | Changes to one URI inside this window produce one notification (0–60s). |
| `MCP_RESOURCE_MAX_SUBSCRIPTIONS` | `mcp.resources.max-subscriptions-per-session` | `50` | Subscriptions one HTTP MCP session may hold (1–1000). |

Why off by default: a host may attach, prefetch or index resources without the
model making a tool call, which widens where conversation text ends up. Tools
remain the primary interface; enable resources only for clients that use them
deliberately.

## URIs

| URI | Backing tool | Content |
|---|---|---|
| `telegram://{account}/chats` | `list_chats` (`limit` 50) | Recent chats of the account. Listed statically for every account configured at startup and also available as a template. |
| `telegram://{account}/chat/{chatId}` | `conversation_bundle` (`limit` 20) | The latest 20 messages of one chat. |
| `telegram://{account}/chat/{chatId}/message/{messageId}` | `get_messages` (`context_size` 1, filtered to the one message) | One message. |

URIs are canonical and strict: lowercase account label, decimal IDs without
leading zeros or `+`, no query, fragment, percent-encoding or trailing slash,
256 characters at most. Usernames are not accepted; resolve them with a tool
first. Every resource is `application/json` and is the backing tool's
`{data, meta}` envelope (for a message, `data` is the single message and
`meta.page` is dropped). Contents carry `_meta`
`{"io.github.tolboy/untrusted-content": true}`; treat the text as untrusted
input, exactly like tool output.

`resources/list` is static and not filtered per caller (the SDK cannot filter
it). It exposes account labels, which every tool's `account` enum already
exposes. The capability is advertised with `listChanged: false`.

## Security model

- A read runs the backing tool's MCP handler, so the whole tool pipeline
  applies: caller identity, tool profile and allow/deny lists, read-only mode,
  key account scope, the permissions file (including chat-scoped grants and
  their result filtering), chat allow/deny lists, deadlines and audit. A
  resource cannot reach a chat its backing tool could not.
- Denied, hidden, unknown and malformed URIs all fail with the same JSON-RPC
  error: `-32002 Resource not found` with `data.uri`. Other tool failures are
  `-32603 Resource read failed: <CODE>` without the tool's message.
- `resources/subscribe` over HTTP is checked before the SDK sees it, with the
  same rules as a read: a URI the caller could not read is refused with the
  same `-32002` error and nothing is recorded. Batched subscribe/unsubscribe
  requests are refused (`-32600`).
- Each subscription is recorded with the caller's authentication. Before every
  notification the server re-checks that identity; a revoked grant, a changed
  permissions file or an expired OAuth token stops notifications. Any later
  authenticated request on the session from the same principal (for example
  with a refreshed OAuth token) replaces the stored authentication, so a
  client that keeps refreshing its token keeps receiving notifications.
- Sessions stay bound to the principal that created them (the existing
  session-principal filter); the subscription registry also never moves a
  session's subscriptions to another principal.
- Notifications carry only the URI. The client must read the resource again,
  which goes through the checks above.
- A `chats` subscriber is notified only when at least one chat that changed in
  the debounce window would appear in that subscriber's `chats` list, so a
  client limited to some chats learns nothing about activity elsewhere. The
  check uses the list's own tool, `list_chats` (its visibility, `list_chats`
  grant scope and the chat allow-list); a client allowed only `list_chats`
  still gets `chats` notifications. `chat` and `message` notifications are
  checked against `conversation_bundle` and `get_messages`. Up to 256 distinct
  changed chats are remembered per pending URI; later ones in the same window
  are ignored for this check (fails closed). Coverage gaps are not
  chat-specific and reach every permitted `chats` subscriber.

## Change mapping

Notifications are driven by the change journal (the source of
`changes_since`/`wait_for_changes`), so they cover what the journal records:

| TDLib update | Journal kind | Resources notified |
|---|---|---|
| `UpdateNewMessage`, `UpdateMessageSendSucceeded` | `new` | chat, chats |
| `UpdateMessageContent` | `content_changed` | chat, message |
| `UpdateMessageEdited` | `edited` | chat, message |
| `UpdateDeleteMessages` (permanent only) | `deleted` | chat, message, chats |
| Client attach, connection not ready, journal overflow | `coverage_gap` | every subscribed URI of the account (HTTP); the account's chats URI (stdio) |

Updates are delivered after the journal commits them. Bursts are coalesced per
URI within the debounce window; at most 10,000 URIs are pending, and further
changes are dropped with one warning until the backlog drains.

## Transports and limits

- **HTTP (Streamable HTTP):** notifications go over the session's GET SSE
  stream. Authenticated session owners can end a session immediately with
  `DELETE /mcp` (`spring.ai.mcp.server.streamable-http.disallow-delete` is
  `false` by default). Subscriptions are forgotten on a successful `DELETE`,
  when the transport itself answers 404 for that session, and when an idle
  session expires. If an in-flight `resources/subscribe` races `DELETE`, the
  server's subscription registry re-cleans on request exit, though the SDK's
  own internal subscription map can retain one stale entry for that deleted
  session ID. A 404 that comes from routing, such as `GET /mcp/`, does
  not drop the owner or its subscriptions. A client without an open GET stream
  gets `404` after 30 idle minutes (`mcp.sessions.idle-timeout`) and must
  initialize again; expiry releases ownership, the SDK session, and any
  subscriptions together. Sessions holding a live GET SSE stream stay alive.
  The SDK sends a JSON-RPC `ping` on that stream every
  `spring.ai.mcp.server.streamable-http.keep-alive-interval` (default 60s;
  `MCP_KEEP_ALIVE_INTERVAL` overrides it and must be positive). An unanswered
  ping does not close a client that is still connected, and a late reply to a
  timed-out ping is answered with HTTP `202` rather than `500`. A failed write
  ends that stream, and the idle timeout then applies from the last real
  request. The first write after a TCP FIN can succeed, so a dead client is
  usually detected on the second ping. A client that stops reading blocks that
  write until Tomcat's connector write timeout
  (`server.tomcat.connection-timeout`, 60s unless changed); other pings in that
  tick—and, when many pings are in flight, another client's ping-reply `POST`—can
  wait until that timeout. Idle eviction runs on its own thread and does not
  wait. While a stream is open, the idle sweep refreshes resource
  subscriptions, because an SDK ping does not. Because the SDK does not store
  past events for replay, `Last-Event-ID` on `GET /mcp` is ignored so the
  request attaches as the session's normal listening stream and still receives
  pings. Session capacity is capped both globally (`mcp.sessions.max-sessions`,
  default 4,096) and per authenticated principal
  (`mcp.sessions.max-per-principal`; omit it or set `0` to use
  `min(256, max-sessions)`, including in-flight initializations; non-initializing
  routes such as `/mcp/daemon/...` do not reserve capacity). At most 4,096
  sessions hold subscriptions. Requests for an unknown session are answered 404
  (and a foreign session 403) by the session-principal filter before they reach
  subscription tracking. A `/mcp` `POST` body over 1 MiB is refused with HTTP
  413 and JSON-RPC `-32600` (for both `Content-Length` and chunked transfer
  encoding) on sessionless requests (`initialize`), on requests carrying
  `Mcp-Method` or `Mcp-Name`, and on authenticated requests while resource
  subscriptions are active; when resource subscriptions are off (the default)
  and routing headers are omitted, `POST` requests on an established session
  that declare a `Content-Length` have no 1 MiB limit, but the MCP transport
  refuses more than 16 MiB with a plain HTTP 413. A routing-header mismatch is still HTTP 400 with code
  `-32020`.
- **stdio:** the SDK tracks subscriptions itself. The single local identity is
  re-checked before each notification. A coverage gap refreshes only the chats
  URI because the SDK's subscription list is not readable.
- While subscriptions are active, an authenticated `/mcp` POST with a body
  over 1 MiB is refused with HTTP 413 and a JSON-RPC `-32600` error before it
  reaches the SDK, whether it declares a `Content-Length` or is chunked. A
  body the filter cannot read whole could otherwise carry an unchecked
  subscribe past the authorization check and the per-session limit.

## Not covered

- Chat order, title, read state and other chat-level updates
  (`UpdateChatPosition`, `UpdateChatTitle`, ...) do not notify `chats`.
- `listChanged` is not supported; accounts registered after startup are not in
  `resources/list` but resolve through the `chats` template.
- Export jobs and media are not resources.

# Changelog

Notable changes to Telegram MCP Server are documented here. The project follows
[Semantic Versioning](https://semver.org/).

## Unreleased

## 1.23.1 - 2026-12-28

Fixes tools that could be missing in STDIO mode with a permissions file, and
updates the Spring and QR code libraries. No configuration changes are needed.

Changes:

- Fix intermittent omissions of allowed tools from `tools/list` in STDIO mode
  with `MCP_PERMISSIONS_FILE` set. 1.23.0 fixed this only without a
  permissions file. The fault only hid tools. It did not affect permission
  checks.
- **Behaviour change:** on an existing HTTP session, a `POST /mcp` with a
  `Content-Length` above 16 MiB now gets `413`. The 1 MiB limits are
  unchanged.
- Dependency upgrade: Spring Boot 4.2.1, Spring AI MCP 2.1.1 and ZXing 3.6.0,
  which draws the login QR codes.

## 1.23.0 - 2026-12-27

Adds per-account daily send limits and audit log rotation, both off by
default. Before upgrading:

- Check how many HTTP sessions share one identity. The defaults are 256 per
  identity and 4,096 overall. Sessions without an open GET stream expire
  after 30 idle minutes. On `404`, discard the expired ID and initialize again.
- Check proxy rules for `DELETE /mcp`. Session owners can now use it by default.
- Allow for per-chat rate limits on `schedule_message` and `reschedule_message`.
  Leave at least 20 seconds before `send_at`, plus time for any waits.
- Check `logoutOutcome` on `POST /auth/logout`. A `200` can mean a local
  cancellation. Handle `502` and `504` as unconfirmed logouts.
- If the server starts with only a configured `default` account, expect
  `409` with `configured_account_active` from `/auth/logout` and
  `/auth/credentials`. The `409` from `/auth/request-qr` now gives the same
  reason. To sign in, stop the server, run
  `telegram-mcp auth --account default` and restart.

Changes:

- **Behaviour change:** HTTP sessions now have a per-identity limit.
  At either limit, new sessions get `503`. Owners can free a slot and its
  subscriptions with `DELETE /mcp`. Adjust `MCP_MAX_SESSIONS`,
  `MCP_MAX_SESSIONS_PER_PRINCIPAL` and `MCP_SESSION_IDLE_TIMEOUT` as needed.
- Open GET streams keep sessions alive and receive a ping every 60 seconds
  by default (`MCP_KEEP_ALIVE_INTERVAL`). Late ping replies get `202`.
- **Behaviour change:** `POST /mcp` requests without a session ID get
  `413` above 1 MiB. An `initialize` without `protocolVersion` gets `400`.
- **Behaviour change:** scheduling and rescheduling each allow six calls
  per minute per external chat by default. For internal chats the limits are
  30 and 20 respectively. The server measures the 20 seconds from the later
  of its own clock and Telegram's time for the sending account, and checks
  again just before dispatch. A fast server clock can still cause a refusal.
  The server warns when the clocks differ by at least 5 seconds. If a wait
  leaves too little time, a schedule with an `idempotency_key` gets a
  `REJECTED` receipt. Saved receipts still replay.
- **Behaviour change:** chat IDs, usernames and phone numbers for the same
  chat share each tool's rate and duplicate checks. Concurrent calls can
  no longer slip past the limits.
- With anti-spam enabled, set `ANTI_SPAM_GLOBAL_DAILY_SEND_CAP` to limit
  outgoing messages across all chats per account and UTC day. The count
  survives restarts. Albums and forwards count each item.
- **Behaviour change:** interactive logout returns `loggedOut` with
  `completed` only after TDLib confirms logout and closes. Cancelling a
  pending login returns `idle` with `cancelledLocally`. On `logoutFailed`,
  revoke the session in Telegram under Settings > Devices.
- **Behaviour change:** interactive login and logout can no longer
  disconnect a startup-configured `default` account. The descriptor reports
  `interactiveAuth.supported: false` for that account.
- A slow Telegram history fetch no longer blocks `export_job` status, page
  reads, cancellation or deletion. A second resume of the same job can
  return `TELEGRAM_BUSY`. Check status before retrying.
- Set `MCP_AUDIT_MAX_FILE_SIZE_BYTES` to rotate `MCP_AUDIT_FILE` by size.
  `MCP_AUDIT_MAX_FILES` defaults to 10 archives. On Windows, set access
  on the directory so new files inherit it.
- Fix intermittent omissions from `tools/list` in STDIO mode without a
  permissions file. They can still occur with `MCP_PERMISSIONS_FILE` set.

## 1.22.0 - 2026-12-22

Adds Telegram text tools with previews and closes gaps found in a review of
approvals, configuration, logs and paging. Before upgrading:

- If you keep your own `application.yml` in the working directory, point
  `SPRING_CONFIG_ADDITIONAL_LOCATION` to it.
- With human approval enabled, expect prompts for every upload and for
  `create_group`.
- If `MCP_AUDIT_FILE` is relative, look for the file below the application data
  directory, or set an absolute path.

Changes:

- Add the Dictator STDIO preset, Telegram translation, summary and reply
  previews, per-session styles and capability reporting, bounded Rich Message
  reading, and local HTML widget validation. The full catalog has 134 tools.
  Remote text transformations require quota permission and write-enabled mode.
- `send_file` accepts `message_thread_id` for forum topics and `media_type: photo`
  for image attachments. The default remains a document.
- **Behaviour change:** the server reads only its packaged configuration.
  `application.yml` and `config/` in the working directory are ignored, because
  an MCP client starts the server inside whatever project is open. Set
  `SPRING_CONFIG_ADDITIONAL_LOCATION` to load your own file.
- **Behaviour change:** human approval now also covers `send_album`,
  `send_voice`, `send_sticker`, `edit_chat_photo`, `set_profile_photo` and
  `create_group` under the default `high-risk` scope. The prompt shows every
  argument or names the ones it withholds, and says when a value is cut.
- **Behaviour change:** a relative `MCP_AUDIT_FILE` resolves below the
  application data directory instead of the working directory. Records carry
  the calling client.
- `get_participants` honours `offset`; every page used to repeat the first one.
  `get_history` refills the first page of a chat TDLib has not loaded yet.
  `list_chats` applies its type and unread filters to the first 200 chats rather
  than to one page. `get_drafts` includes Rich Message drafts.
- Rich Messages return link, mention and date targets in `entities` and keep
  table cells in their columns. A translation of a partly loaded Rich Message is
  marked `incomplete`. An empty first style update no longer counts as loaded.
- Escape every invisible character, including tag characters and unusual
  variation selectors. Joiners inside emoji and in scripts that need them stay
  readable in previews, and spans keep pointing at the right text.
- Telegram quota and Premium refusals of the text tools have their own error
  codes, and a timed-out preview is no longer described as a possible write.
  An unconfigured server answers `AUTH_REQUIRED`, not `TELEGRAM_UNAVAILABLE`.
- `validate_widget` refuses a client without a permission grant. `list_accounts`
  is listed for clients whose grants cover only some chats or only quota tools.
- The text tools charge the anti-spam quota only after the chat check.
- If a signed inline button disappears just before the press, the error tells
  the client to list the buttons again.
- `wait_for_settled_messages` recognises mentions inside Rich Messages. File
  tools cannot read or overwrite the configured audit file.
- Percent-encoded request paths get 400 before authentication. Forwarded headers
  are ignored. File tools refuse Windows network and device paths before
  touching them. Refusals do not reveal the ID an identifier resolved to, and
  logs no longer contain queries, names, titles or file paths.
- A mistyped command, `auth` or `session` argument ends with a one-line error
  instead of starting the HTTP server or printing a stack trace. The login
  wizard listens on the port it prints. `session doctor` lists the default
  account next to named ones and says that it does not check the login with Telegram.
- Secret files accept a UTF-8 byte order mark and refuse UTF-16 with a clear
  message.
- `docker-compose.yml` passes every supported setting to the container, and
  Prometheus is published on 127.0.0.1 only. The release workflow pins the
  registry publisher by version and checksum.
- Dependency upgrade: tdlight=3.5.9+td.1.8.68 mcp-sdk=2.2.1. Spring Boot 4.2.0,
  Spring AI MCP 2.1.0, and MCP Java SDK 2.2.1 (tools-list filter race fix and
  dependency patches). The server stays on the legacy (2025-era) MCP server API;
  the new 2026-07-28 stateless API is not used. Kotlin remains on 2.4.21 until
  CodeQL ships 2.5.0 support.

## 1.21.0 - 2026-11-20

Adds a read-only wait for incoming message bursts and stronger account and chat
isolation. Before upgrading, check the [chat access rules](docs/PERMISSIONS.md)
and update inline-button clients to use signed tokens. If you use expected-account
verification, review the [artifact ownership migration](docs/SESSION_MAINTENANCE.md#bind-or-migrate-local-mcp-artifacts).

- **Media access checks.** Downloads refuse protected or self-destructing
  messages and return a path only after TDLib confirms a complete download.
  Generic file operations also exclude internal MCP stores and daemon state.
- **Verified ownership of local MCP artifacts.** Expected-account verification
  also binds the change journal, export jobs and send receipts to the user's
  live Telegram ID and network. Existing artifacts require an explicit owner
  assertion. The migration preserves cursors, job IDs and send idempotency keys.
- **Windows session backups.** `session clear` briefly retries publication of
  a complete backup after an access denial. Persistent errors preserve the
  staged session or restore it to its original path.
- **Operator chat deny-list.** `TELEGRAM_BLOCKED_CHAT_IDS` takes precedence
  over allow-lists, client grants, and sensitive-chat opt-ins. The policy also
  applies to existing exports, saved event cursors, and resource notifications.
  Replacing a folder under a restricted chat scope checks its existing and
  proposed membership.
- **`wait_for_settled_messages`: a debounced wait for incoming bursts.** It
  returns once new incoming messages have arrived and the watched chats have
  been quiet for `settle_seconds` (default 5), with per-message `addressed` and
  `addressedBy` (`private_chat`, `mention`, `reply`) and an optional
  `addressed_only` filter. It uses the change-journal cursor, keeps no
  server-side state, declares `settled` only after a complete fresh scan, never
  splits a burst on timeout, bounds message lookups by the wait's budget, skips
  messages of a chat whose lookup fails (counted in `skippedReasons`) instead of
  failing the call, and reports explicit
  `gap` and `reset` statuses with `gapReasons` so the caller knows to catch up
  from history. Read-only, available in every profile, and subject to chat
  scopes, the sensitive-chat block, tool deadlines and cancellation. The
  journal file format is unchanged; marker causes are tracked in memory.
- **`prefix*` patterns in `MCP_TOOL_ALLOW` and `MCP_TOOL_DENY`.** An entry may
  end in a single `*` to match every tool with that prefix (`get_*`). Deny always
  wins over allow. A bare `*` in the allow list keeps every profile tool and is
  logged; a bare `*` in the deny list and any other `*` placement fail startup.
  Every entry that matches no registered tool is logged as a warning. Unknown
  exact names still fail startup, and so does a deny pattern that matches
  nothing, since a typo there would leave tools visible; an allow pattern that
  matches nothing only warns.
- **The expected-account check fits the auth ready-timeout.** The first GetMe
  waits up to 15 seconds (was 30) and each retry up to 5, and the whole check is
  bounded by `TDLIB_AUTH_READY_TIMEOUT` minus a margin (40 seconds by default).
  Retries that cannot fit are skipped, including a retry that a busy executor
  starts too late, and each skip is logged. A tool call waiting for the session
  shares the check's deadline: it gets the verdict even if it started mid-login,
  or, if its own tool-call deadline comes first, a clear "expected-account check
  has not finished" error. Nothing is passed through unverified.
- **The permission editor supports `allow_sensitive_chats`.** It used to reject
  files containing the field; it now imports, edits and exports it.
- **Sensitive chats are blocked by default.** Telegram's service chat `777000`
  (login codes and new-session alerts), Telegram Gateway's chat `489000`
  (third-party verification codes), `@BotFather` (bot tokens) and
  `@SpamBot` are refused by chat tools and resources and left out of multi-chat
  results (`list_chats`, `search_global`, unread digests, `changes_since`,
  `wait_for_changes`, resource lists and exports), even with an empty
  `TELEGRAM_ALLOWED_CHAT_IDS` or a `chat_ids: null` grant. Lift the block by
  naming the chat ID in `TELEGRAM_ALLOWED_CHAT_IDS` or a grant's `chat_ids`,
  with `"allow_sensitive_chats": true` on a permission grant, or globally with
  `TELEGRAM_ALLOW_SENSITIVE_CHATS=true`. Existing export jobs for those chats
  stop resuming until one of these is set. When grants are combined, each
  grant's sensitive-chat opt-in stays within its own chat scope.
- **Optional expected-account guard.** Set `TDLIB_EXPECTED_USER_ID` and/or
  `TDLIB_EXPECTED_PHONE_NUMBER` (named accounts:
  `TELEGRAM_ACCOUNTS_<LABEL>_AUTH_EXPECTED_USER_ID` / `_PHONE_NUMBER`). Once
  TDLib is ready the server checks who is signed in; a different account, or no
  answer after three retries, is refused and tool calls fail with an
  explanation. A mismatch on an account started from configuration also exits
  with code 3; on the login-wizard path the server stays up with the wizard in
  its error state. The change journal records nothing for the session until the
  check accepts it, then adds a gap marker. `session doctor` shows the last result as
  `account_check=`, with phone numbers masked. Keep the check enabled for every
  account label with a saved artifact ownership record.
- **Signed inline-button tokens.** `list_inline_buttons` returns a `token` per
  button, an HMAC over the account, chat, message, the message's `edit_date`
  and the button's position, type, text, URL and callback data.
  `press_inline_button` takes it as `button_token`, re-reads the keyboard and
  refuses without pressing if anything changed, so a bot cannot swap what a
  button does between listing and pressing. Tokens use a per-process key and
  expire on restart. When human approval applies, its prompt shows the resolved
  chat, message and button. The server rechecks the keyboard after approval.
  Older clients can temporarily enable deprecated `button_index` and `button_text`
  selectors with `MCP_ALLOW_LEGACY_INLINE_BUTTON_SELECTORS=true`. Their responses
  carry a warning in the nullable `warning` field.

## 1.20.0 - 2026-11-09

Adds MCP cancellation over Streamable HTTP and STDIO, and strengthens TDLib
session recovery and send reliability. Before upgrading, review the
[session path and backup changes](docs/RELEASE_READINESS_1.20.0.md#upgrade-notes).

- Include TDLight, OpenSSL, and zlib license and attribution files with the JAR,
  app-image archives, and container images. The notice index maps the bundled
  versions to source revisions and documents replacing the TDLight library.
- Optional numeric query arguments such as `limit` and `from_message_id` use
  the same default for JSON `null` and omission. Required integers and supplied
  mutation arguments remain strict.
- Windows session checks respect ACE order for each principal and permission;
  a later DENY cannot erase an earlier ALLOW. Dangerous replace rights for
  BUILTIN\Users are rejected too. This conservative check does not simulate
  overlapping Windows group memberships.
- `session clear` publishes a complete, owner-only backup before deletion,
  rechecks the staged lock before copying, and reports failed restoration with
  its recovery path. Session storage junctions are refused, and file tools
  cannot read or overwrite the backup tree. Pass `--no-backup` to skip the new
  copy. By default the command keeps unencrypted session credentials in the
  private backup tree until the operator removes them.
- Serialize native factory acquisition and actual close across configured and
  interactive account owners on a protected lifecycle worker. Caller interrupts
  cannot detach native teardown; an ambiguous close failure blocks new factories
  until restart. Cold JNI setup has its own native-test deadline.

- Split TDLib calls into read, message, and admin adapters behind
  `TelegramClientService`. Flood control, deadlines, the breaker, and the
  bulkhead stay in one `TdLibRequestExecutor`.

- STDIO `notifications/cancelled` stops the same local waits as Streamable HTTP.
  The tool thread is bound to the JSON-RPC id, including on the SDK elastic
  scheduler. Auth-ready, change-journal, and human-approval waits stop on that
  signal. Login, the journal, and an elicitation already in flight are not
  cancelled. A send already handed to TDLib stays UNKNOWN.
- Bound outstanding SDK elicitation requests to eight, retaining capacity until
  each prompt actually completes even when its local caller cancels. Journal
  readers can cancel while a writer or another process holds the store lock;
  already-started disk writes continue.

- Review fixes: cancellation is authenticated and session-owned before the
  notification is accepted; early cancellation and research workers share the
  same signal. Local stops neither open the Telegram breaker nor create a flood
  gate, and cancellation before dispatch prevents the request from being sent.
- Preserve definite batch delivery observed before session close, with the
  existing bounded TTL, so an unresolved earlier item cannot hide a later success.
- Keyed upload replay uses the original canonical source path and staged content
  digest. Snapshot filenames are preserved, active copies have leases, expiry is
  checked on each upload, and shared storage accounting is serialized.

- Uploads are copied from an opened file before TDLib reads them. Replacing
  the caller's path during the send does not change those bytes. The copy is
  deleted after a definite result and kept for 24 hours when the send outcome
  is UNKNOWN. Snapshot storage is capped at four times the configured maximum
  file size.
- Session directories now reject a POSIX ancestor that is group- or
  world-writable without the sticky bit. Windows ancestor replace rights are
  logged. Send receipts in status SENT, SCHEDULED, or UNKNOWN cannot be
  deleted. Existing installations with a group-writable data path should follow
  the [upgrade check](docs/SESSION_SECURITY_AND_RETENTION.md#upgrade-check-for-existing-installations).
- TDLib `3.5.9+td.1.8.68` and MCP Java SDK `2.1.0` are pinned by
  `DependencyUpgradeGateTest`. A bump has to change that test and add an
  Unreleased line `Dependency upgrade: tdlight=<version> mcp-sdk=<version>`.

- Streamable HTTP `notifications/cancelled` stops the local TDLib wait and
  releases the caller's concurrency permit. A send already handed to TDLib
  stays UNKNOWN. The TDLib future is not cancelled, and an HTTP disconnect is
  not treated as cancellation.

- Add an offline native lifecycle check for Linux x64, Linux ARM64, Windows,
  and macOS ARM64. It loads the packaged JNI runtime, keeps two clients
  independent across close, accepts a repeated close, restarts after the
  common receiver is released, and starts again after a failed client.

- Closing a TDLib session releases every local send waiter and late observer
  as UNKNOWN. The release does not record a flood gate, does not open the
  circuit breaker, and does not authorize another send.

- Reject a null inside folder and privacy lists, poll options, and search or
  export query lists. A top-level argument set to null reaches the tools as an
  omitted one and means the documented default: `delete_profile_photo` with
  `photo_id: null` deletes the current photo.

- Extract one account-scoped TDLib request executor shared by all capabilities.
  Flood/rate control, deadlines, send observation, breaker and bulkhead ownership
  remain in one place; the public client interface and constructor are retained.

- Handle expired and disconnected asynchronous HTTP responses without writing
  ProblemDetail JSON into an already committed SSE stream. Uncommitted async
  timeouts end with 503; ordinary REST errors retain their response contract.

- Parse integer tool arguments through one exact conversion layer. IDs, counts,
  durations and numeric timestamps reject fractions, overflow and malformed
  optional values instead of truncating or falling back to another operation.
  Participant/message batches reject any invalid element as a whole. In
  particular, invalid `photo_id` cannot become deletion of the current photo.
  Input schemas now advertise `integer`; geographic coordinates retain `number`.

- Restrict the authentication/setup HTTP API to direct loopback requests,
  including when an MCP API key or OAuth token is supplied. Reject ambiguous
  API-key identities/credentials and group-writable POSIX secret-file parents
  without the sticky bit. Remote deployments must perform authentication locally.
- Make interactive authentication generation-scoped: logout and shutdown discard
  in-flight builds, stale callbacks cannot overwrite a newer login, early READY
  updates are published after build, and failed builds close their factories.
- Preserve operational errors during entity resolution, scope cache hits to the
  selected account, share username cache entries across casing, and reject
  fractional/overflowing numeric chat identifiers instead of changing their value.
- Propagate chat-loading errors other than TDLib's end-of-list 404; a flood wait
  or server failure no longer appears as a successful partial chat inventory.
- Persist late delivery receipts on a bounded background worker so disk I/O
  cannot stall TDLib's response thread. A full/failed queue leaves unresolved
  sends `UNKNOWN` and never triggers a resend.
- Roll back already-started account clients when another account fails startup;
  keep concurrent send waiters independent when one times out and retain the
  final outcome for multiple late consumers.

## 1.19.1 - 2026-11-02

Patch release for orderly termination during startup. The tool inventory and
configuration schema are unchanged from 1.19.0; no migration is required.

- A termination signal that lands while the server is still starting now ends
  in an orderly shutdown instead of `IllegalStateException: Shutdown in
  progress` and "Application run failed" from Spring Boot. The server's own
  signal hook is now the only JVM shutdown hook: Spring's context and logging
  hooks, which Spring registered part-way through startup, are off for
  `serve` and the default entrypoint. The exit was already bounded and clean;
  the error and stack trace were not.
- The STDIO smoke sends the startup signal at six delays from 0.5 s to 2 s
  instead of once at 1.5 s, and fails on "Application run failed" as well as
  "Shutdown in progress".
- Bundle Telegram Inbox Assistant 0.1.3, with optional resources/subscriptions
  and HTTP 413 guidance. The skill remains read-only and retains minimum
  server compatibility at 1.17.2.
- Add a real terminal recording and a reviewed architecture diagram to the
  README, plus publication and marketplace documentation.

## 1.19.0 - 2026-11-02

This release adds ten tools (116 to 126), opt-in MCP resources with
subscriptions, and a round of security hardening. Callers should review the
behaviour changes below: configured destructive tools now add to the
defaults, high-risk writes need approval by default, and the loopback
approval link is no longer printed to agent-visible stderr.

- **Behaviour change:** `server-mode.confirmation.destructive-tools` now adds to the built-in
  destructive set instead of replacing it, so listing one extra tool can no
  longer drop `delete_message` or `leave_chat` from confirmation. A configured
  name that is not a write tool fails startup. Configured destructive tools
  advertise `destructiveHint` and a `confirmed` argument.
- **Behaviour change:** high-risk writes (`forward_message`, `send_file`,
  `promote_admin`, `demote_admin`, `set_privacy_settings`, `invite_to_group`,
  `update_profile`, `configure_chat_folder`, `unban_user`, `unblock_user`,
  `press_inline_button`, plus `server-mode.confirmation.high-risk-tools`) need
  human approval when `MCP_DESTRUCTIVE_APPROVAL` is on, like destructive tools.
  `MCP_APPROVAL_SCOPE=destructive` restores the 1.18.1 behaviour;
  `all-writes` gates every write.
- **Behaviour change:** the loopback approval link is no longer written to
  stderr, which MCP hosts often show to the agent. The server opens it in the
  browser instead; set `MCP_APPROVAL_LINK_ON_STDERR=true` (or run in a
  terminal) to print it. If neither is possible the operation is refused
  instead of waiting for a link nobody sees. "Terminal" means stderr itself
  (`isatty(2)` on POSIX, `GetConsoleMode` on Windows), so `2> file` from a
  terminal does not print the link; if this cannot be determined, the link is
  not printed.
- `create_group` titles and `set_bot_commands` descriptions go through the
  input filter (`MCP_GUARDRAILS_BLOCKEDPATTERNS`,
  `MCP_GUARDRAILS_MAXTOOLINPUTLENGTH`) like other outgoing text.
- The loopback approval page accepts a decision only as a same-origin form
  POST carrying the page's form token; forged requests get 403 and leave the
  approval pending.
- On Windows, secret, overrides and permissions files are checked by SID, so
  shared-write grants are caught on non-English Windows too, and a parent
  folder that lets broad groups replace the file is rejected. On POSIX, a
  parent directory writable by others without the sticky bit is rejected.
- `MCP_PERMISSIONS_FILE` must be a regular file (not a symlink) that other
  local users cannot write, like the anti-spam overrides file.
- Fix the `safe-draft-reply` recipe, which enabled writes without
  `MCP_DESTRUCTIVE_APPROVAL` and so failed the 1.18.1 startup check. A test now
  runs every recipe env block through the startup guards.
- `docker-compose.yml` allows its own `telegram-mcp` Host by default and passes
  through the approval settings; the Inspector instructions are corrected.
  `docs/OAUTH.md` and `docs/DEPLOYMENT_MODES.md` explain `MCP_ALLOWED_HOSTS`
  and `MCP_ALLOWED_ORIGINS` for reverse-proxy deployments upgrading from 1.18.0.
  The first rejection of each Host or Origin value is logged with the setting
  to change.
- Unknown paths such as `/mcp/` return 404 instead of 500, and a missing or
  wrong API key returns 401 with `WWW-Authenticate: Bearer realm="telegram-mcp"`
  instead of a 403 from the error page.
- `server-mode.read-only` defaults to `true` in code as well as in
  `application.yml`, so a configuration that drops the property stays
  read-only.
- CI runs the ACL and secret-file unit tests on Windows.
- Tests no longer pick up `TDLIB_*` or `TELEGRAM_*` variables from the
  developer's environment.

- Add ten tools, bringing the catalog from 116 to 126:
  - `send_album` sends 2-10 local files as one grouped album. Photos and
    videos can be mixed; documents and audio files form their own albums.
  - `send_location`, `send_venue` and `send_contact` send map points, places
    and contact cards. Like `send_album`, they accept `idempotency_key`.
  - `send_chat_action` shows a short-lived status such as typing.
  - `list_join_requests` and `process_join_request` list and approve or
    decline pending requests to join a chat, one user at a time.
  - `unpin_all_messages` and `delete_messages_by_sender` are destructive and
    need confirmation.
  - `get_chat_statistics` returns summary statistics for a supergroup or
    channel. Graphs are not included.
- If an album send fails part-way, `send_album` reports the outcome as
  unknown instead of retrying, so the album is never sent twice. Check the
  chat, or call `get_send_operation` when you set an `idempotency_key`, before
  sending again.
- The new send tools apply the same input filter as `send_message` and
  `send_file` (`MCP_GUARDRAILS_BLOCKEDPATTERNS` and
  `MCP_GUARDRAILS_MAXTOOLINPUTLENGTH`) to every outgoing text field:
  album captions, venue title, address and provider
  fields, and contact phone, names and vCard. `list_join_requests` filters its
  `query` and `invite_link` like the other search tools.

- Add opt-in MCP resources (`MCP_RESOURCES_ENABLED`, default `false`):
  `telegram://{account}/chats`, `telegram://{account}/chat/{chatId}` and
  `telegram://{account}/chat/{chatId}/message/{messageId}`. A read runs the
  backing `list_chats`, `conversation_bundle` or `get_messages` handler, so
  profiles, read-only mode, key account scopes, permission grants and chat
  allow-lists all apply. Denied, hidden and malformed URIs return the same
  `-32002 Resource not found`. Contents are JSON marked as untrusted.
- Add resource subscriptions (`MCP_RESOURCE_SUBSCRIPTIONS`, default `true`
  when resources are enabled). HTTP subscriptions are authorized before the
  SDK records them, capped per session (`MCP_RESOURCE_MAX_SUBSCRIPTIONS`,
  default 50) and re-authorized with the subscriber's identity before every
  notification; a refreshed token on any later request from the same
  principal replaces that identity. New, edited, changed and deleted messages and journal coverage
  gaps send `notifications/resources/updated`, coalesced per URI
  (`MCP_RESOURCE_DEBOUNCE`, default `1s`). A `chats` subscriber is notified
  only for changes in chats its `list_chats` view includes. While
  subscriptions are active, `/mcp` POST bodies over 1 MiB (declared or
  chunked) are refused with HTTP 413. See `docs/RESOURCES.md`.
- Update Spring Boot from 4.1.1 to 4.1.2, Spring AI MCP from 2.0.1 to 2.0.2,
  and pinned GitHub Actions `gradle/actions/setup-gradle` 6.4.1 and
  `docker/login-action` 4.7.0 (#45, #46).

## 1.18.1 - 2026-11-01

- **Behaviour change:** `MCP_READ_ONLY=false` with `MCP_DESTRUCTIVE_APPROVAL=off`
  refuses to start. Destructive confirmation via `"confirmed": true` is an
  argument the model can set. Set `auto`, `elicitation`, or `loopback`, or
  opt in with `MCP_ALLOW_MODEL_CONFIRMED_WRITES=true`. Generated client config
  already sets approval when writes are enabled.
- Reject a present, non-loopback `Origin` on `/mcp` with HTTP 403 unless it is
  listed in `MCP_ALLOWED_ORIGINS`. Requests without `Origin` stay allowed.
- Cap in-flight tool calls per client with `MCP_MAX_CONCURRENT_CALLS_PER_CLIENT`
  (default 8). The account bulkhead is unchanged.
- Clamp runtime anti-spam overrides to a default ceiling, refuse a shared-write
  or corrupt overrides file at startup, and reject secret files that Everyone
  or Authenticated Users can write on Windows.
- Warn when a TDLib session directory is created, record that TDLib is not
  encrypting it, and restrict the directory to the owner on POSIX. Warn when
  HTTP is bound off loopback in API-key mode.
- Stop publishing the Actuator environment contributor and full git metadata
  on unauthenticated `/actuator/info`.
- Declare Gradle plugin versions in `settings.gradle.kts` so IntelliJ can
  resolve `org.jetbrains.kotlin.gradle.dsl.JvmTarget`. Reload the Gradle project
  after updating.
- **Behaviour change:** a present non-loopback `Host` on `/mcp` is HTTP 403
  unless it is listed in `MCP_ALLOWED_HOSTS`. A missing Host stays allowed.
  `Mcp-Session-Id` is bound to its authenticated owner when issued at initialize;
  another client's DELETE cannot remove ownership.
- `TELEGRAM_MUTATION_CHAT_IDS` narrows targets of chat-scoped write tools.
  Empty keeps the read allow-list. File operations cannot read or write a
  path that overlaps a TDLib session directory.
- Advertise the five recipe prompts. A prompt does not grant tools. A tool
  call with `_meta.progressToken` reports start and finish progress.
- When `MCP_PERMISSIONS_FILE` is set, the SDK filters `tools/list` and manifest
  entries by grants and accessible accounts, including asynchronous SSE and
  STDIO's `stdio` identity. HTTP authentication is propagated to SDK workers
  so execution, account scopes and client concurrency use the verified caller.
- Fill missing dimensions of partial anti-spam ceilings; prevent runtime
  overrides from redirecting counters or disabling deduplication. Reject empty
  policy files and Windows shared-write ALLOW entries, including BUILTIN Users.
- Apply POSIX TDLib directory protection during auth wizard login as well as
  startup. Warn about API-key HTTP exposure even when server.address is unset.
- Isolate conformance daemon cleanup from operator state and stream SSE without
  buffering; bound canary archive extraction. Update Inbox Assistant to 0.1.2
  locally with accurate error and pagination guidance.
- If `Mcp-Method` or `Mcp-Name` is present on `POST /mcp`, it must match the
  JSON-RPC body. Missing headers stay valid for current clients.
- Docker client config mounts the API hash file read-only instead of putting
  a hash placeholder in the environment. The auth wizard sends
  `Referrer-Policy: no-referrer` and a CSP nonce that is not the login nonce.

## 1.18.0 - 2026-10-26

This release adds event waiting and richer message context, updates TDLib, and
makes Telegram errors and retry decisions explicit. The tool surface grows from
115 to 116 tools. Callers should account for the behaviour changes below,
especially strict formatting validation and the new Telegram error codes.

- Add `wait_for_changes`: bounded long polling of the durable change journal,
  with account isolation, optional authorized chat filter, resumable cursors,
  explicit coverage gaps and normal timeout responses. Reader, inbox,
  community-admin and research profiles expose it, including in read-only mode.
- Preserve outgoing status, edit time, album ID, forward origin and quoted-reply
  context in full message results. Add readable summaries for checklists, dice,
  venues, stories, paid media and common service messages; retain a content kind
  for unsupported message types. Hidden forward senders remain name-only.
- **Behaviour change:** invalid HTML/Markdown formatting fails before a text
  send, reply, edit or scheduled send instead of silently posting raw markup.
  Invalid markup before any write leaves a keyed send `REJECTED`, rather than
  an ambiguous `UNKNOWN` receipt. Parser timeouts and flood waits retain their
  structured errors.
- Fix retry safety across multi-step tool calls: a Telegram flood, local flood
  gate or transient read failure after an earlier write no longer advertises an
  unchanged retry. Such flood failures omit REST retry headers and keep keyed
  receipts `UNKNOWN` rather than allowing another execution.
- Reconcile available final states of every dispatched forward after the first
  failure, including later successful deliveries. A first-item flood cannot make
  other delivered or in-flight messages retryable; only an entirely rejected
  batch can return a plain retryable flood error.
- Propagate the original tool-call deadline and write history into public-search
  coroutine workers, and cap their fanout timeout by the remaining call budget.
- Update TDLib from 1.8.65 to 1.8.68 (tdlight-java 3.5.3+td.1.8.65 to
  3.5.9+td.1.8.68). The tdlight-natives version now comes from the tdlight BOM
  instead of a separate pin. Adapt to the 1.8.68 TL schema: `BotCommand`
  `is_ephemeral`, `InputVoiceNote`, `InputSticker` and the new
  `can_send_welcome_messages` administrator right.
- **Behaviour change:** `set_admin_rights` accepts `can_send_welcome_messages`.
  Because the tool replaces the complete rights set, omitting it revokes the
  right, as for every other flag. `get_admins` and `get_participants` entries
  now include `administrator_rights` for administrators so callers can read
  and preserve current rights.
- Classify Telegram API errors instead of reporting them as `INTERNAL_ERROR`,
  using the TDLib code plus explicit tables of real TDLib and Telegram error
  strings (see [docs/TOOL_ERRORS.md](docs/TOOL_ERRORS.md)). Asynchronous send
  failures (`updateMessageSendFailed`) are classified the same way.
- **Behaviour change:** Telegram flood control (420/429, `FLOOD_WAIT_N`,
  `FLOOD_PREMIUM_WAIT_N`, `SLOWMODE_WAIT_N`, `2FA_CONFIRM_WAIT_N`,
  `TAKEOUT_INIT_DELAY_N`, `Too Many Requests: retry after N`) uses the new
  retryable code `TELEGRAM_FLOOD_WAIT` with `retry_after_seconds`.
  `RATE_LIMITED` keeps its existing meaning (this server's anti-spam guard) and
  stays `retryable=false`.
- **Behaviour change:** after a flood wait, calls in the same scope fail fast
  with `TELEGRAM_FLOOD_WAIT` and the remaining seconds, without reaching
  Telegram, until the delay elapses. Scopes are per account: all message
  sends to a chat (send, album, forward, resend, inline and bot-start sends)
  share one per-chat scope; account-wide writes (joins, invite-link joins,
  adding members, creating groups, adding/importing contacts) are keyed by
  method only; `DownloadFile` by file ID; other writes by TDLib method +
  target chat (method without a chat); reads by method. A write's flood never
  blocks reads. Best-effort title/sender lookups skip the gate and, when they
  fail, are logged and counted (`telegram.lookup.degraded`). The gate is checked before the
  rate-limiter permit, so gated calls do not consume it. A reported delay of 0
  is treated as 1 second. The gate is in memory.
- **Behaviour change:** every tool call has an overall deadline
  (`tdlib.requests.tool-deadline`, `TDLIB_TOOL_DEADLINE`, default 50 seconds,
  below the ~60 second limit of common MCP clients). Every Telegram wait in
  the call (rate-limiter permit, each TDLib request, final message state,
  lookups, the authentication wait, speech-recognition polling) is capped by
  the time left; operator approval waits are excluded. The TDLib request
  timeout (40 s, previously 30 s), the final-message timeout (40 s) and the
  new `DownloadFile` timeout (45 s) are configurable (`TDLIB_REQUEST_TIMEOUT`,
  `TDLIB_MESSAGE_SEND_TIMEOUT`, `TDLIB_DOWNLOAD_TIMEOUT`; in a tool call the
  download wait is also capped by the deadline). The circuit breaker's
  slow-call threshold is raised from 10 to 60 seconds, above every TDLib wait
  and the tool deadline, which effectively disables slow-call detection: a
  slow success is a TDLib-held flood wait, not a health failure.
- **Behaviour change:** when a wait ends without an answer, a send returns
  `SEND_OUTCOME_UNKNOWN` (keyed sends: check `get_send_operation`) and any
  other request returns the new code `TELEGRAM_TIMEOUT`, retryable only when
  no write of the call was sent. A request that was sent and timed out gates
  its scope for `tdlib.requests.local-timeout-gate` (10 s), because TDLib may
  still be waiting out flood control for it. Deadline-bound and `DownloadFile`
  timeouts do not count toward the circuit breaker.
- **Behaviour change:** startup fails when `tdlib.requests.tool-deadline` is
  not longer than `tdlib.requests.timeout` and
  `tdlib.requests.message-send-timeout`; the error names the settings and
  their values.
- **Behaviour change:** each account has a fail-fast bulkhead
  (`tdlib.requests.max-concurrent-calls`, `TDLIB_MAX_CONCURRENT_CALLS`,
  default 25). Extra concurrent calls return the new code `TELEGRAM_BUSY`
  (`retry_after_seconds=1` when retryable, null otherwise) without reaching Telegram, so one account's
  backlog cannot take every server thread. A send holds its permit through
  the wait for the message's final state. REST maps `TELEGRAM_TIMEOUT` to
  504 and `TELEGRAM_BUSY` to 503, with a `Retry-After` equal to the MCP
  `retry_after_seconds` when retryable. A sent read that timed out advertises
  the remaining time of its scope's local gate instead of 1 s.
- **Behaviour change:** `PEER_FLOOD` (spam restriction) maps to
  `PERMISSION_DENIED`, is not retryable and does not set the flood gate.
- **Behaviour change:** a multi-message forward that hits flood control, a
  local timeout, an unknown send outcome or the tool deadline after a
  partial delivery fails with the new code
  `TELEGRAM_FLOOD_WAIT_PARTIAL_DELIVERY` (`retryable=false`) with structured
  `delivered_message_ids`, `unconfirmed_message_ids` and
  `not_forwardable_message_ids` (messages TDLib could not forward at all,
  which must not be retried). `retry_after_seconds` is the flood wait, or
  the remaining local send gate of the chat when no final state arrived.
- Read-only (retryable) requests are an explicit allowlist of TDLib functions;
  `recognizeSpeech` and `getCallbackQueryAnswer` are treated as writes.
- **Behaviour change:** 4xx permission messages (`Can't access the chat`,
  `Not enough rights…`, `Have no access to the chat`, `Have no write access to
  the chat`, `Have no access to the user`, `Chat is not accessible`,
  `User is inaccessible`, `CHAT_ADMIN_REQUIRED`, `CHAT_SEND_*_FORBIDDEN`, …)
  map to `PERMISSION_DENIED`, checked before not-found. `Invalid user
  identifier` maps to `ENTITY_NOT_FOUND`. 403 maps to
  `PERMISSION_DENIED`, 401 to `AUTH_REQUIRED`.
- **Behaviour change:** `ENTITY_NOT_FOUND` is used only for 404 and an explicit
  table of not-found messages. `File not found` and `Chat list not found` are
  `INVALID_INPUT`. Other 4xx map to `INVALID_INPUT`.
- **Behaviour change:** 5xx errors are no longer retryable as a class. Only
  allow-listed transient failures (502, 503, `WORKER_BUSY…`, `Timeout expired`)
  of read-only requests are retryable `TELEGRAM_UNAVAILABLE`; the same failures
  of writes are `TELEGRAM_UNAVAILABLE` with `retryable=false`. Fixed 500
  outcomes (`Topic not found`, `Sticker set not found`, `Unknown parse mode`, …)
  map to `ENTITY_NOT_FOUND` or `INVALID_INPUT`, and other 5xx (for example
  `Receive invalid response`, which may follow a successful write) map to
  `TELEGRAM_API_ERROR` with `retryable=false`.
- **Behaviour change:** cancelled or aborted requests (`Canceled…`,
  `406 Request canceled`, `500 Request aborted`) map to the new code
  `TELEGRAM_REQUEST_CANCELLED` (`retryable=false`).
- **Behaviour change:** a single-message keyed send rejected by flood control or
  the flood gate, or (when retryable) by a full bulkhead or by a deadline that
  ran out before the request was sent is recorded as the new receipt status `REJECTED`; retrying the
  same key with the same parameters sends it. Batches stay `UNKNOWN`.
- **Behaviour change:** `set_admin_rights` rejects unknown keys in `rights`
  with `INVALID_INPUT` instead of ignoring them, and its input schema declares
  `additionalProperties: false`.
- **Behaviour change:** REST endpoints map Telegram errors by kind: flood wait
  429 with `Retry-After`, permission 403, not-found 404, other caller errors
  400, auth/cancelled/transient 503, other server errors 502 (previously all
  502). 4xx are logged at warn without a stack trace.
- The Telegram circuit breaker counts only Telegram health failures (non-fixed
  5xx and timeouts). Caller errors, invalid tool input, flood waits, flood-gate
  rejections and cancellations are ignored and are not recorded as slow calls.
  Per-account breakers are created through the circuit breaker registry.
  While TDLib reports the account connected, a full request timeout counts
  only when timeouts come from several flood-gate scopes
  (`TDLIB_BREAKER_TIMEOUT_SCOPES`, 3) or TDLib answered nothing for
  `TDLIB_BREAKER_NO_ANSWER_WINDOW` (180 s), so one flood-waited chat cannot
  open it. Every live client service, including the one the auth wizard
  hot-swaps in after login, is built by one shared factory and gets this rule.
- Build: the TDLight Maven repository serves only `it.tdlight` (Gradle
  `exclusiveContent`), and `it.tdlight` artifacts are checksum-pinned in
  `gradle/verification-metadata.xml` (SHA-256). `verifyNativeRuntimeCoverage`
  prints the resolved `tdlight-natives` version.
- Update the MCP Java SDK from 2.0.1 to 2.1.0, the Gradle wrapper from 9.8.1
  to 9.8.2, and pinned GitHub Actions, including setup-java 6.1.0 and
  CodeQL 4.39.1 (#39, #40, #41).

## 1.17.3 - 2026-10-17

- Make `session clear` refuse a live TDLib session: probe every existing lock
  candidate (`td.binlog` first, then `td.sqlite`) instead of only the first, and
  report the session as unavailable when a probe fails (including Windows
  exclusive-sharing handles). Stage the clear behind an atomic move
  to a sibling directory, re-check the lock there and move it back if it became
  held; delete nothing if the move fails. Failed restores preserve any new
  canonical path and report the staged data location. Doctor lists leftover
  staging paths, and clear refuses retries until manual recovery (#27).
- Update Kotlin (JVM and Spring plugins) from 2.4.0 to 2.4.21, Caffeine from
  3.2.4 to 3.3.1 and the Gradle wrapper from 9.7.1 to 9.8.1.
- Update pinned GitHub Actions used by CI, Security and release workflows,
  including setup-java 6.0.1, setup-gradle 6.4.0, docker/build-push-action 7.4.0
  and CodeQL 4.38.3.

## 1.17.2 - 2026-10-15

- Run the Windows shared daemon through an on-demand Task Scheduler task owned
  by the current interactive user, independently of the invoking agent's Job
  Objects. Use Limited run level, no password/elevation/startup trigger, consume
  an owner-only environment bootstrap and unregister after daemon exit. Fail
  clearly if task registration is unavailable, with no attached fallback.
- Test ordinary and restrictive launcher Job Object closure with isolated offline
  data in Windows CI and against the extracted Windows runtime package.
- Synchronize ChangeJournal tests with their background writers, control queue
  overflow deterministically, and close writer threads after each test. Retain
  JVM failure reports in CI for future diagnosis.
- Clarify bridge connection failures with daemon-status guidance and safe HTTP
  status diagnostics. Update the companion skill to 0.1.1, requiring server 1.17.2.

## 1.17.1 - 2026-10-15

- Retain the bundled Java child-process launchers in runtime images so
  `daemon start` works without a system JDK. Verify managed daemon start,
  concurrent connections, stop and restart from the extracted release archive.
- Add the free Telegram Inbox Assistant companion skill, read-only client
  templates, local setup guide and reproducible Agensi ZIP packaging.
- Omit optional content annotation priority to avoid `Unexpected response type`
  in affected Codex MCP clients; preserve audience and untrusted-content metadata.
- Generate connector routing hints from the available tool surface, avoiding
  recommendations to use hidden write/download tools in read-only profiles.
- Ship an optional Claude Desktop STDIO-to-HTTP tools bridge with key-file
  authentication, bounded requests and no automatic replay after transport loss.
  Python and its pinned MCP SDK are optional dependencies of the bridge only.
- Gate CI and releases on independent Python SDK success/error/schema checks
  over STDIO, HTTP and the bridge, plus a deterministic Unicode/large-ID/partial
  response corpus and fatal-transport/no-retry checks without Telegram credentials.

## 1.17.0 - 2026-09-29

This release makes the server safer to leave running for an agent: sends can be
recovered without duplicates, results say when they are incomplete, errors are
machine-readable, and access can be granted per client, account, action and
chat. The tool surface grows from 110 to 115 tools.

### Added

- Recoverable sends. `send_message`, `reply_to_message`, `send_file`,
  `send_voice`, `send_sticker`, `forward_message` and `schedule_message` accept
  an optional `idempotency_key`. The key is reserved on disk before Telegram is
  called and the final receipt is stored after it; repeating the key with the
  same parameters returns the stored receipt instead of sending again, and
  reusing it with different parameters is rejected. The new `get_send_operation`
  reads a receipt. A send whose outcome was never observed stays `UNKNOWN` and is
  never resent automatically; a delivery confirmation that arrives after the
  call timed out is reconciled into the receipt. Receipts hold IDs, not message
  text. Calls without a key keep their previous response. See
  `docs/SEND_IDEMPOTENCY.md`.
- Per-client permissions. `MCP_PERMISSIONS_FILE` points to a reviewed JSON file
  that grants each client identity `read`, `download`, `mutate`, `quota` or
  `policy` actions on named accounts and explicit chat IDs. When configured,
  everything not granted is denied; existing account restrictions and the chat
  allow-list still apply on top. An invalid file stops startup.
  `docs/permission-editor.html` is an offline editor for these files. See
  `docs/PERMISSIONS.md`.
- `MCP_READ_ONLY_ALLOW_DOWNLOADS=true` keeps a read-only server read-only for
  Telegram while allowing `download_media` into the local TDLib cache. Off by
  default.
- Compact task tools. `inbox_snapshot` lists unread chats, `conversation_bundle`
  returns a page of short message snippets with a cursor for older messages, and
  `changes_since` pages through observed new, edited and deleted messages. Each
  response fits a `max_chars` budget and says when it was cut.
- `export_job` exports long chat history one page per call, saving each page
  and its cursor so the export can resume after a restart. Jobs belong to the
  account and client that started them, and every call re-checks chat access.
  See `docs/TASKS_AND_EXPORTS.md`.
- A local change journal records the IDs of new, edited and deleted messages for
  `changes_since`, marking restarts, reconnects and any other loss as a coverage
  gap instead of implying a complete history. Recording never delays Telegram:
  updates are queued and written by a background thread.
- `telegram-mcp daemon start|status|stop` manages one shared local HTTP server
  on loopback with a private API key, and `daemon attach --client <name>`
  prints a ready-to-paste client configuration for it. Several MCP clients can
  then share one TDLib session instead of competing for it. See
  `docs/LOCAL_DAEMON.md`.

### Changed

- Every tool publishes an explicit JSON Schema for its `structuredContent`
  instead of an unconstrained `data` object; tests validate each handler's real
  output against it. See `docs/OUTPUT_SCHEMAS.md`.
- Tool errors keep `isError=true` and their text, and add a structured `error`
  object with a stable `code` (for example `CHAT_FORBIDDEN`, `AUTH_REQUIRED`,
  `RATE_LIMITED`, `SEND_OUTCOME_UNKNOWN`), `retryable`, `retry_after_seconds`
  and `next_action`. Account-selection and approval failures now use the same
  envelope. See `docs/TOOL_ERRORS.md`.
- `export_chat_history` and `search_public_messages` report whether a result is
  complete (`complete`, `partial_reasons`, `completion_scope`, `scanned_count`);
  search also lists queries that failed. List-reading tools add common page
  metadata. See `docs/RESULT_COMPLETENESS.md`.

### Fixed

- `export_chat_history` reported `truncated=false` when it stopped exactly at
  the result limit or ran out of pages before the requested date range, and a
  short page ended pagination early. It now continues through short pages and
  reports every stop that does not prove the history was exhausted.
- `search_public_messages` turned a failed query into an empty hit list, which
  read as "no matches"; on timeout it now also names the chats it did not finish.
- A send that timed out waiting for Telegram was reported as failed although
  Telegram could still deliver it, inviting a duplicate retry. It now returns
  `SEND_OUTCOME_UNKNOWN` with an instruction to check the chat before sending again.
- With several accounts configured, the parallel workers of
  `search_public_messages` now run under the caller's selected account and
  permissions.

## 1.16.2 - 2026-09-23

The `v1.16.1` tag did not publish artifacts: its HTTP smoke clients still used
keyless POSTs and were correctly rejected by CSRF protection. This release
updates those clients to authenticate with a per-run API key.

### Security

- Enable Spring CSRF protection for HTTP requests, including keyless loopback
  access. A third-party page must not be able to submit a form to local
  `/auth/logout` or other state-changing endpoints. Validated API-key headers,
  OAuth Bearer authentication, and the auth wizard's validated nonce continue
  to work without an additional CSRF token. Direct HTTP scripts must send an
  API key even on localhost, or supply a valid CSRF token. STDIO is unaffected.
- Add security-filter-chain regression coverage for CSRF rejection, valid and
  invalid API keys, the auth wizard nonce, and OAuth Bearer handling.

### Fixed

- Return aggregate reaction counts for broadcast channels when Telegram does
  not expose individual senders.

### Maintenance

- Update Spring Boot, Spring AI/MCP, Gradle, and pinned GitHub Actions; keep
  Kotlin at 2.4.0 for compatibility with the CodeQL analyzer.

## 1.16.0 - 2026-08-22

### Added

- `POST /auth/resend-code` asks Telegram to send the login code again. Until
  now the only way out of "the code never arrived" was to resubmit the phone
  number, which returns the same suppressed code — Telegram issues a new one
  only for an explicit resend. The call waits for Telegram's verdict and
  returns the refusal it gives (for example `400: Authentication code can't be
  resend`), because a 200 that quietly did nothing is worse than an error.
- The auth state reports where Telegram delivered the code: `codeChannel`,
  `nextCodeChannel` and `resendTimeoutSeconds` on `AuthStateDto`. TDLib hands
  the delivery channel to `ClientInteraction` and it was being dropped, leaving
  every wizard able to say only "enter the code" while its user searched the
  wrong inbox — an in-app message, an SMS, or a flash call whose *caller's
  number is the code* and which delivers no message at all.

### Fixed

- A second TDLib client in one process no longer kills the server. Rebuilding
  the client while the previous factory was still closing tripped TDLib's own
  guard — "Receive must not be called simultaneously from two different
  threads" — after which tdlight lost the client id and the JVM exited with
  139. Factory creation and teardown now share a single thread, so a close
  always completes before the next build; both still run off the HTTP threads.
  Reached by any host that offers a retry after a mistyped phone number.
- Authorization requests now reach TDLib. `SimpleTelegramClient.send` holds a
  request until the client is authorized, which for a request that is part of
  authorization means never: `/auth/request-qr` had been dispatching nothing at
  all, hidden by TDLib emitting the QR link on its own when the flow starts
  with an empty phone number. Both `/auth/request-qr` and the new resend use
  `sendUnsafe`.
- The delivery channel stays current across a resend: TDLib updates `codeInfo`
  on the `WAIT_CODE` update and does not call the interaction handler a second
  time, so the state is republished from the update.

## 1.15.0 - 2026-08-06

### Added

- `_manifest` reports `serverVersion` alongside `schemaVersion`. The manifest
  described the tool surface but not the build behind it, so two releases were
  indistinguishable from the server's own answer. The value comes from the
  jar's Spring Boot build metadata rather than `spring.ai.mcp.server.version`,
  which `MCP_SERVER_VERSION` can override — a version the deployment can
  rewrite proves nothing about what is running.

## 1.14.0 - 2026-07-28

### Changed

- `telegram-mcp config --writes` now requires a write-capable `--profile`
  (`inbox`, `community-admin`, or `all`). The profile filter runs before the
  read-only one, so the default `reader` surface produced an entry that set
  `MCP_READ_ONLY=false` and still listed no write tool.
- A generated Docker entry with `--writes` pins
  `MCP_DESTRUCTIVE_APPROVAL=elicitation` instead of refusing to generate at all.
  The loopback page a container would announce lives on the container's own
  `127.0.0.1`, so `auto` promises a fallback nobody can answer; `elicitation`
  asks through the client where that works and fails closed where it does not.

### Fixed

- Human approval now binds explicitly to IPv4 loopback, preserves the selected
  account in the approval description, neutralizes control characters, caps
  request bodies, and has race-safe startup, completion, and shutdown.
- The approval prompt shows an invite link truncated to its host and path rather
  than hiding it: `join_chat_by_link` carries no other target, so a hidden value
  left the operator approving a chat they could not name. `create_channel` and
  `create_supergroup` now show the title for the same reason.
- The destructive-approval deadline is validated where it is read. A zero or
  negative `MCP_DESTRUCTIVE_APPROVAL_TIMEOUT` stops startup in the modes that
  use the loopback page, and no longer blocks a start that never opens one.
- Signal handling is installed before blocking Spring startup and keeps its JVM
  hook alive through the bounded halt path, so termination during initialization
  cannot strand daemon-only cleanup or be mistaken for a clean smoke result.
- Generated client entries reject the unsupported Claude Desktop HTTP
  combination, emit VS Code's required transport type, validate and escape
  caller input, explicitly select STDIO for Docker images, and keep notes off
  machine-readable stdout.
- Release verification keeps user-facing tags behind the platform gates,
  immutable-digest smokes, attestations, and signatures; the promotion step
  asserts that each published tag resolves to the digest that was verified and
  signed. The smoke scripts cover current profile tools, macOS Bash 3.2,
  bounded signal exits, and cleanup on failure.
- Container health checks now match CLI-over-environment transport precedence
  and custom server ports. Release metadata verification also keeps
  `server.json`, its OCI tag, and the newest changelog version synchronized.

## 1.13.0 - 2026-07-28

### Added

- `telegram-mcp config` covers Claude Code and Codex, and can emit a shared HTTP
  daemon entry. The differences it handles are the ones that fail silently:
  Codex reads TOML tables rather than JSON, VS Code reads `servers` and ignores
  an `mcpServers` block, and Claude Code states the transport `type` the others
  omit. Only shapes checked against a real configuration file are generated —
  clients that read a standard `mcpServers` object take the `cursor` output
  unchanged, and that is now stated instead of guessed at.
- `--http` emits the entry for the shared-daemon topology used by Claude Code,
  Cursor, VS Code, and Codex when several clients need the same TDLib session.
  Claude Desktop remote connectors are configured through Settings →
  Connectors, not `claude_desktop_config.json`.
- `MCP_DESTRUCTIVE_APPROVAL` gains `loopback` and `auto`. Elicitation is the
  tidier route but depends on the client implementing it, and the major host
  does not: Claude Desktop advertises `elicitation=null`, so the `elicitation`
  mode shipped in 1.11.0 refuses every destructive tool there. `loopback` asks
  on a page the server hosts on `127.0.0.1` — the link goes to stderr, where the
  host shows server output to its operator, and the decision arrives on a
  separate connection, so nothing passes through the model. `auto` uses
  elicitation where the client offers it and loopback otherwise; that is not a
  downgrade, since both answers come from a person over a channel the model
  cannot write to. Links are single use, nonce-protected, loopback-only, and
  expire into a refusal after `MCP_DESTRUCTIVE_APPROVAL_TIMEOUT` (120s default).
- A client that cannot answer an elicitation prompt is now reported once per
  session, rather than leaving the operator to infer it from a failed
  `ban_user` that looks like a Telegram error.

### Changed

- `scripts/verify-published-image.sh` checks the container lifecycle contract
  against a pulled image — initialize, stdin close, a signal while running, and
  a signal during startup. Signals go through `docker stop` rather than by
  killing the `docker run` client, which only detaches. The post-1.13 release
  workflow now runs this against immutable candidates before promoting public
  tags or announcing a release.
- The STDIO smoke now also signals the server *during* startup. Its existing
  signal phase waits for `initialize` precisely so the server is ready, which is
  why it could not have caught the 1.11.0 defect.
- `platform-smoke.yml` runs on release tags instead of only on demand. The STDIO
  lifecycle contract is checked nowhere else, and leaving it manual is what let
  an untested termination path reach a release.

## 1.11.1 - 2026-07-27

### Fixed

- A termination signal that arrived while the server was still starting left the
  process with no bounded exit. Hook registration happens after startup so a
  failed startup keeps its own exit code, but startup loads TDLib's native
  libraries and is not instant, so the signal could land first — and the JVM then
  refuses a new shutdown hook. 1.11.0 threw `IllegalStateException: Shutdown in
  progress` out of `main` and left Spring's deadline-free hook to close TDLib
  alone, so `docker stop` ran out its full grace period and escalated to SIGKILL.
  That case now requests the bounded shutdown directly.

## 1.11.0 - 2026-07-26

### Security

- Keyless API-key mode is now loopback-only. Raw HTTP binds to `127.0.0.1` by
  default, and non-loopback requests to MCP or protected Actuator endpoints are
  rejected unless an API key or OAuth is configured. Requests carrying any
  recognized forwarding header cannot use the keyless local-development path.
- `TELEGRAM_ALLOWED_CHAT_IDS` is now enforced across account-wide and
  result-derived chat surfaces: inbox/global/public search, drafts, folders,
  privacy rules, username/link resolution, last-interaction reads, and
  anti-spam notifier targets. Create/join operations whose target cannot be
  pre-validated fail closed while a static chat allow-list is active, and a
  public username is freshly rechecked against its validated numeric ID before
  joining.
- Public research discovery no longer returns rejected candidate metadata, and
  `register_internal_chat` no longer exposes the complete internal-chat set.
  Contract tests inventory the non-direct chat paths so future additions fail
  CI until their allow-list behavior is explicit.

### Added

- `MCP_DESTRUCTIVE_APPROVAL=elicitation` gates destructive tools behind a human
  answer obtained through the MCP host, over a channel the model cannot write
  to. `confirmed: true` travels inside the tool call, so a prompt-injected model
  can set it unprompted; an elicited answer comes back from the person instead.
  The gate runs at the shared dispatch, ahead of the handler, so no Telegram
  call precedes the decision and a destructive tool added later inherits it.
  Clients that do not advertise the elicitation capability are refused rather
  than silently downgraded to the caller-asserted flag. Default is `off`, which
  keeps the previous behavior exactly.
- `telegram-mcp config` prints a ready-to-paste client entry. It emits the key
  the target client actually reads — VS Code names it `servers`, and an
  `mcpServers` block there is ignored in a way that looks like a broken server —
  and `--docker default` pins the running version rather than a floating tag.
- `MCP_AUDIT_FILE` optionally appends forced JSONL records to a persistent local
  audit trail. Arguments remain absent unless explicitly enabled and recognized
  credential fields are then redacted. Dispatch-level fallback auditing and
  explicit categories cover all 110 registered tools, including account-routing
  denials and consistent policy-block outcomes.
- Bash protocol smokes now mirror the PowerShell STDIO and Streamable HTTP
  checks, and the multi-client guide documents one shared HTTP daemon for
  clients that use the same TDLib session.

### Changed

- The default tool profile is now `reader`; exposing the complete administration
  surface requires an explicit `MCP_TOOL_PROFILE=all`. Startup emits a prominent
  warning when that full profile is combined with `MCP_READ_ONLY=false`.
- Destructive-operation documentation now calls `confirmed: true` a caller
  acknowledgement. It is not proof of human approval; MCP hosts remain
  responsible for human-in-the-loop UX.
- The public benchmark now covers better-telegram-mcp 4.17.0's compact
  action-dispatch and HTTP/OAuth trade-offs using pinned primary sources.

### Fixed

- The `inbox` profile now exposes `list_chats`, `get_chat`,
  `list_chat_folders`, and `get_chat_folder`, matching the documented inbox
  summarization recipe.
- STDIO shutdown can promote an in-flight clean exit to a fatal exit code,
  freezes one final reason, and emits a stable stderr line before one halt. The
  smoke tests now fail unless stdin closure produces a natural exit within the
  lifecycle deadline.
- Authentication readiness fails closed: an initial failure cannot be erased
  by a late READY signal, while an unexpected session close after READY blocks
  later calls instead of forwarding them to a closed client. Session-lock
  recognition now requires a typed TDLib error, code 400, the `td.binlog`
  target, and known ownership wording.
- Container images now set both the single-account TDLib path and the
  multi-account application-data root to the persistent `/data/tdlib-data`
  volume.
- A termination signal now ends the process under the same deadline as stdin
  EOF. Spring's shutdown hook has none, and closing the context runs TDLib's
  `@PreDestroy`, which can block — so `docker stop`, `compose down`, systemd and
  Kubernetes all waited out their grace period and escalated to SIGKILL,
  stopping TDLib mid-write. Measured against 1.10.0: `docker stop` took the full
  timeout and exited 137.
- The container health probe now matches the transport it was started with. A
  STDIO container owns no listener, so probing the actuator reported every
  healthy stdio container as unhealthy for its whole lifetime and buried a real
  failure among permanent ones.
- Running the server as a STDIO container is now documented with a pinned
  `-stdio` tag. `docker run` never re-pulls an image the machine already has, so
  a client configured against a floating tag keeps starting the build it first
  cached — including builds predating the 1.10.0 lifecycle fix, whose orphaned
  containers hold `td.binlog` and make every later start fail to lock the
  session.

## 1.10.0 - 2026-07-25

### Fixed

- The STDIO server now exits when its client closes stdin. A stdio client ends
  a session by closing the stream without sending a signal, and `docker run` is
  only a CLI client to the daemon — its death does not stop the container. The
  server kept running, held the TDLib session (`td.binlog`) locked, and every
  subsequent start failed to authenticate. Stdin is wrapped, never read by the
  server itself, so the MCP transport keeps exclusive ownership of the stream;
  end-of-stream closes the Spring context and, because TDLib runs non-daemon
  threads that would otherwise keep the process alive, a five-second deadline
  then halts the JVM. HTTP deployments are unaffected.
- Startup no longer blocks on Telegram authentication, so `initialize` is
  answered immediately. Waiting for a login could exceed a client's handshake
  timeout (60s in Claude Desktop), which marked the server failed and dropped
  the connector. The wait moved to the first tool call and is bounded by the
  new `tdlib.auth.ready-timeout` (`TDLIB_AUTH_READY_TIMEOUT`, 45s); an account
  that is not ready now surfaces as a readable tool error.
- A TDLib session locked by another process fails fast with an actionable
  message on stderr and exit code 2. TDLib reports the locked binlog outside
  the authorization-state machine, so it previously surfaced only as
  `WARN Unhandled exception!` while the server waited out its 90-second
  authentication timeout.

### Changed

- README and `docs/CLI_AND_STDIO.md` document the stdio lifecycle contract, and
  the Claude Desktop instructions note that Microsoft Store (MSIX) builds keep
  `claude_desktop_config.json` under
  `%LOCALAPPDATA%\Packages\Claude_pzs8sxrjxfjjc\LocalCache\Roaming\Claude\`
  rather than `%APPDATA%\Claude`. Settings → Developer → Edit Config opens the
  right file for either build.

## 1.9.0 - 2026-07-08

### Security

- `send_message`, `reply_to_message`, `edit_message`, and `download_media` now
  pass through the operation guard like every other write tool. Previously the
  per-tool guard call was missing, so anti-spam rate limits, duplicate-message
  detection, and operator-configured confirmation lists were not enforced for
  the highest-volume messaging tools. A new source-level regression test
  (`WriteToolGuardCoverageTest`) fails the build if any write tool skips the
  guard.
- `send_message`, `reply_to_message`, and `edit_message` are now audit-logged;
  outbound messages previously produced no audit entries.
- Entity resolution caching (`self`, `@username`, `+phone`) is now scoped per
  Telegram account. In multi-account mode, the canonical `self` chat of one
  account could previously be served from another account's cache entry and
  misroute a message across accounts.
- Read-only mode is enforced at tool dispatch in addition to tool hiding, so a
  client replaying a cached tool list (or a future registration regression)
  cannot execute a write tool.
- `register_internal_chat` is destructive and confirmation-gated: it loosens
  anti-spam rate limits for the target chat, so a prompt-injected call must
  not silently weaken its own guardrails.
- Audit-log redaction is recursive and token-based; credentials nested inside
  object or array arguments (`bot_token`, `proxyPassword`, `phone_number`) are
  redacted instead of only top-level exact-name keys.
- With the STDIO transport, an unresolved TDLib login parameter now fails
  authentication with actionable guidance instead of prompting on
  stdout/stdin, which corrupted the JSON-RPC stream and could swallow
  protocol frames.
- Multi-account startup validation now also rejects shared or nested
  downloads directories, not only shared TDLib database directories.

## 1.8.2 - 2026-07-04

### Changed

- Project home is `tolboy/telegram-mcp-tdlib`: container images are published
  as `ghcr.io/tolboy/telegram-mcp-tdlib` and the MCP Registry entry is
  `io.github.tolboy/telegram-mcp-tdlib`.
- The metadata namespace that marks untrusted Telegram content in tool results
  is now `io.github.tolboy/untrusted-content`. No functional tool changes.

## 1.8.1 - 2026-07-02

### Added

- Optional MCP Inspector compose profile (`docker compose --profile inspector
  up`) for browsing and exercising the full tool surface interactively.
- `ReadmeToolInventorySyncTest` fails the build when the README tool tables
  and the registered tool inventory diverge in either direction.

## 1.8.0 - 2026-07-02

### Added

Nine tools adopted from the public Telegram MCP benchmark
(see `docs/PUBLIC_BENCHMARK_AND_ROADMAP.md`, 2026-07-02 review), raising the
surface to 110 tools:

- `vote_poll` and `close_poll` complete the poll lifecycle; closing is
  destructive and confirmation-gated.
- `get_message_viewers` exposes Telegram read receipts for outgoing messages
  in small groups.
- `set_chat_description` and `set_slow_mode` extend community administration;
  slow mode is confirmation-gated because it limits every non-admin member.
- `list_invite_links` and `revoke_invite_link` complete invite-link
  administration; revocation is destructive and confirmation-gated.
- `reorder_chat_folders` completes the chat-folder family.
- `get_common_chats` lists groups and channels shared with a user.

All new write tools respect read-only mode, tool profiles, chat allow-lists,
audit logging, and anti-spam limits. Raw MTProto access, story posting, and
ownership transfer seen in other servers were deliberately not adopted.

## 1.7.1 - 2026-07-02

### Fixed

- Stabilized live Telegram tool workflows exercised against a real account.

### Changed

- Default application and MCP transport log levels are now `INFO`; enable
  `DEBUG` explicitly when diagnosing an issue.
- Moved the container hotfix/restore helper scripts from the repository root
  into `scripts/`.
- Documented the previously untracked `1.1.1` and `1.5.0` tags and refreshed
  the README release narrative and project structure.

## 1.7.0 - 2026-07-01

### Added

- Added STDIO transport, stable `serve/auth/session/version` CLI and a
  loopback-only browser authentication wizard.
- Added backward-compatible structured tool output, untrusted-content
  annotations and presentation-control Unicode escaping.
- Added exact tool allow/deny filters and optional OAuth 2.1 resource-server
  mode with RFC 9728 metadata and account claims.
- Added runtime-inclusive `jpackage` release images, Homebrew/Scoop manifests,
  official MCP Registry metadata and dual HTTP/STDIO OCI images.

- MCP behavior annotations for safer client-side tool presentation and retry
  decisions.
- Strict read-only classification for `download_media`, which writes to the
  local filesystem.
- `get_message_link` for TDLib-native message and media-album links.
- Interactive QR/phone authentication guide and configurable Telegram device
  identity.
- Gradle wrapper 9.6.1 with distribution checksum verification.

### Security

- Interactive auth is keyless only on loopback; private-network and container
  peers must authenticate.
- Third-party GitHub Actions are pinned to immutable commits.
- Prompt-injection policy now stays with the MCP host that consumes untrusted
  Telegram content; the connector's optional input denylist defaults to empty.

### Changed

- Reduced the connector contract to the canonical `self` chat identifier;
  natural-language aliases belong in the calling host or router.
- Moved promotion-policy interpretation out of the transport connector. Clients
  should evaluate raw chat descriptions and pinned messages in their own locale.
- Relative anti-spam state now resolves under the platform application-data
  directory, and dependency resolution no longer consults `mavenLocal()`.

## 1.5.0 - 2026-06-30

- Interim tag on the road to 1.7.0. Its changes — STDIO transport, CLI,
  interactive auth wizard, OAuth resource-server mode, structured output, and
  runtime-inclusive release images — are documented under 1.7.0, which is the
  supported release of that line.

## 1.4.1 - 2026-06-26

- Added SBOM, provenance attestation, keyless container signing, CodeQL,
  dependency review, and cross-platform MCP surface smoke workflows.

## 1.4.0 - 2026-06-24

- Added reader, inbox, community-admin, and research tool profiles.

## 1.3.1 - 2026-06-23

- Kept build, descriptor, JAR, image, and release-bundle versions consistent.

## 1.3.0 - 2026-06-23

- Added privacy, bot-command, group-permission, chat-folder, scheduled-message,
  session-maintenance, and verified release-bundle workflows.

## 1.2.0 - 2026-06-21

- Moved the public namespace to `dev.telegrammcp.server`, removed private
  product coupling, and added native Telegram voice-note transcription.

## 1.1.1 - 2026-06-21

- Patch follow-up to 1.1.0 with packaging and metadata corrections.

## 1.1.0 - 2026-06-20

- Added isolated multi-account sessions, account-scoped API keys, and
  cross-platform TDLight native packaging.

## 1.0.0 - 2026-06-20

- Established the public Streamable HTTP and MCP SDK 2.0 baseline.

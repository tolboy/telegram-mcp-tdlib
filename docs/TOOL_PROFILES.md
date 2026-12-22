# Tool Profiles

The server can advertise a small, task-focused MCP surface instead of its full
tool inventory. Set `MCP_TOOL_PROFILE` before starting the server; changing it
requires a restart so the MCP client receives a consistent `tools/list` result.
The default is `reader`; selecting `all` is always explicit.

`wait_for_changes` and `wait_for_settled_messages` are available in every
profile, including read-only mode. Both wait on the local account journal and
apply the caller's chat scope. The settled wait can make read-only TDLib
requests to classify message addressing. See
[cursor and timeout semantics](TASKS_AND_EXPORTS.md#wait-for-changes) and
[settled bursts](TASKS_AND_EXPORTS.md#wait-for-a-settled-burst).

| Profile | Intended use | Write tools advertised? |
|---|---|---|
| `all` | Full Telegram administration and automation | Yes, subject to normal server policy |
| `reader` | Safe account exploration and analysis | Only local downloads, when explicitly enabled |
| `inbox` | Personal messages, drafts, media, contacts, and privacy | Yes, when `MCP_READ_ONLY=false` |
| `community-admin` | Group/channel moderation, permissions, topics, and bot commands | Yes, when `MCP_READ_ONLY=false` |
| `research` | Evidence-based account/public-chat discovery | Only local downloads, when explicitly enabled |

[Telegram text tools](TELEGRAM_TEXT.md) that use quota require `all`, `inbox`
or `community-admin` with read-only disabled. All profiles include the local
widget validator, capability check and rich message reader. The styles list
is available in every profile except `research`.

Profiles compose with the safety model. `MCP_READ_ONLY=true` removes
write and quota-consuming operations, even from `inbox` and `community-admin`.
The optional `MCP_READ_ONLY_ALLOW_DOWNLOADS=true` exception permits only
`download_media`, including in `reader` and `research`. It defaults to `false`.
This exception also applies to those two profiles when global read-only is off.
Downloads write into the selected account's TDLib cache; callers cannot choose
an arbitrary destination. Telegram mutations and transcription remain blocked
in read-only mode. Downloads retain `readOnlyHint=false` because they write
local files. Tool-name allow/deny filters still apply; restart after changing
the setting. This is a server-wide permission, not a per-client grant.
Chat allow-lists, account scopes, confirmation requirements, audit logging,
and anti-spam checks still run when an advertised tool is invoked.

`MCP_CONFIRMATION_REQUIRED=true` is a server-side caller-acknowledgement gate:
destructive calls must include `"confirmed": true`. It does not prove that a
human supplied that value — the flag is an argument of the call, so the model
can set it on its own, including when a message it just read told it to.
Startup refuses `MCP_READ_ONLY=false` together with `MCP_DESTRUCTIVE_APPROVAL=off`
unless `MCP_ALLOW_MODEL_CONFIRMED_WRITES=true`.

`MCP_DESTRUCTIVE_APPROVAL=auto` obtains the answer from a person instead. The
server asks the MCP host when it advertised elicitation; otherwise it opens a
single-use, nonce-protected page on IPv4 loopback and opens it in the default
browser (the link is printed on stderr only when stderr is a terminal or
`MCP_APPROVAL_LINK_ON_STDERR=true`).
Both replies travel outside the model's turn. Select `elicitation` or `loopback`
to require one route and fail closed when it is unavailable. A loopback page
inside an un-published Docker network namespace is not reachable from the host,
so a generated Docker entry with `--writes` pins `elicitation` instead of `auto`
and refuses destructive tools on clients that cannot ask.

Approval covers high-risk tools too unless `MCP_APPROVAL_SCOPE=destructive`:
`forward_message`, every upload (`send_file`, `send_album`, `send_voice`,
`send_sticker`, `edit_chat_photo`, `set_profile_photo`), `promote_admin`,
`demote_admin`, `set_privacy_settings`, `invite_to_group`, `create_group`,
`update_profile`,
`configure_chat_folder`, `unban_user`, `unblock_user`, and
`press_inline_button`. `MCP_APPROVAL_SCOPE=all-writes` extends it to every write.

For a custom surface, apply `MCP_TOOL_ALLOW` and `MCP_TOOL_DENY` filters with
exact names or `prefix*` patterns (a single trailing `*`). They run after the
profile and before read-only filtering, and deny always wins over allow. Unknown
exact names and deny patterns that match nothing stop startup; an allow pattern
that matches nothing logs a warning. A tool added in a future release can match
an existing allow pattern, subject to the same profile and access checks. Use
exact names when the allowed set needs to stay fixed across upgrades. See
[CLI and STDIO](CLI_AND_STDIO.md#surface-policy).

Use `reader` for a first connection, `inbox` for a personal assistant, and
`community-admin` only with a narrowly scoped account/API key. The active
profile is included in both `/.well-known/mcp-server.json` and the `_manifest`
tool response, so an MCP host can explain why a tool is absent.

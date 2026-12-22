# MCP Client Compatibility

## Dictator for macOS

Authorize the local server with `telegram-mcp auth` first. Import the JSON
printed by the following command as an external MCP server in Dictator.

```bash
telegram-mcp config --client dictator --api-id 123456
```

Replace the example API ID and hash file path with the settings used for
that login. Set an absolute executable path if the launcher is outside the
Mac app's PATH. The generated entry looks like this.

```json
{
  "mcpServers": {
    "telegram_inbox": {
      "command": "telegram-mcp",
      "args": ["serve", "--transport", "stdio"],
      "env": {
        "TDLIB_API_ID": "123456",
        "TDLIB_API_HASH_FILE": "/absolute/path/to/telegram-api-hash",
        "MCP_TOOL_PROFILE": "reader",
        "MCP_READ_ONLY": "true",
        "MCP_TOOL_ALLOW": "_manifest,get_me,inbox_snapshot,conversation_bundle,changes_since"
      }
    }
  }
}
```

The server owns an independent TDLib session. Configure [chat grants](PERMISSIONS.md)
for `stdio` separately. Chat-only grants can hide account-wide tools. For
[Telegram text previews](TELEGRAM_TEXT.md) use a separate reviewed allow-list.
The Dictator JSON importer reads command, args and env, but does not import
HTTP authorization headers. The generator therefore supports local STDIO for
this client. Only one local process can own a given session.

Run `python3 scripts/dictator-stdio-smoke.py --jar /path/to/telegram-mcp-server.jar`
to exercise the generated preset with the Dictator handshake (`2024-11-05`),
listing, manifest and denied send without Telegram credentials. This simulates
the wire protocol. Verify the Mac import and access to a permitted chat separately.

## Transport and schema compatibility

The server supports local STDIO and a standards-based Streamable HTTP endpoint:
`POST /mcp`.
It implements the MCP `2025-06-18` lifecycle and requires `Mcp-Session-Id`
after `initialize`. API-key deployments accept `Authorization: Bearer <key>`;
`X-MCP-API-Key` and the configured `MCP_AUTH_HEADER` remain available too.

Recipe prompts are advertised. They are fixed instructions and do not add
tools. A tool call that includes `_meta.progressToken` gets a start progress
notification and a finish notification. On Streamable HTTP and STDIO, `notifications/cancelled` stops the server's
local wait for that JSON-RPC id and releases its concurrency permit. STDIO
binds the `tools/call` id on the tool thread, including when the SDK runs the
handler on its elastic scheduler. A send that was already handed to TDLib
stays `UNKNOWN`. The notification does not cancel the Telegram request, and
closing the HTTP connection is not treated as cancellation. The same signal
ends an auth-ready wait, a change-journal wait, and a human-approval wait
(loopback or elicitation) without cancelling login, the journal, or an
elicitation that was already sent. Clients that omit `Mcp-Method`
and `Mcp-Name` are unchanged. If either header is present, it must match the
JSON-RPC body; a mismatch is HTTP 400 and JSON-RPC code `-32020`. Those
headers are not required.

At most eight SDK elicitations may remain outstanding. Cancelling the local
caller does not release that capacity until the actual SDK request completes;
additional prompts are refused while saturated. Journal readers can stop while
waiting for the writer or cross-process store lock. Disk I/O already in progress
is not interrupted.

## Compatibility Matrix

| Client | Connection data | Verification | Status |
|---|---|---|---|
| STDIO | Command `telegram-mcp serve --transport stdio`; secrets supplied through the client's secret/env mechanism | `scripts/mcp-stdio-smoke.ps1` and `.sh` verify JSON-only stdout, lifecycle and `tools/list` | Automated in CI/release images |
| Streamable HTTP | URL `http(s)://host/mcp`, optional API-key header | `scripts/mcp-streamable-http-smoke.ps1` and `.sh` send `initialize`, `notifications/initialized`, and `tools/list` | Automated in CI/local checks |
| MCP Inspector | Select **Streamable HTTP**, enter the endpoint and API-key header | Run the smoke script first, then use Inspector's Tools pane to list the same surface | Reproducible manual check |
| Codex desktop | Local STDIO server, existing named-account session | Native get_me, inbox_snapshot, paged conversation_bundle, get_history and invalid-input handling; [skill validation](../skills/VALIDATION.md) | Live read-only check on 2026-10-15 with the priority-annotation fix; local Java/Python launcher |
| Hermes Agent desktop | 0.21.6+309.ge0550c9, direct Streamable HTTP to a shared local daemon | Native identity, complete read-only manifest, bounded inbox/history pages and application error; [desktop results](harness-tests/RESULTS_2026-10-15.md) | PASS_NATIVE on 2026-10-15, dirty local candidate |
| Claude Desktop | 2.19675.0.0 Chat tested with a local STDIO-to-HTTP tools bridge; ordinary local server config is STDIO, remote Connectors use a separate deployment path | Native read-only workflow and application error pass; raw structuredContent/isError hidden from model; [desktop results](harness-tests/RESULTS_2026-10-15.md) | PASS_NATIVE on 2026-10-15; the subsequent distributable bridge has independent SDK/corpus tests; direct remote OAuth/Agensi install unverified |
| Cursor | Add a remote Streamable HTTP MCP server with the endpoint and header | Running editor 3.24.18 connected at transport level; native Agent run hit the account usage limit; [desktop results](harness-tests/RESULTS_2026-10-15.md) | BLOCKED_MODEL_ACCESS on 2026-10-15; native compatibility remains unverified |
| VS Code | Add a remote HTTP MCP server with the endpoint and header in the version's MCP configuration UI/file | Run the smoke script, then use the MCP server view to list tools | Reproducible manual check |

Client configuration file formats and UI labels evolve independently. The stable
connection data above intentionally avoids pinning an outdated vendor-specific
snippet. Do not place an API key in a committed client configuration file; use
that client's secret/input-variable mechanism.

## Generated Client Entries

`telegram-mcp config --client <name>` writes the entry for a client rather than
leaving it to be transcribed. The differences it handles are the ones that fail
silently:

| Client | File | Shape |
|---|---|---|
| `claude` | `claude_desktop_config.json` | Local STDIO `mcpServers` object; remote HTTP is configured in Settings → Connectors, not this file |
| `claude-code` | `~/.claude.json`, or `.mcp.json` in a project | `mcpServers` object with an explicit `type` |
| `cursor` | `~/.cursor/mcp.json` | `mcpServers` object |
| `vscode` | `.vscode/mcp.json` | `servers`; entries require an explicit `"type": "stdio"` or `"type": "http"` |
| `codex` | `~/.codex/config.toml` | `[mcp_servers.<name>]` TOML tables, not JSON |

Only clients whose shape was checked against a real configuration file are
listed; a generated entry that is wrong is worse than none. Clients that read a
standard `mcpServers` object — Zed, LM Studio, Windsurf/Devin and others — take
the `cursor` output unchanged, and only their file location differs.

`--docker default` pins the running version instead of a floating tag and
`--writes` turns on write tools together with human approval. `--writes` needs a
write-capable `--profile` (`inbox`, `community-admin`, or `all`): the profile
filter runs first, so the default `reader` surface would hide every write tool
the flag just enabled. Combined with `--docker`, they
pin `MCP_DESTRUCTIVE_APPROVAL=elicitation`: the fallback approval page would be
bound inside the container's namespace, where no host browser can reach it, so
a container asks through the client or refuses. `--http` emits the
shared-daemon entry described below and cannot be combined with daemon-side
surface/credential flags (`--writes`, `--profile`, or `--api-id`).

STDIO is a one-client/one-child-process transport. When several clients need
the same Telegram account, use one shared Streamable HTTP process instead of
letting every client compete for the same TDLib session lock:
`telegram-mcp config --client <name> --http default` emits that entry for
Claude Code, Cursor, VS Code, and Codex. Claude Desktop remote servers are not
written to `claude_desktop_config.json`; add the already-running, externally
reachable OAuth endpoint under Settings → Connectors. The topology and operational rules are in
[Multi-client deployment](MULTI_CLIENT_DEPLOYMENT.md).

## MCP Inspector Via Docker Compose

The compose stack ships an optional Inspector service so the complete tool
surface can be browsed and exercised interactively with one command:

```bash
docker compose --profile inspector up
```

Open `http://localhost:6274`, choose **Streamable HTTP**, set the URL to
`http://telegram-mcp:8080/mcp` (the in-network service name), and add the
`Authorization: Bearer <MCP_API_KEY>` header. The Inspector protects its own
UI with a session token printed in the `telegram-mcp-inspector` container log.
Both Inspector ports bind to `127.0.0.1` only, matching the local-first
posture of the rest of the stack.

## Automated Smoke Test

Start the server, then run from PowerShell:

```powershell
./scripts/mcp-streamable-http-smoke.ps1 -Endpoint http://127.0.0.1:8080/mcp -ApiKey $env:MCP_API_KEY

# Optional assertion for a focused surface.
./scripts/mcp-streamable-http-smoke.ps1 -Endpoint http://127.0.0.1:8080/mcp `
  -RequiredTool get_history,send_message -ForbiddenTool create_group
```

On Linux or macOS, the Bash equivalent requires `curl` and `python3`:

```bash
./scripts/mcp-streamable-http-smoke.sh \
  --endpoint http://127.0.0.1:8080/mcp

# Optional assertion for a focused surface.
./scripts/mcp-streamable-http-smoke.sh \
  --endpoint http://127.0.0.1:8080/mcp \
  --require get_history,send_message \
  --forbid create_group
```

The Bash script reads `MCP_API_KEY` from the environment by default;
`--api-key` is available for parity with the PowerShell parameter.

The script makes no Telegram tool call. It verifies the full protocol
handshake, session propagation, `tools/list`, and the portable input-schema
profile. It also requires complete behavior annotations on every advertised
tool. The JSON result includes the negotiated protocol version and tool count.
Run it once with `MCP_READ_ONLY=true` and, before enabling production writes,
once with `MCP_READ_ONLY=false` and `MCP_DESTRUCTIVE_APPROVAL=auto` (startup
refuses writes while approval stays `off`). `-RequiredTool` and `-ForbiddenTool`
make it suitable for profile or policy smoke checks.

Every registered tool also publishes MCP behavior annotations. Read operations
set `readOnlyHint=true`; operations covered by human approval under the
configured `MCP_APPROVAL_SCOPE` (destructive and high-risk tools by default) set
`destructiveHint=true`; Telegram access is marked open-world. Write operations
conservatively set `idempotentHint=false`, so clients should not retry them
automatically after an ambiguous transport failure.

Successful results include both the existing JSON `TextContent` and an MCP
`structuredContent` envelope with `data` and `meta`. Telegram-controlled text
is audience-marked as user data. Invisible formatting and bidi control
characters are represented as visible `\uXXXX` text; instruction-like words
are not filtered or interpreted.

## JSON-Schema Profile

Content annotations intentionally omit optional `priority`. Affected Codex
builds reject otherwise valid tool results when this field contains a fractional
number, reporting `Unexpected response type`; see
[openai/codex#38979](https://github.com/openai/codex/issues/38979).
User-audience annotations and untrusted-content metadata remain present on
successes and errors. Regression coverage checks the serialized wire shape.

All tools use a JSON object as `inputSchema`, named properties, primitive
types (or a JSON-Schema `type` array for a string-or-number identifier),
arrays, nested objects, enums, and a string `required` list. Clients whose
schema UI cannot represent a string-or-number ID should send the identifier as
a string. The server does not publish `$ref`/`$defs`, schema composition
(`oneOf`, `anyOf`, `allOf`), conditional schemas, `patternProperties`, or
unevaluated-property keywords.
This conservative profile is enforced by
`McpToolSchemaCompatibilityTest` so a future tool cannot silently break a
desktop client's schema parser.

In multi-account mode, account-bound tools gain a string `account` property
whose enum contains only configured account labels; it becomes required only
when more than one account is configured. Read-only mode hides all write and
quota-consuming tools from `tools/list`, including `transcribe_voice_note`,
rather than advertising tools that will reject a call.

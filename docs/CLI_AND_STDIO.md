# CLI And STDIO

The release launcher and runnable JAR expose one stable command line:

```text
telegram-mcp serve [--transport streamable-http|stdio] [Spring options]
telegram-mcp auth [--account <label>] [--method qr|phone] [--no-browser]
telegram-mcp session <doctor|logout|clear> [options]
telegram-mcp config [--client claude|claude-code|cursor|vscode|codex|dictator] [--profile <name>]
                    [--api-id <id>] [--writes] [--docker default|<image>] [--http default|<url>]
telegram-mcp daemon <start|status|stop|attach> [options]
telegram-mcp version
```

An unknown command or option ends with a one-line error and exit code 2. Spring
options take the form `--name=value`. A refused or failed `session` operation
ends with exit code 1.

Running the JAR without a command remains backwards-compatible and starts
Streamable HTTP. `MCP_TRANSPORT` selects a transport when no explicit
`--transport` is present; the CLI flag takes precedence.

The server ignores `application.yml` and `config/` in the working directory,
which for a STDIO child is the project the client has open. Use environment
variables, or point `SPRING_CONFIG_ADDITIONAL_LOCATION` at a file you trust.

## STDIO

STDIO is intended for a local MCP client that starts the server as a child
process. JSON-RPC is the only data written to stdout; application logs go to
stderr.

One STDIO child must have exclusive ownership of its TDLib data directory. If
multiple MCP clients need the same Telegram account, run one long-lived
Streamable HTTP daemon and point all clients at it; do not start N STDIO
processes against the same `TDLIB_DATA_DIR`. See
[Multi-client deployment](MULTI_CLIENT_DEPLOYMENT.md).

```json
{
  "mcpServers": {
    "telegram": {
      "command": "telegram-mcp",
      "args": ["serve", "--transport", "stdio"],
      "env": {
        "TDLIB_API_ID": "123456",
        "TDLIB_API_HASH_FILE": "/absolute/path/to/api-hash",
        "MCP_TOOL_PROFILE": "reader",
        "MCP_READ_ONLY": "true"
      }
    }
  }
}
```

### Lifecycle

The client owns the session: when it closes stdin, the server closes the Spring
context and exits. The exit is not optional — TDLib runs non-daemon threads, and
under `docker run -i --rm` a process that lingers keeps the container alive and
the TDLib session (`td.binlog`) locked, so the next start cannot authenticate.
A graceful close that takes longer than five seconds is cut short by a hard halt.

A termination signal takes the same bounded path. `docker stop`, `compose down`,
systemd and Kubernetes all stop the server with SIGTERM rather than by closing
stdin, and they escalate to SIGKILL when the process outlasts their grace period
— which would stop TDLib mid-write. The same five-second deadline applies, so a
default ten-second grace period is comfortably enough.

Startup never waits for Telegram authentication, so `initialize` is answered
immediately. Tool calls wait instead: `tdlib.auth.ready-timeout`
(`TDLIB_AUTH_READY_TIMEOUT`, 45s by default) bounds that wait and must stay below
the client's own handshake/tool timeout. An unauthenticated account therefore
shows up as a readable tool error rather than a connector that never appears.
The wait is also capped by the tool call's overall deadline
(`tdlib.requests.tool-deadline`, `TDLIB_TOOL_DEADLINE`, 50s by default), which
bounds all Telegram waits of one call and must likewise stay below the client's
tool timeout; see [tool errors](TOOL_ERRORS.md#timeouts-and-the-tool-call-deadline).

If another process still holds the session, the server does not wait for a login
that cannot happen: it reports the locked `td.binlog` on stderr and exits with
code 2. Stop the other instance (`docker ps` → `docker stop <id>`) and start again.

### Docker as a STDIO server

Run the `-stdio` image variant and pin the version explicitly:

```json
{
  "mcpServers": {
    "telegram": {
      "command": "docker",
      "args": [
        "run", "-i", "--rm",
        "-v", "/absolute/path/to/session:/data/tdlib-data",
        "-e", "TDLIB_API_ID",
        "-e", "TDLIB_API_HASH",
        "-e", "MCP_READ_ONLY=true",
        "-e", "MCP_TOOL_PROFILE=reader",
        "ghcr.io/tolboy/telegram-mcp-tdlib:1.17.0-stdio"
      ]
    }
  }
}
```

Two details decide whether this stays working:

- **Pin the tag.** `docker run` only pulls an image it does not already have, so
  a config that says `:latest` keeps starting whatever build the machine cached
  on first use — potentially many releases behind, with none of the lifecycle
  fixes that make the connector survive a restart. A pinned tag makes the version
  a deliberate choice, and `docker pull` upgrades it when you decide to.
- **Use the `-stdio` variant.** The plain tag defaults to Streamable HTTP.
  It still speaks STDIO when given `serve --transport stdio`, but it is built for
  the other transport, and the registry entry for MCP clients is the `-stdio` one.

Upgrade by editing the tag and pulling once:

```bash
docker pull ghcr.io/tolboy/telegram-mcp-tdlib:1.17.0-stdio
```

Before a release older than 1.10.0, a server whose client had gone away could
outlive it and hold `td.binlog`, so every later start failed to lock the session
and the connector never appeared. Containers left behind by such a build do not
exit on their own — list and stop them once:

```bash
docker ps --filter ancestor=ghcr.io/tolboy/telegram-mcp-tdlib --format '{{.ID}} {{.Status}}'
```

`telegram-mcp session doctor` reports the same thing from the session side: it
prints `tdlib_lock` and `lock_owner` for each configured account.

Prepare the TDLib session before enabling the MCP entry:

```bash
telegram-mcp auth --account default --method qr
```

The wizard binds a random IPv4 loopback port, protects every auth request with
a one-time nonce, renders QR data locally, and terminates after TDLib persists
the session. `--no-browser` runs the same QR/phone/code/2FA state machine in
the terminal; API hashes, login codes, and passwords are read from stdin
rather than command-line arguments.

Named-account authentication uses the account's configured storage/session
settings when present, and otherwise uses the standard per-account application
data directory.

## Surface policy

Filtering order is deterministic:

1. `MCP_TOOL_PROFILE`
2. `MCP_TOOL_ALLOW`
3. `MCP_TOOL_DENY`
4. `MCP_READ_ONLY`

Allow/deny entries are exact tool names or `prefix*` patterns: a single trailing
`*` matches every tool whose name starts with the prefix (`get_*`, `send_*`).
Any other use of `*` (`*_message`, `get_*_x`, `get**`) fails startup.

- **Deny wins.** A tool matched by any deny entry is hidden, even when an exact
  allow entry names it.
- **A bare `*`** in `MCP_TOOL_ALLOW` keeps every tool of the profile and is logged
  at startup. A bare `*` in `MCP_TOOL_DENY` is refused, because it would hide every tool.
- **Entries that match no registered tool** are logged as warnings at startup,
  and any that would fail open also stop startup: an unknown exact name in
  either list, and a `prefix*` in `MCP_TOOL_DENY` that matches nothing (a typo
  there would leave tools visible that were meant to be blocked). A `prefix*`
  in `MCP_TOOL_ALLOW` that matches nothing only warns, because it fails safe.
- Patterns never widen the profile or bypass read-only mode.

```text
MCP_TOOL_PROFILE=all
MCP_TOOL_ALLOW=get_*,search_*,list_*
MCP_TOOL_DENY=get_user_photos
```

Run the no-Telegram protocol smoke against a JAR:

```powershell
./scripts/mcp-stdio-smoke.ps1 -Jar build/libs/telegram-mcp-server.jar `
  -RequiredTool get_history -ForbiddenTool send_message
```

The Bash equivalent for Linux and macOS requires `python3`:

```bash
./scripts/mcp-stdio-smoke.sh \
  --jar build/libs/telegram-mcp-server.jar \
  --require get_history \
  --forbid send_message
```

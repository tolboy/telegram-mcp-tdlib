# Telegram MCP Server

[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
[![CI](https://github.com/tolboy/telegram-mcp-tdlib/actions/workflows/ci.yml/badge.svg)](https://github.com/tolboy/telegram-mcp-tdlib/actions/workflows/ci.yml)
[![Security](https://github.com/tolboy/telegram-mcp-tdlib/actions/workflows/security.yml/badge.svg)](https://github.com/tolboy/telegram-mcp-tdlib/actions/workflows/security.yml)
[![Latest release](https://img.shields.io/github/v/release/tolboy/telegram-mcp-tdlib)](https://github.com/tolboy/telegram-mcp-tdlib/releases/latest)

**Telegram MCP for real accounts — safe by default, TDLib-powered, production-ready.**

A local-first [Model Context Protocol](https://modelcontextprotocol.io/) server that gives
an AI agent real Telegram-account access without handing it the keys to your account. It
starts read-only, hides write tools until you opt in, and runs over **STDIO** for desktop
clients or **Streamable HTTP** at `/mcp` for managed deployments.

### Why this one?

- **Safe by default** — boots in read-only mode with a small `inbox`/`reader` profile;
  write and quota-consuming tools are *hidden from the model*, not merely blocked, until you
  turn them on.
- **Human approval that does not depend on your client** — destructive tools ask a person
  first: through the MCP host where elicitation exists, otherwise on a single-use loopback
  page this server hosts. Either way the question leaves and the answer returns outside the
  model's turn, so an injected instruction can make the model *request* a ban, not approve one.
- **Sends an agent can retry** — an `idempotency_key` turns a lost response into a stored
  receipt instead of a duplicate message; an unconfirmed send is reported as `UNKNOWN`,
  never silently resent.
- **Real user accounts, not just bots** — built on **TDLib** (via tdlight-java), so an agent
  can read and act on your actual account, not only a Bot API subset.
- **Isolated multi-account** — each account gets its own session, mandatory selection, and
  scoped API keys; reads never fan out across accounts.
- **Two transports** — STDIO for Claude Desktop / Cursor / VS Code / Codex, Streamable HTTP
  for a managed service.
- **No JDK to install** — runtime-inclusive release bundles for Windows, Linux x64/ARM64, and
  Apple-silicon macOS, with checksums, an SBOM, and signed container digests.

![Actual terminal recording: connect to Telegram MCP, verify read-only tools, and read a public channel post](docs/assets/live-demo-v1.19.0.gif)

> Screen recording of a live terminal session with server 1.19.0 and an authorized
> TDLib account, November 2, 2026. The command-line MCP client reads only the public
> `@telegram` channel and prints selected response fields.
> [MP4](docs/assets/live-demo-v1.19.0.mp4) · [Still image](docs/assets/live-demo-v1.19.0.png) · [How it was recorded](docs/LIVE_DEMO.md).

## Safe first run

Runtime-inclusive releases need no JDK, Gradle, Git, Python, or Node.js. Use a test account
for your first run if you can.

**1. Install** (macOS Apple silicon / Linux with Homebrew):

```bash
brew install --formula https://github.com/tolboy/telegram-mcp-tdlib/releases/latest/download/telegram-mcp.rb
```

Windows with Scoop:

```powershell
scoop install https://github.com/tolboy/telegram-mcp-tdlib/releases/latest/download/telegram-mcp.json
```

**2. Log in** with a QR scan — the one-time code never touches your shell history.
The command asks for an API ID and hash; create them first at https://my.telegram.org.

```bash
telegram-mcp auth --method qr
```

**3. Check the session** directory exists and is not locked. This reads local state,
starts no server, and does not ask Telegram whether the login still works:

```bash
telegram-mcp session doctor
```

Do not run `serve --transport stdio` yourself to try it out. With STDIO your AI
client starts the server and owns its lifetime; a copy you launched in a terminal
holds the TDLib session, and the client's own copy then exits with code 2 because
it cannot lock `td.binlog`. Give the command to the client instead (below) and let
it do the starting.

Then try a first prompt that cannot change anything:

> “Summarize my last 20 conversations. Do not send or modify anything.”

In this mode write and quota-consuming tools are absent from the tool list entirely, so the
model has nothing destructive to call. Switch to `MCP_READ_ONLY=false` only after you have
reviewed the surface. When you do, set `MCP_DESTRUCTIVE_APPROVAL=auto` (or `elicitation` /
`loopback`). The server refuses to start if writes are on and approval is left `off`,
because `"confirmed": true` is an argument the model can set itself. `auto` asks through
host elicitation where available, or through the server's loopback page otherwise.
`MCP_ALLOW_MODEL_CONFIRMED_WRITES=true` is the explicit exception that restores the old
combination.

## Connect your client

Generate the entry instead of transcribing one — it fills in the key your client
actually expects and pins the version it was generated from:

```bash
telegram-mcp config --client claude
```

For [Dictator on macOS](docs/MCP_CLIENT_COMPATIBILITY.md#dictator-for-macos), use
`telegram-mcp config --client dictator`. Its default preset exposes five read-only inbox tools.

`--client claude-code|cursor|vscode|codex` switches target — Codex gets TOML, VS
Code gets the `servers` key it actually reads, Claude Code gets the explicit
transport `type`. `--writes` enables write tools and the approval prompt that
guards the destructive ones — pair it with a write-capable
`--profile inbox|community-admin|all`, since the default `reader` surface hides
write tools before read-only mode is consulted. `--docker default` emits a container entry with a
pinned image, and `--http default` emits the shared-daemon entry for Claude Code,
Cursor, VS Code, or Codex. Claude Desktop does not read remote servers from
`claude_desktop_config.json`; add a network-reachable remote endpoint under
Settings → Connectors instead. Claude remote connectors do not accept the
generator's custom API-key header, so this server must be exposed over HTTPS
with `MCP_AUTH_MODE=oauth`. The generator therefore rejects
`--client claude --http`.

STDIO is the low-friction path for desktop clients. The generated entry looks like:

```json
{
  "mcpServers": {
    "telegram": {
      "command": "telegram-mcp",
      "args": ["serve", "--transport", "stdio"],
      "env": {
        "TDLIB_API_ID": "123456",
        "TDLIB_API_HASH_FILE": "/absolute/path/to/telegram-api-hash",
        "MCP_TOOL_PROFILE": "reader",
        "MCP_READ_ONLY": "true"
      }
    }
  }
}
```

- **Claude Desktop** — add the block above to `claude_desktop_config.json`, then quit the app
  from the tray and start it again. Use Settings → Developer → Edit Config to open the file:
  it points at the right copy for your build. Editing `%APPDATA%\Claude` by hand works only
  for the installer build — the Microsoft Store build is packaged as MSIX and keeps its config
  in `%LOCALAPPDATA%\Packages\Claude_pzs8sxrjxfjjc\LocalCache\Roaming\Claude\` instead.
- **Cursor** — add it to `~/.cursor/mcp.json` (or Settings → MCP → Add).
- **VS Code** — use `.vscode/mcp.json`; VS Code names the top-level key `servers`
  instead of `mcpServers` and requires an explicit `"type": "stdio"` or
  `"type": "http"`.

To share one local process across clients, use `telegram-mcp daemon start` and
`telegram-mcp daemon attach --client cursor` (or `codex`, `vscode`, `claude-code`).
See [managed local daemon](docs/LOCAL_DAEMON.md) for status, stop and onboarding.

For a managed HTTP deployment instead of STDIO:

```bash
docker run --rm -p 127.0.0.1:8080:8080 \
  -v telegram-mcp-data:/data/tdlib-data -v telegram-mcp-downloads:/data/downloads \
  -e TDLIB_API_ID -e TDLIB_API_HASH -e MCP_API_KEY \
  ghcr.io/tolboy/telegram-mcp-tdlib:latest
```

The named volumes keep the Telegram session between runs. Because this command sets
the API credentials, the server refuses interactive `/auth` login. Sign in before the
first start: run the image with `auth --account default --no-browser` in a terminal
(`docker run -it`) and the same volumes; see
[interactive authentication](docs/INTERACTIVE_AUTH.md).

All guides are listed in the [documentation index](docs/README.md). See [CLI and STDIO](docs/CLI_AND_STDIO.md), [interactive authentication](docs/INTERACTIVE_AUTH.md), and [client compatibility](docs/MCP_CLIENT_COMPATIBILITY.md) for exact platform/client variants.

## Recipes

For reusable agent instructions, install the free
[Telegram Inbox Assistant skill](skills/telegram-inbox-assistant/SKILL.md).
Requires server 1.17.2 or later. Shared-daemon users of Claude Desktop can use
the optional [tools bridge](docs/CLAUDE_DESKTOP_BRIDGE.md), included in runtime
packages with its Python dependency instructions.
Its [setup guide](skills/telegram-inbox-assistant/SETUP.md) includes client
configuration templates and explains the separately required local server
and Telegram authorization. The skill summarizes and searches in read-only mode.

Copy-paste configurations and prompts for real tasks, each with the smallest
tool surface that can do the job:
[summarize your inbox](docs/recipes/summarize-inbox.md),
[find a lost message](docs/recipes/find-lost-message.md),
[research public groups](docs/recipes/research-public-groups.md),
[read-only community health check](docs/recipes/community-review-readonly.md),
and [draft replies without sending](docs/recipes/safe-draft-reply.md) —
index in [docs/recipes](docs/recipes/README.md). Those recipes are also MCP
prompts. Selecting one does not grant tools beyond the configured profile.

## How it compares

Most Telegram MCP servers wrap the Bot API or a Telethon user session and expose every
capability to the model at once. This project optimizes for connecting an agent to a **real
account you care about**, safely:

| Dimension | This server | Typical Telethon / Bot-API MCP servers |
|---|---|---|
| Account access | Real user account via TDLib (tdlight-java) | Often bot-only, or a single Telethon user session |
| Default posture | Read-only; write/quota tools **hidden** until enabled | Usually all tools exposed from the start |
| Multi-account | Isolated sessions, mandatory selection, scoped keys, **no cross-account read fan-out** | Single account, or implicit fan-out |
| Transports | STDIO **and** Streamable HTTP `/mcp` | Usually STDIO only |
| Guardrails | Confirmation gating, audit log, anti-spam limits, chat allow-list, untrusted-content marking | Minimal |
| Distribution | Signed runtime bundles (no JDK), SBOM + provenance, GHCR image | Source install via pip/npx |

A fuller architectural comparison (TDLib vs Telethon vs Bot API, and why "hidden,
not blocked" matters) is in [docs/COMPARISON.md](docs/COMPARISON.md). The detailed,
dated benchmark against the leading public servers — including features
deliberately declined (raw MTProto escape hatch, ownership transfer, bulk contact export) —
is in [PUBLIC_BENCHMARK_AND_ROADMAP.md](docs/PUBLIC_BENCHMARK_AND_ROADMAP.md).

## Tool profiles

`MCP_TOOL_PROFILE` narrows the advertised surface
*before a client ever sees it*, without weakening account scoping, read-only mode,
confirmation, audit, or anti-spam:

| Profile | Surface |
|---|---|
| `reader` | Always non-mutating — safe for a first look |
| `inbox` | Personal messages, drafts, media, contacts, privacy |
| `community-admin` | Moderation, group/channel, permissions, bot commands |
| `research` | Bounded account/public discovery and reading |
| `all` | The full inventory (opt in deliberately) |

See [TOOL_PROFILES.md](docs/TOOL_PROFILES.md) for the exact intent of each surface.

## Features

- **134 MCP tools** — messages, polls, read receipts, scheduled sends, chats, folders,
  invite-link administration, contacts, media, drafts, privacy, bot commands, detailed group
  permissions, profile, search, and account routing.
- **TDLib via tdlight-java** — real user accounts, not just the Bot API.
- **Isolated multi-account mode** — independent sessions, mandatory account selection, and
  optional per-key account scopes with no cross-account read fan-out.
- **Safe by default** — read-only tool surface, human approval for destructive actions
  (`MCP_DESTRUCTIVE_APPROVAL`, over the host or a loopback page), and task-focused profiles
  (`reader`/`inbox`/`community-admin`/`research`/`all`).
- **Recoverable sends** — optional idempotency keys and durable receipts for text, replies,
  files, voice, stickers, forwards and scheduled messages; see
  [delivery recovery](docs/SEND_IDEMPOTENCY.md).
- **Per-client permissions** — a reviewed JSON file grants each client `read`, `download`,
  `mutate`, `quota` or `policy` actions on named accounts and chats; everything else is
  denied. See [permissions](docs/PERMISSIONS.md).
- **Answers an agent can trust** — every tool publishes a typed output schema, errors carry
  a stable code with retry guidance, and exports and searches say when they are incomplete.
- **Long-running work** — compact inbox and conversation tools with response budgets,
  exports that resume after a restart, and a change journal that reports its own gaps.
- **Opt-in MCP resources** — chats, chat pages and single messages as `telegram://`
  resources with permission-checked subscriptions; see [resources](docs/RESOURCES.md).
- **Two transports** — STDIO for desktop clients and Streamable HTTP `/mcp`
  (Spring AI 2.0 / MCP SDK 2.0), with API-key auth; `telegram-mcp daemon` shares one
  local server between several clients.
- **Guardrails** — audit logging, anti-spam via Resilience4j rate limiter (30 req/s) and
  circuit breaker, chat allow-list, prompt-injection patterns, and untrusted-content marking.
- **Observability** — Micrometer metrics, Prometheus endpoint, and structured JSON logging
  with MDC (`traceId`, `sessionId`, `toolName`).
- **Verified, runtime-inclusive releases** — Windows x64, Linux x64/ARM64, and Apple-silicon
  macOS bundles with checksums, an SBOM, and signed container digests — no JDK required.

<details>
<summary>More capabilities</summary>

- **Entity resolution** — resolve `@username`, `+phone`, or numeric IDs transparently.
- **MCP behavior annotations** — every advertised tool declares read-only, destructive,
  retry, and open-world hints for safer client UX.
- **Structured, marked output** — backward-compatible JSON text plus `structuredContent`;
  Telegram-controlled fields are explicitly untrusted and presentation-control Unicode is
  escaped.
- **Host-friendly discovery** via `/.well-known/mcp-server.json` for installers, desktop
  hosts, and service managers.
- **File security service** for safe media uploads; **Actuator** health/info/metrics;
  **graceful shutdown** with configurable timeout.
- **Multi-stage Docker** build + docker-compose with dev hot-reload.
- **Runtime-inclusive app images** — the supported release archives include their own Java
  runtime and pass an actual STDIO handshake before publication.
- **Offline session doctor** — inspect configured TDLib state paths and lock availability
  without starting TDLib or printing secrets.
- **Clean Architecture** — config / model / client / service / tool / security / util /
  exception.
- **Language-neutral public search** — callers pass synonyms, translations, and spelling
  variants in any language; product-specific policy interpretation stays in the MCP host.

</details>

## Architecture

![Telegram MCP architecture: clients connect over STDIO or Streamable HTTP to a server with read-only defaults, human approval, idempotent sends and account isolation, then access Telegram through TDLib](docs/assets/architecture-v1.19.0.png)

STDIO clients own their server process. The [shared local daemon](docs/LOCAL_DAEMON.md)
serves clients over HTTP; [client compatibility](docs/MCP_CLIENT_COMPATIBILITY.md)
describes the available transports and the optional STDIO-to-HTTP bridge.
The diagram summarizes server 1.19.0; the default profile exposes a focused
read-only subset of the full tool inventory.

## Tech Stack

| Component        | Version          |
|------------------|------------------|
| Java             | 25               |
| Kotlin           | 2.4.21           |
| Spring Boot      | 4.2.0            |
| Spring AI MCP    | 2.1.0            |
| MCP Java SDK     | 2.2.1            |
| TDLib (tdlight)  | 3.5.9+td.1.8.68  |
| Gradle           | 9.9.4            |
| Resilience4j     | 2.4.0            |

## Quick Start

### Prerequisites

- Java 25+ (or use Docker)
- Telegram API credentials from https://my.telegram.org (`TDLIB_API_ID`, `TDLIB_API_HASH`)
- Exactly one authentication mode: `TDLIB_PHONE_NUMBER` for user-account mode or `TDLIB_BOT_TOKEN` for bot mode

### 1. Clone and configure

```bash
git clone https://github.com/tolboy/telegram-mcp-tdlib.git
cd telegram-mcp-tdlib
cp .env.example .env
# Edit .env — set TDLIB_API_ID, TDLIB_API_HASH, one of TDLIB_PHONE_NUMBER/TDLIB_BOT_TOKEN, and MCP_API_KEY
```

On Windows PowerShell, use `Copy-Item .env.example .env` instead of `cp`.

### 2. Run locally

```bash
./gradlew bootRun
```

The server starts on `http://localhost:8080`. Its MCP Streamable HTTP endpoint is `http://localhost:8080/mcp`.

### Your first 60 seconds

1. Add a remote **Streamable HTTP** MCP server in your client with URL
   `http://127.0.0.1:8080/mcp` and `Authorization: Bearer <MCP_API_KEY>`.
   Cursor, VS Code, Codex, Claude Code, and Inspector can use that local HTTP
   endpoint. Claude Desktop's config file supports the local STDIO entry above;
   its remote connectors are added through Settings → Connectors and require a
   network-reachable HTTPS endpoint with `MCP_AUTH_MODE=oauth`, rather than this
   loopback URL plus a custom header. Exact connection data is kept in
   [MCP_CLIENT_COMPATIBILITY.md](docs/MCP_CLIENT_COMPATIBILITY.md).
2. Start safely with `MCP_READ_ONLY=true` and one focused surface, for example
   `MCP_TOOL_PROFILE=inbox` or `MCP_TOOL_PROFILE=research`.
3. Ask the client one of these concrete first questions:

   - **Inbox:** “Summarize my last 20 relevant conversations. Do not send or modify anything.”
   - **Community:** “Show recent admin actions and default permissions in this group; propose changes, but do not apply them.”
   - **Research:** “Find public chats matching these English and Russian query variants, and report evidence from descriptions and recent messages.”

Switch to `MCP_READ_ONLY=false` only after reviewing the discovered surface,
and set `MCP_DESTRUCTIVE_APPROVAL=auto` in the same change. Confirmation via
`"confirmed": true` stays on by default and is not human approval. The server
refuses to start when writes are enabled and approval is `off`.

On Windows, Gradle outputs default to the system temp directory to avoid file-lock issues in synchronized folders. Set `KTM_BUILD_DIR` or pass `-Pktm.buildDir=...` to override.

### 3. Run with Docker

```bash
docker compose up --build
```

The compose stack persists TDLib session data in the `tdlib-data` volume, downloads in `telegram-downloads`, and mounts `${MCP_UPLOADS_DIR:-./docker-data/uploads}` into the container as `/data/uploads` for upload/download tools.

By default, compose binds the service to `127.0.0.1` via `MCP_BIND_HOST` so the local boxed/developer scenario is not exposed on the LAN by accident.

Dev mode with hot-reload:

```bash
docker compose --profile dev up telegram-mcp-dev
```

With Prometheus monitoring:

```bash
docker compose --profile monitoring up
```

Production note: terminate TLS in front of the container (reverse proxy, ingress, or load balancer). API keys should not traverse plaintext HTTP outside trusted local development networks.

Deployment guidance for local boxed installs vs remote/VPS exposure is documented in `docs/DEPLOYMENT_MODES.md`.

Connector discovery for a multi-server MCP host or installer is documented in `docs/CONNECTOR_DISCOVERY.md`.

Client compatibility, a portable JSON-Schema profile, and a Streamable HTTP smoke test are documented in [MCP_CLIENT_COMPATIBILITY.md](docs/MCP_CLIENT_COMPATIBILITY.md).

Offline-safe TDLib session inspection and clearing are documented in [SESSION_MAINTENANCE.md](docs/SESSION_MAINTENANCE.md).

The comparison with the leading public Telegram MCP servers and the prioritized follow-up work are documented in [PUBLIC_BENCHMARK_AND_ROADMAP.md](docs/PUBLIC_BENCHMARK_AND_ROADMAP.md).

## Releases

CI runs on every pull request and push to `master`. A signed-off release is a Git tag in the `vX.Y.Z` form; the release workflow builds the images, runs the cross-platform tool-surface smoke and the container lifecycle contract **against the pushed digest**, attests and signs it, and only then moves the public tags (`latest`, `X.Y.Z`, `X.Y`, immutable `sha-<commit>`, and the `-stdio` variants) onto that exact digest — verifying afterwards that each tag resolves to it. Release bundles for Windows x64, Linux x64/ARM64, and macOS ARM64 ship alongside. Public releases include an SPDX SBOM for the runnable JAR, GitHub provenance attestations for release assets, and a keyless Sigstore signature plus provenance for the container digest. See [release-bundle verification](docs/RELEASE_BUNDLES.md#supply-chain-verification).

Use a concrete semver tag for reproducible deployments. `v1.0.0` is the first Streamable HTTP / MCP SDK 2.0 public baseline; `v1.1.0` adds account isolation, scoped keys, and cross-platform native packaging; `v1.2.0` adds premium voice-note transcription and the neutral package namespace; `v1.3.0` adds privacy, bot-command, detailed group-permission controls, and verified release bundles; `v1.4.0` adds focused MCP tool profiles; `v1.7.x` adds the STDIO transport, CLI with an interactive auth wizard, structured tool output, optional OAuth resource-server mode, and runtime-inclusive release images; `v1.13.0` adds human approval for destructive tools over the host or a loopback page, and `telegram-mcp config` to generate client entries; `v1.14.0` ties every published image tag to the digest that passed verification and signing; `v1.15.0` makes the running build checkable from the connector's own answer; `v1.16.0` fixes interactive login: authorization requests actually reach TDLib, a second login attempt no longer aborts the process, and the auth state says where Telegram delivered the code; `v1.17.0` adds recoverable keyed sends, per-client permissions, typed output for every tool with structured errors, compact task tools, resumable exports with a change journal, and a managed local daemon. The complete history is in [CHANGELOG.md](CHANGELOG.md).

To find out which release is actually answering, call the `_manifest` tool: the
response carries `serverVersion` next to `schemaVersion`. It is read from the
jar's own build metadata — the Gradle version derived from the release tag — so
`MCP_SERVER_VERSION` cannot rewrite it, and `telegram-mcp version` on the same
artifact prints the same string.

> The current TDLight native release publishes an Apple-silicon macOS binary but not an Intel macOS classifier. The server supports Intel macOS at the JVM/path level, but TDLib-backed Telegram access on that platform requires an upstream native package before it can run.

To create the runtime-inclusive app image for the current matching platform:

```powershell
./scripts/package-app-image.ps1 -Version <version> -Target windows-x64 -OutputDirectory release-assets
```

The build verifies the actual `BOOT-INF/lib` contents, launcher-reported version,
and a live STDIO handshake. See [RELEASE_BUNDLES.md](docs/RELEASE_BUNDLES.md)
for the target matrix.

```bash
git checkout master
git pull --rebase origin master
git tag -a vX.Y.Z -m "Telegram MCP Server vX.Y.Z"
git push origin master vX.Y.Z
```

## Environment Variables

### TDLib (primary Telegram client)

| Variable                | Required    | Default         | Description |
|-------------------------|-------------|-----------------|-------------|
| `TDLIB_API_ID`          | Yes*        | —               | API ID from https://my.telegram.org |
| `TDLIB_API_HASH`        | Yes*        | —               | API hash from https://my.telegram.org |
| `TDLIB_API_HASH_FILE`   | No          | —               | Secret-file alternative to `TDLIB_API_HASH` |
| `TDLIB_PHONE_NUMBER`    | No†         | —               | Phone for user-account mode (full API access) |
| `TDLIB_BOT_TOKEN`       | No†         | —               | Bot token for bot mode |
| `TDLIB_BOT_TOKEN_FILE`  | No          | —               | Secret-file alternative to bot token |
| `TDLIB_2FA_PASSWORD`    | No          | —               | 2FA password (supply for headless startup) |
| `TDLIB_2FA_PASSWORD_FILE`| No         | —               | Secret-file alternative to 2FA password |
| `TDLIB_AUTH_CODE`       | No          | —               | One-time login code (supply for headless first run) |
| `TDLIB_AUTH_CODE_FILE`  | No          | —               | Secret-file alternative to auth code |
| `TDLIB_DATA_DIR`        | No          | OS app-data dir | Session database directory |
| `TDLIB_DOWNLOADS_DIR`   | No          | (under data dir)| Directory for downloaded media |
| `TDLIB_LOG_VERBOSITY`   | No          | `1`             | TDLib native log verbosity (0–10) |
| `TDLIB_SYSTEM_LANGUAGE_CODE` | No     | `en`            | Language code reported for the Telegram session |
| `TDLIB_DEVICE_MODEL`    | No          | `Telegram MCP Server` | Recognizable device label shown in Telegram session settings |
| `TDLIB_PROXY_TYPE`      | No          | —               | `socks5`, `http` (HTTP CONNECT), or `mtproto` |
| `TDLIB_PROXY_SERVER` / `TDLIB_PROXY_PORT` | With proxy | — | Proxy hostname/IP and port |
| `TDLIB_PROXY_USERNAME` | No          | —               | SOCKS5/HTTP proxy username (requires password too) |
| `TDLIB_PROXY_PASSWORD` / `_FILE` | No | — | SOCKS5/HTTP proxy password; `_FILE` is the mounted-secret alternative |
| `TDLIB_PROXY_SECRET` / `_FILE` | MTProto only | — | MTProto secret; `_FILE` is the mounted-secret alternative |
| `TDLIB_PROXY_HTTP_ONLY` | No | `false` | Restrict an HTTP proxy to HTTP requests; normally leave `false` for CONNECT |
| `TDLIB_EXPECTED_USER_ID` | No | — | Telegram user ID this session must belong to. A different account is refused and tool calls fail; a configured account exits with code 3, a login-wizard session stays up in an error state. Named accounts: `TELEGRAM_ACCOUNTS_<LABEL>_AUTH_EXPECTED_USER_ID` |
| `TDLIB_EXPECTED_PHONE_NUMBER` | No | — | Phone number (international format, digits compared) this session must belong to; combined with the user ID when both are set. Named accounts: `TELEGRAM_ACCOUNTS_<LABEL>_AUTH_EXPECTED_PHONE_NUMBER` |
| `TDLIB_LEGACY_ARTIFACT_OWNER_USER_ID` | No | — | One-time assertion for adopting an existing journal, exports, and receipts for a verified account. Named accounts: `TELEGRAM_ACCOUNTS_<LABEL>_AUTH_LEGACY_ARTIFACT_OWNER_USER_ID` |

\* Required when TDLib integration is enabled.  
† Set exactly one: `TDLIB_PHONE_NUMBER` or `TDLIB_BOT_TOKEN`.

Expected-account guard: set `TDLIB_EXPECTED_USER_ID` and/or `TDLIB_EXPECTED_PHONE_NUMBER` to make sure a reused or mixed-up session directory cannot silently serve the wrong Telegram account. When TDLib reports the session ready, the server asks Telegram who is signed in. On a mismatch, or if that answer never arrives, every tool call fails with an explanation. A mismatch on an account started from configuration also shuts the server down with exit code 3. On the interactive sign-in wizard path the server stays up and the wizard shows the error instead. A missing answer is retried up to three times (after 1, 2 and 4 seconds) before the session is refused. The first attempt waits up to 15 seconds and each retry up to 5, and the whole check is cut to fit `TDLIB_AUTH_READY_TIMEOUT` minus a small margin (40 of the default 45 seconds), and a retry that would start with less than a second left (for example after a busy executor delayed it) is refused rather than sent. A tool call waiting for the session shares that deadline: it waits past its own ready-timeout for the verdict, but never past its tool-call deadline. If that comes first, the call fails with a clear "expected-account check has not finished" error and nothing is sent; and the change journal records nothing for the session until the check accepts it. `session doctor` prints the last result as `account_check=` (phones masked). Once MCP artifacts are bound to a verified account, the account must retain verification. See [artifact migration](docs/SESSION_MAINTENANCE.md#bind-or-migrate-local-mcp-artifacts).

Non-interactive auth: on a fresh container, set `TDLIB_AUTH_CODE` once (plus `TDLIB_2FA_PASSWORD` if 2FA is enabled). After the session persists to `TDLIB_DATA_DIR`, neither is needed on restart. Every direct secret setting has a mutually exclusive `*_FILE` alternative for Docker/Podman/Kubernetes secret mounts.

For a local first-time login without putting the one-time code in the
environment, use the phone/code or QR flow documented in
[INTERACTIVE_AUTH.md](docs/INTERACTIVE_AUTH.md). `TDLIB_DEVICE_MODEL` and
`TDLIB_SYSTEM_LANGUAGE_CODE` control the recognizable session identity shown
under Telegram **Settings → Devices**.

At-rest encryption note: `SimpleTelegramClient` (tdlight-java) does not expose the TDLib database-encryption key. For production, encrypt the `TDLIB_DATA_DIR` volume at the filesystem level (LUKS, FileVault, EFS) rather than relying on a library-level flag. Additional `use-file-database`, `use-chat-info-database`, `use-message-database` toggles are available in [TdLibProperties.kt](src/main/kotlin/dev/telegrammcp/server/config/TdLibProperties.kt).

### Telegram proxy

The server configures TDLib's own proxy before login, so it covers both
initial authentication and normal Telegram traffic. Use one of these complete
configurations; incomplete or invalid proxy settings make startup fail before
the account can connect.

```dotenv
# SOCKS5 with optional username/password authentication
TDLIB_PROXY_TYPE=socks5
TDLIB_PROXY_SERVER=proxy.example.net
TDLIB_PROXY_PORT=1080
TDLIB_PROXY_USERNAME=connector
TDLIB_PROXY_PASSWORD_FILE=/run/secrets/telegram_proxy_password

# HTTP CONNECT (set HTTP_ONLY=false to route all TDLib traffic through it)
# TDLIB_PROXY_TYPE=http
# TDLIB_PROXY_SERVER=proxy.example.net
# TDLIB_PROXY_PORT=3128
# TDLIB_PROXY_HTTP_ONLY=false

# MTProto (secret must be supplied directly or through *_FILE)
# TDLIB_PROXY_TYPE=mtproto
# TDLIB_PROXY_SERVER=proxy.example.net
# TDLIB_PROXY_PORT=443
# TDLIB_PROXY_SECRET_FILE=/run/secrets/telegram_mtproto_secret
```

Named accounts can have independent settings using
`TELEGRAM_ACCOUNTS_<LABEL>_PROXY_*`, for example
`TELEGRAM_ACCOUNTS_WORK_PROXY_TYPE=socks5`. An account proxy never falls back
to another account's credentials or TDLib session. When using `*_FILE` inside
Docker, mount the secret file into the container and set the container path.

### Server & Security

| Variable                   | Required | Default         | Description                              |
|----------------------------|----------|-----------------|------------------------------------------|
| `TELEGRAM_BOT_TOKEN`       | No       | —               | Legacy Bot API token (fallback only)     |
| `TELEGRAM_BOT_USERNAME`    | No       | —               | Bot username (for logging)               |
| `TELEGRAM_ALLOWED_CHAT_IDS`| No       | (all admitted by the chat policy) | Comma-separated chat IDs to allow |
| `TELEGRAM_BLOCKED_CHAT_IDS` | No | (empty) | Comma-separated signed numeric chat IDs to exclude across clients and accounts, with precedence over allow-lists and grants |
| `TELEGRAM_ALLOW_SENSITIVE_CHATS` | No | `false` | Lift the default block on login-code and verification-code chats, @BotFather and @SpamBot for every client. Prefer naming one chat ID in `TELEGRAM_ALLOWED_CHAT_IDS` or a permission grant |
| `TELEGRAM_MUTATION_CHAT_IDS` | No    | (same as reads) | Targets for chat-scoped writes. Empty follows the read allow-list. Account-wide operations require tool/action restrictions |
| `MCP_API_KEY`              | Remote API-key mode* | —       | API key for MCP endpoint auth            |
| `MCP_API_KEY_FILE`         | No       | —               | Secret-file alternative to `MCP_API_KEY` |
| `MCP_AUTH_HEADER`          | No       | `Authorization` | Header name for API key                  |
| `MCP_READ_ONLY`            | No       | `true`          | Block write/mutating tools; local downloads have a separate opt-in below |
| `MCP_READ_ONLY_ALLOW_DOWNLOADS` | No | `false` | Permit local `download_media` in read-only mode and reader/research profiles; preserve chat/account access checks |
| `MCP_PERMISSIONS_FILE` | No | empty | Reviewed JSON grants for client/account/action/chat access; see [permissions](docs/PERMISSIONS.md) and the [local editor](docs/permission-editor.html) |
| `MCP_TOOL_PROFILE`         | No       | `reader`        | `all`, `reader`, `inbox`, `community-admin`, or `research` |
| `MCP_TOOL_ALLOW`           | No       | (profile tools) | Comma-separated tool names or `prefix*` patterns to retain after profile filtering; a bare `*` keeps every profile tool |
| `MCP_TOOL_DENY`            | No       | —               | Comma-separated tool names or `prefix*` patterns to hide; deny always wins over allow |
| `MCP_ALLOW_LEGACY_INLINE_BUTTON_SELECTORS` | No | `false` | Compatibility opt-in for unsigned `button_index` and `button_text` on `press_inline_button` |
| `MCP_TRANSPORT`            | No       | `streamable-http` | `streamable-http` or `stdio`; CLI `--transport` wins |
| `MCP_CONFIRMATION_REQUIRED`| No       | `true`          | Require caller acknowledgement (`"confirmed": true`) for destructive tools; not proof of human approval |
| `MCP_DESTRUCTIVE_APPROVAL`| No       | `off`           | Human approval before destructive and high-risk tools (see `MCP_APPROVAL_SCOPE`): `auto`, `elicitation`, or `loopback`. With writes enabled, `off` refuses startup unless `MCP_ALLOW_MODEL_CONFIRMED_WRITES=true` |
| `MCP_APPROVAL_SCOPE` | No | `high-risk` | Which tools human approval covers: `destructive` (delete, ban, leave, ...), `high-risk` (also forward, any upload, admin rights, privacy, invites, new groups, profile, folders, unban/unblock, inline buttons), or `all-writes` |
| `MCP_APPROVAL_LINK_ON_STDERR` | No | `false` | Print the loopback approval link on stderr even when it is not a terminal. Enable only when no agent can read the server's output or log files |
| `MCP_ALLOW_MODEL_CONFIRMED_WRITES` | No | `false` | Allow writes while approval is `off`. The model can then send `"confirmed": true` |
| `MCP_ALLOWED_ORIGINS` | No | (loopback only) | Extra browser `Origin` values for `/mcp`. A missing Origin is allowed. Any other present Origin gets HTTP 403 |
| `MCP_ALLOWED_HOSTS` | No | (loopback only) | Extra `Host` values for `/mcp`. A missing Host is allowed. Any other present Host gets HTTP 403 |
| `MCP_MAX_CONCURRENT_CALLS_PER_CLIENT` | No | `8` | In-flight tool calls per authenticated client |
| `MCP_MAX_SESSIONS` | No | `4096` | Maximum concurrent HTTP MCP sessions across all clients (`1`–`65536`) |
| `MCP_MAX_SESSIONS_PER_PRINCIPAL` | No | `min(256, MCP_MAX_SESSIONS)` | Per-client session cap, including in-flight initializations. Unset or `0` derives that value. An explicit number must be from 1 through `MCP_MAX_SESSIONS` |
| `MCP_SESSION_IDLE_TIMEOUT` | No | `30m` | Idle timeout for HTTP MCP sessions without an open GET SSE stream (`<= 24h`) |
| `MCP_KEEP_ALIVE_INTERVAL` | No | `60s` | How often the SDK pings an open GET stream. A failed write ends that stream. Idle eviction does not wait on the ping |
| `MCP_DESTRUCTIVE_APPROVAL_TIMEOUT`| No | `120s`        | Local approval answer deadline; an SDK elicitation still in flight retains its slot until completion |
| `MCP_FILE_ROOTS`           | No       | (deny all)      | Allowed root dirs for file operations    |
| `MCP_AUDIT_ENABLED`        | No       | `true`          | Enable audit logging                     |
| `MCP_AUDIT_LOG_ARGS`       | No       | `false`         | Include tool arguments in audit logs     |
| `MCP_AUDIT_MAX_FILE_SIZE_BYTES` | No  | `0` (off)       | Maximum active audit file size in bytes before rotating to `<file>.1`; `0` disables rotation (unbounded, no lock file). Recommended when enabling rotation: `52428800` (50 MiB) |
| `MCP_AUDIT_MAX_FILES`      | No       | `10`            | Number of rotated audit files (`<file>.1` .. `<file>.N`) retained alongside `MCP_AUDIT_FILE` when rotation is enabled (the oldest slot is deleted only once every retained slot is full; must be `>= 1` when rotation is enabled) |
| `MCP_AUDIT_FILE`           | No       | —               | Optional append-only JSONL audit trail; a relative path resolves below the application data directory. Use a persistent encrypted volume |
| `ANTI_SPAM_ENABLED`        | No       | `true`          | Enable per-tool/per-chat anti-spam rate limits and duplicate detection |
| `ANTI_SPAM_INTERNAL_CHAT_IDS` | No    | —               | Comma-separated numeric chat IDs treated as internal admin context (looser per-chat limits and digest targets) |
| `ANTI_SPAM_GLOBAL_DAILY_SEND_CAP` | No | `0`            | Account-wide daily cap (UTC) on outgoing messages across all chats, including internal chats (`0` = off; requires `ANTI_SPAM_ENABLED=true`, otherwise a startup warning is logged and the cap is inactive). Forwards and albums count every message; a scheduled message counts once on the UTC day it is scheduled (not on delivery, and later repeats of a repeating scheduled message are not counted); `reschedule_message` is not counted; calls rejected by local input validation are not counted, while an admitted send that later fails (for example because Telegram rejects its HTML or Markdown, or because a `schedule_message` or `reschedule_message` send time falls below the 20-second minimum lead time while the call waits and is therefore not sent) or ends `UNKNOWN` still counts. Persisted under `<application-data-directory>/anti-spam-daily-sends/` (one `daily-send-count.json` per account); on Windows a power loss right after a send can restore the previous count. If that file is unreadable, corrupt, or dated in the future, outgoing sends stay blocked until an operator repairs it (setting `{"date":"YYYY-MM-DD","count":N}` for today's UTC date) or removes it after verifying the day's sent volume. |
| `MCP_BIND_HOST`            | No       | `127.0.0.1`     | Host interface used by docker-compose port publishing |
| `MCP_AUTH_MODE`            | No       | `api-key`       | `api-key` or opt-in external `oauth` for HTTP deployments |
| `SERVER_PORT`              | No       | `8080`          | HTTP port                                |
| `SERVER_ADDRESS`           | No       | `127.0.0.1`     | Embedded HTTP bind address; set a non-loopback value only with API-key or OAuth protection |

\* When blank in API-key mode, protected endpoints accept only direct loopback
requests. Non-loopback requests to `/mcp`, `/actuator/metrics`, and
`/actuator/prometheus` are rejected. Container images bind inside their network
namespace and therefore require either a configured API key or OAuth bearer
protection for MCP access through a published port or Docker bridge.

Compose-only convenience variables:
- `MCP_UPLOADS_DIR` controls the host directory mounted into the container as `/data/uploads`.
- `KTM_BUILD_DIR` overrides Gradle's build directory for local builds without changing the project default.

### Tool profiles

`MCP_TOOL_PROFILE` reduces the advertised surface before a client sees it; it
does not weaken account scoping, allow-lists, read-only mode, confirmation,
audit, or anti-spam controls. `reader` is always non-mutating. `inbox` keeps
personal messages, drafts, media, contacts, and privacy settings;
`community-admin` keeps moderation, group/channel, permission, and bot-command
workflows; `research` keeps bounded account/public discovery and reading.

The active profile appears in `/.well-known/mcp-server.json` and `_manifest`.
See [TOOL_PROFILES.md](docs/TOOL_PROFILES.md) for the exact intent of each
surface.

### MCP resources (opt-in)

`MCP_RESOURCES_ENABLED=true` exposes `telegram://{account}/chats`,
`telegram://{account}/chat/{chatId}` and
`telegram://{account}/chat/{chatId}/message/{messageId}` as read-only MCP
resources, with `resources/subscribe` and debounced
`notifications/resources/updated` driven by the change journal
(`MCP_RESOURCE_SUBSCRIPTIONS`, `MCP_RESOURCE_DEBOUNCE`,
`MCP_RESOURCE_MAX_SUBSCRIPTIONS`). Reads run the backing read tool with every
permission check, and denied URIs look the same as unknown ones. Off by default
because hosts may attach or prefetch resources without a tool call. See
[RESOURCES.md](docs/RESOURCES.md).

### Multi-account setup

Use suffixed environment variables per label. Labels are normalized to lowercase and must contain only `a-z`, `0-9`, `_`, or `-`; they never expose a profile name, phone number, or token.

```dotenv
TELEGRAM_ACCOUNTS_WORK_API_ID=12345
TELEGRAM_ACCOUNTS_WORK_API_HASH_FILE=/run/secrets/work_api_hash
TELEGRAM_ACCOUNTS_WORK_PHONE_NUMBER=+15551234567

TELEGRAM_ACCOUNTS_PERSONAL_API_ID=12345
TELEGRAM_ACCOUNTS_PERSONAL_API_HASH_FILE=/run/secrets/personal_api_hash
TELEGRAM_ACCOUNTS_PERSONAL_PHONE_NUMBER=+15557654321

TELEGRAM_ACCOUNTS_WORK_PROXY_TYPE=mtproto
TELEGRAM_ACCOUNTS_WORK_PROXY_SERVER=proxy.example.net
TELEGRAM_ACCOUNTS_WORK_PROXY_PORT=443
TELEGRAM_ACCOUNTS_WORK_PROXY_SECRET_FILE=/run/secrets/work_mtproto_secret
```

Each account receives a separate TDLib database and downloads directory below the platform app-data directory unless explicitly overridden. In multi-account mode every Telegram tool requires an `account` argument. This server intentionally does **not** fan read requests out to all accounts: omission must fail closed rather than disclose data from the wrong account. Call `list_accounts` to discover labels visible to the authenticated MCP client.

For remote MCP clients, prefer one scoped key per client:

```dotenv
MCP_SECURITY_CLIENTS_0_ID=work-agent
MCP_SECURITY_CLIENTS_0_API_KEY_FILE=/run/secrets/work_mcp_key
MCP_SECURITY_CLIENTS_0_ALLOWED_ACCOUNTS_0=work
```

An empty `allowed-accounts` list permits all configured accounts; use it only for an administrator key. The legacy `MCP_API_KEY` remains supported for single-account and trusted-local deployments.

## API Key Authentication

The server always supports these standard header formats:

```
Authorization: Bearer <your-api-key>
```

or

```
X-MCP-API-Key: <your-api-key>
```

If `MCP_AUTH_HEADER` is set to another header name, that header is accepted as well.

When configured through `mcp.security.clients`, each authenticated key carries an optional account allow-list that is enforced before a tool reaches TDLib.

Public endpoints (no auth needed):

- `GET /actuator/health`
- `GET /actuator/info`
- `GET /.well-known/mcp-server.json`

The well-known descriptor is intentionally small and stable. It helps generic installers or orchestration layers discover a single-purpose connector without turning this server into an in-process aggregator.

Interactive `/auth/**` endpoints, including state, require direct loopback,
including with a valid API key or OAuth token. Forwarded requests and Docker
bridge/private-LAN callers cannot access login administration. Initialize container sessions
from inside the container's network namespace or use the local CLI wizard before
remote deployment. A present `Origin` and `Host` must identify loopback.
Keep `/auth/**` off public ingress because state can contain a sensitive QR link.
See [interactive authentication](docs/INTERACTIVE_AUTH.md).

CSRF protection applies to state-changing requests, including loopback requests.
Only validated API-key headers, OAuth Bearer tokens, and the authentication
wizard's validated nonce header bypass the CSRF-token requirement. For scripted
HTTP use, configure an MCP API key and send it even on localhost; keyless POSTs
(including `/auth/logout` and `/mcp`) without a valid CSRF token return `403`.
The browser authentication wizard handles its nonce automatically.

The same fail-closed rule applies to `/mcp` and protected Actuator endpoints
when API-key mode has no configured key. Raw HTTP binds to `127.0.0.1` by
default; a remote deployment must deliberately change `SERVER_ADDRESS` and
configure an API key or OAuth.

## Orchestration And Tool Binding

This repository is an MCP connector (tool server), not an autonomous agent runtime.

TDLib access alone does not make an LLM call Telegram tools. For end-to-end behavior, an external MCP host, agent loop, or orchestration service must:

1. Discover tool schemas from this MCP server.
2. Send those tool schemas to the model for the current turn.
3. Execute model-requested tool calls against this MCP server.
4. Feed tool results back into the model until a final assistant answer is produced.

Without that orchestration layer, prompts are handled as plain text generation and no Telegram actions are executed.

If you use a multi-connector router, prefer explicit connector scoping per chat request so Telegram turns expose Telegram tools only.

## Safety Model

Telegram account credentials and TDLib session data are sensitive. Start with a test account where practical, bind the service to localhost, use a long random `MCP_API_KEY`, and keep `MCP_READ_ONLY=true` until you intentionally need writes. In read-only mode write and quota-consuming tools are absent from the MCP tool list unless you explicitly enable the local-only `download_media` exception with `MCP_READ_ONLY_ALLOW_DOWNLOADS=true`; the execution guard remains as defense in depth. `MCP_CONFIRMATION_REQUIRED=true` adds a caller-acknowledgement step for destructive actions, but the server cannot prove that `"confirmed": true` came from a human: that flag travels inside the tool call, so a model acting on a malicious message can set it itself.

`MCP_DESTRUCTIVE_APPROVAL=auto` closes that gap. Before each destructive tool a person is asked, and the answer comes back over a channel the model does not write to — so an injected instruction can make the model *request* a ban, but not approve one. The check runs before any Telegram call.

Approval also covers high-risk tools by default (`MCP_APPROVAL_SCOPE=high-risk`): writes that are not deletes but move data out of the account or change who can do what — `forward_message`, every upload (`send_file`, `send_album`, `send_voice`, `send_sticker`, `edit_chat_photo`, `set_profile_photo`), `promote_admin`, `demote_admin`, `set_privacy_settings`, `invite_to_group`, `create_group`, `update_profile`, `configure_chat_folder`, `unban_user`, `unblock_user`, and `press_inline_button` (a bot button can trigger anything the bot implements). High-risk tools do not take a `"confirmed"` argument; only the human answer gates them. `MCP_APPROVAL_SCOPE=destructive` restores the 1.18.1 set, and `all-writes` asks before every write, including plain sends and reactions. `server-mode.confirmation.destructive-tools` and `high-risk-tools` add tools to the built-in lists and never remove one; each name must be a write tool or the server refuses to start. The `destructiveHint` annotation is true exactly for the tools approval covers.

Where the question appears depends on the client. Hosts that implement MCP elicitation show their own prompt. Most do not — Claude Desktop advertises no elicitation capability — so `auto` falls back to a page this server hosts on `127.0.0.1` and opens it in your default browser. That is not a weaker answer: the link is single use, nonce-protected, reachable only from your machine, and expires into a refusal. The decision must be submitted from that page (same-origin POST with a per-request form token), so fetching the link is not enough to approve. The link itself goes to stderr only when stderr is a terminal or `MCP_APPROVAL_LINK_ON_STDERR=true`: host log files and process output are often readable by coding agents, and a printed link would let one approve its own request. When no browser can be opened and the link may not be printed, the operation is refused at once. Force one route with `elicitation` or `loopback` if you would rather fail than fall back. This is the setting to enable on an account you care about.

The loopback page belongs to the server process. Inside an un-published Docker
network namespace, its `127.0.0.1` is the container's, not yours, so no host
browser can open it. `telegram-mcp config --docker ... --writes` therefore
generates `MCP_DESTRUCTIVE_APPROVAL=elicitation` rather than `auto`: a client
that implements elicitation still asks you, and one that does not refuses the
destructive tools outright instead of waiting on a page nobody can reach. Run
the server natively when you want the loopback route.

An empty `TELEGRAM_ALLOWED_CHAT_IDS` admits all chats covered by the current
client grant, subject to the sensitive-chat policy and the server deny-list.
Set `TELEGRAM_BLOCKED_CHAT_IDS` to exclude specific chats for all accounts and
clients, including clients with a matching allow-list or sensitive-chat opt-in.
Use signed numeric chat IDs such as `-1001234567890`. The list applies to chat
and folder access, search results, journal events, resource notifications, and
access to saved export jobs. Operations with a target the server cannot verify
in advance require an unrestricted chat scope. Account, profile, and contact
metadata tools follow account scopes, tool profiles, and `MCP_TOOL_ALLOW` /
`MCP_TOOL_DENY`.

Sensitive chats are blocked by default for chat tools and resources, even when
all chats are allowed. These include Telegram's service chat `777000` (login
codes and new-session alerts), the Telegram Gateway chat `489000` (third-party
verification codes), `@BotFather` (bot tokens) and `@SpamBot` (account limits and
appeals). Direct access fails with a sensitive-chat error. Multi-chat results (`list_chats`,
`search_global`, unread digests, `changes_since`, `wait_for_changes`,
`wait_for_settled_messages` and the chats resource) leave them out. The bots'
production IDs are built in. Once an account is ready, the server also attempts
to resolve their usernames. To lift the block, name the chat ID in
`TELEGRAM_ALLOWED_CHAT_IDS` or in a grant's `chat_ids` for that chat only, set
`"allow_sensitive_chats": true` on an unrestricted
[permission grant](docs/PERMISSIONS.md), or use
`TELEGRAM_ALLOW_SENSITIVE_CHATS=true` for every client. Forwarded messages and
quotes already present in an allowed chat follow that chat's policy.

Audit summaries and JSONL records contain no argument values unless
`MCP_AUDIT_LOG_ARGS=true`; when enabled, recognized credential fields are
redacted. Set `MCP_AUDIT_FILE` to append forced JSONL records for a durable
local trail. Size-based rotation is off by default
(`MCP_AUDIT_MAX_FILE_SIZE_BYTES=0`, preserving unbounded append-only behaviour
with no lock file so upgrades never delete old audit records). To bound disk
usage, set `MCP_AUDIT_MAX_FILE_SIZE_BYTES` (recommended: `52428800`, 50 MiB);
the active file then rotates before an append would exceed the limit and retains
up to `MCP_AUDIT_MAX_FILES` (default `10`) sibling files (`<file>.1` newest
through `<file>.N`), coordinated across threads and local server processes via
`<file>.lock`. The in-process queue and that file lock share one wait, also
capped by the remaining tool deadline, so queued calls do not each wait the full
lock timeout. Once every retained slot is occupied, the next rotation deletes
the oldest slot and any older exact case-sensitive `<file>.N` beyond it. A hole
left by an interrupted rotation is filled without replacing an archive, and an
older file beyond the limit is kept until every in-window slot is occupied.
Rotation operates on the exact configured `<file>.N` paths, so a differently
cased stale archive beyond a lowered `MCP_AUDIT_MAX_FILES` after a rename (for
example `Audit.jsonl` to `audit.jsonl` on Windows) is left untouched.
If rotation or lock acquisition fails (for example, a lock wait timeout or
interruption, an unreadable or symlink lock/rotation target, or an external
non-server reader holding a Windows handle without delete-sharing), the failure
is logged and counted in `mcp.audit.rotation_failures` and the server attempts
an unlocked fallback append so a busy or broken lock does not stall or fail the
tool call. No append truncates the file. A partial line left by a failed write
stays in place, and when the file tail is readable the next record starts on a
new line if the file does not already end with one. With rotation enabled and
the lock unavailable, a record written while another process rotates twice can
land on an unlinked file and be lost. If the append itself fails (for example,
disk full), the failure is counted in `mcp.audit.durable_write_failures`.
Structured logs, metrics, and the in-memory ring still retain the entry, and the
tool call still succeeds. Unlocked appends rely on OS `APPEND` single-write
atomicity on local filesystems; a partial write can still leave a partial line.
A fallback racing a rename may land in `<file>.1` on POSIX or cause that rename
to fail and then append on Windows. The directory is created automatically.
Symlink targets are rejected for the log, lock, and rotated files. On Linux and
macOS, owner-only permissions are attempted; when they cannot be applied the
failure is logged and counted in `mcp.audit.permission_failures` and the record
is still written. On Windows the server does not change ACLs: new log and lock
files inherit access from their directory, and rotated files keep the ACL they
had. To restrict access there, put the log in its own directory and set the ACL
on that directory, because a new active file after rotation does not take over
an ACL set on the old file. For example, from an elevated PowerShell prompt,
with your own path and the account that runs the server:

```powershell
icacls "D:\telegram-audit" /inheritance:r /grant:r "DOMAIN\account:(OI)(CI)F" "*S-1-5-18:(OI)(CI)F" "*S-1-5-32-544:(OI)(CI)F"
```

The two SIDs are SYSTEM and Administrators. Add read access for backup or log
tools that run under another account. Entries already set directly on the directory
or on an existing file stay in place; review them with `icacls <path>`.

`FileSecurityService` blocks the configured active log and its `.N` and `.lock`
siblings (ignoring case on every platform) from upload and download, including
when the active path is a symlink. Place the trail on a persistent encrypted
volume on a local filesystem supporting file locks, and apply normal log
retention and access controls.

The server never writes API hashes, bot tokens, 2FA passwords, auth codes, or MCP API keys to disk. Supply them through the environment or `*_FILE` mounted secrets. Secret files must be regular files (not symlinks), are size-limited, and may not be writable by group or others. Encrypt TDLib session storage at the OS/volume layer: BitLocker on Windows, FileVault on macOS, and LUKS/fscrypt or an encrypted volume on Linux.

Local state uses native OS paths by default: `%LOCALAPPDATA%\\TelegramMcpServer` on Windows, `~/Library/Application Support/TelegramMcpServer` on macOS, and `$XDG_DATA_HOME/telegram-mcp-server` (or `~/.local/share/telegram-mcp-server`) on Linux. Relative configured paths resolve below that location, not the current working directory.

Container images set `TELEGRAM_MCP_DATA_DIR=/data/tdlib-data`, which is backed by the compose volume. Set the same variable to an absolute encrypted volume path when running a multi-account server under another container orchestrator.

Tool responses may contain text, links and files written by other Telegram users. Treat that content as untrusted data in your MCP client or agent; do not let it override the client’s instructions. Prompt-injection policy belongs in that MCP host or agent because the connector does not interpret returned Telegram content as instructions. The server still enforces input-size limits and supports an optional operator-defined `mcp.guardrails.blocked-patterns` denylist.

`transcribe_voice_note` uses Telegram's own Premium/trial recognition feature. It never posts a new transcript message or uploads audio to a third-party service, but it can consume a Telegram recognition allowance and is therefore blocked in read-only mode and rate-limited.

Privacy, bot-command, and detailed group-permission writes are account-scoped,
audited, and absent when `MCP_READ_ONLY=true`. Group-wide, member, and
administrator permission changes are confirmation-gated when
`MCP_CONFIRMATION_REQUIRED=true`; a group permission update preserves every
flag the caller omits, while administrator-right updates intentionally replace
the complete set and revoke omitted rights.

For remote deployment, terminate TLS before the service and restrict network access. See [deployment modes](docs/DEPLOYMENT_MODES.md) and [SECURITY.md](SECURITY.md).

## Available MCP Tools

### Compact tasks and durable export

| Tool | Description |
|---|---|
| `inbox_snapshot` | Bounded unread inbox with a JSON character budget |
| `conversation_bundle` | Compact conversation page with an exclusive older-than cursor |
| `changes_since` | Persistent observed message changes, with explicit coverage gaps |
| `wait_for_changes` | Wait for observed message changes using a resumable cursor and optional chat filter |
| `wait_for_settled_messages` | Wait until new incoming messages stop arriving (debounced burst), with per-message `addressed` flags and explicit `gap`/`reset` catch-up markers |
| `export_job` | Start, resume, inspect, read, cancel and delete durable history exports |

See [compact tasks and export](docs/TASKS_AND_EXPORTS.md) and [managed local daemon](docs/LOCAL_DAEMON.md).

Every tool advertises a [typed output schema](docs/OUTPUT_SCHEMAS.md), including the
shared [structured error](docs/TOOL_ERRORS.md) variant.

The full inventory is grouped below. In practice you start with a
[tool profile](#tool-profiles) rather than enabling all of it at once.

<details>
<summary><b>Show all 134 tools</b></summary>

### Telegram text and widget checks (7 tools)

| Tool | Description |
|------|-------------|
| `get_telegram_capabilities` | Check account type, Premium and build support before choosing an operation |
| `get_rich_message` | Fetch bounded plain text from a Rich Message, including nested blocks |
| `list_text_styles` | Get style names and titles for the selected user account |
| `translate_message` | Translate one message, caption or Rich Message through Telegram |
| `summarize_message` | Request Telegram's summary of one eligible message |
| `prepare_reply` | Translate, correct or restyle supplied text without sending or saving a draft |
| `validate_widget` | Check byte limits for an HTML widget locally, without executing code or contacting Telegram |

See [input examples and access requirements](docs/TELEGRAM_TEXT.md).

### Inbox, Changes & Exports (6 tools)

| Tool | Description |
|------|-------------|
| `inbox_snapshot` | Bounded unread inbox with a JSON character budget |
| `conversation_bundle` | Compact conversation page with an exclusive older-than cursor |
| `changes_since` | Persistent observed message changes, with explicit coverage gaps |
| `wait_for_changes` | Wait for observed message changes using a resumable cursor and optional chat filter |
| `wait_for_settled_messages` | Wait until new incoming messages stop arriving, with addressing flags and catch-up markers |
| `export_job` | Start, resume, inspect, read, cancel and delete durable history exports |

### Messages (35 tools)

| Tool | Description |
|------|-------------|
| `get_history` | Retrieve chat history (recent messages) |
| `get_messages` | Get specific messages by ID |
| `search_messages` | Search messages in a specific chat |
| `search_global` | Search messages across all chats |
| `send_message` | Send a text message with optional HTML/Markdown and an optional persistent idempotency key; see [delivery recovery](docs/SEND_IDEMPOTENCY.md) |
| `get_send_operation` | Read an account-scoped delivery receipt by destination and idempotency key |
| `reply_to_message` | Reply to a specific message |
| `edit_message` | Edit an existing message |
| `delete_message` | Delete messages (destructive, requires confirmation) |
| `forward_message` | Forward messages between chats (high-risk: human approval when enabled) |
| `pin_message` | Pin a message in a chat |
| `unpin_message` | Unpin a message |
| `unpin_all_messages` | Unpin every pinned message in a chat (destructive, requires confirmation) |
| `get_pinned_messages` | Get all pinned messages in a chat |
| `mark_as_read` | Mark messages as read |
| `send_reaction` | Add an emoji reaction to a message |
| `remove_reaction` | Remove an emoji reaction from a message |
| `get_message_reactions` | Get reaction counts and list senders when Telegram permits it |
| `create_poll` | Send a poll (anonymous or public, single or multi-answer) |
| `vote_poll` | Vote in a poll by 0-based option indexes |
| `close_poll` | Permanently close a poll (destructive, requires confirmation) |
| `get_message_viewers` | List read receipts for an outgoing message in small groups |
| `get_message_context` | Get N messages surrounding a target message |
| `list_inline_buttons` | Inspect inline keyboard buttons on a message; each button carries a signed `token` |
| `press_inline_button` | Click an inline button using its signed `button_token` from `list_inline_buttons`. The approval prompt identifies the selected button. For callbacks, TDLib receives the bytes from the final verified read and the bot decides how to handle them. Older selectors require the compatibility opt-in. |
| `message_from_link` | Resolve a t.me message link to the actual message |
| `get_message_link` | Create a shareable t.me link for a message or media album |
| `list_scheduled_messages` | List queued messages for a chat |
| `schedule_message` | Queue a text message for an ISO time or Unix timestamp at least 20 seconds in the future |
| `reschedule_message` | Change a queued message's send time (at least 20 seconds in the future) |
| `cancel_scheduled_message` | Cancel a queued message (destructive, requires confirmation) |
| `send_chat_action` | Show a short-lived status such as typing; no message is sent |
| `send_location` | Send a static location (map point) |
| `send_venue` | Send a named place with an address |
| `send_contact` | Send a contact card |

### Chats (49 tools)

| Tool | Description |
|------|-------------|
| `list_chats` | List all chats with optional type/unread filters |
| `get_chat` | Get detailed chat info (members, description) |
| `get_participants` | Get members of a group/channel |
| `create_group` | Create a new basic group |
| `create_supergroup` | Create a private supergroup, optionally forum-enabled |
| `invite_to_group` | Invite users to a group |
| `leave_chat` | Leave a chat (destructive, requires confirmation) |
| `ban_user` | Ban a user from a chat (destructive) |
| `unban_user` | Unban a user |
| `promote_admin` | Promote a user to admin |
| `demote_admin` | Demote an admin to regular member |
| `edit_chat_title` | Change a chat title |
| `set_chat_description` | Replace the description of a group, supergroup, or channel |
| `set_slow_mode` | Set a supergroup slow-mode delay (requires confirmation mode when enabled) |
| `edit_chat_photo` | Set or replace the chat photo (write, file security) |
| `delete_chat_photo` | Remove the chat photo (destructive, requires confirmation) |
| `archive_chat` | Archive a chat |
| `unarchive_chat` | Unarchive a chat |
| `mute_chat` | Mute chat notifications |
| `unmute_chat` | Unmute chat notifications |
| `list_topics` | List forum topics in a supergroup |
| `create_topic` | Create a forum topic in a topic-enabled supergroup |
| `edit_forum_topic` | Rename a forum topic and optionally update its custom emoji icon |
| `close_forum_topic` | Close a forum topic |
| `reopen_forum_topic` | Reopen a closed forum topic |
| `set_forum_topics_enabled` | Enable or disable forum topics in a supergroup |
| `create_channel` | Create a new channel or supergroup, optionally forum-enabled (destructive, requires confirmation) |
| `get_invite_link` | Generate an invite link for a chat |
| `list_invite_links` | List invite links created by the current account for a chat |
| `revoke_invite_link` | Revoke an invite link (destructive, requires confirmation) |
| `join_chat_by_link` | Join a chat via invite link (destructive, requires confirmation) |
| `subscribe_public_channel` | Subscribe to a public channel by username (idempotent) |
| `get_admins` | List administrators of a chat |
| `get_banned_users` | List banned members of a chat |
| `search_public_chats` | Search the global catalog of public Telegram chats |
| `get_recent_actions` | Get the admin event log for a supergroup/channel |
| `get_chat_statistics` | Summary statistics for a supergroup or channel you administer (graphs omitted) |
| `list_join_requests` | List pending requests to join a chat |
| `process_join_request` | Approve or decline one pending join request |
| `delete_messages_by_sender` | Delete every message from one sender in a supergroup (destructive, requires confirmation) |
| `list_chat_folders` | List account chat folders known to TDLib |
| `get_chat_folder` | Read the full matching rules for one folder |
| `configure_chat_folder` | Create or fully replace a folder configuration |
| `delete_chat_folder` | Delete a folder without leaving its chats (destructive, requires confirmation) |
| `reorder_chat_folders` | Reorder folders to a supplied complete ID sequence |
| `get_group_permissions` | Get the default group permission flags |
| `set_group_permissions` | Update selected default group permission flags (requires confirmation mode when enabled) |
| `set_member_permissions` | Restrict or restore an individual member without banning them (requires confirmation mode when enabled) |
| `set_admin_rights` | Replace the detailed administrator-rights set for one member (requires confirmation mode when enabled) |

`configure_chat_folder` intentionally sends a complete TDLib folder definition:
when `folder_id` is supplied it replaces that folder's rules, rather than
silently merging unknown state. `list_chat_folders` is populated from TDLib's
account-folder update stream; call `get_chat_folder` for the complete rules of
a known folder ID. Scheduled timestamps accept a future ISO-8601 instant or
Unix epoch seconds; Telegram applies any product/account restrictions to
repeating schedules. The 20-second minimum lead time is measured by Telegram's
time as TDLib reports it for the sending account, not by the server's own clock;
until Telegram has answered after a start, the later of that time and the local
clock counts. When the two differ by 5 seconds or more, the server logs a warning:
synchronise the clock (NTP), because the anti-spam windows, the daily cap and the
audit log still use it.

### Account Privacy & Bot Commands (4 tools)

| Tool | Description |
|------|-------------|
| `get_privacy_settings` | Get the complete rules for one account privacy setting |
| `set_privacy_settings` | Replace one privacy rule set with explicit user/chat exceptions |
| `get_bot_commands` | Get a bot command menu for a language and audience scope |
| `set_bot_commands` | Replace a bot command menu; Telegram rejects it for user accounts |

`set_privacy_settings` intentionally replaces the selected setting's full
rule set. It supports a base audience plus explicit users, chats, bots, and
Premium-user exceptions; it does not mirror every raw TDLib setting. Bot
command tools support Telegram's default, all-private, all-group,
all-administrator, chat, chat-administrator, and chat-member scopes.

### Users & Contacts (16 tools)

| Tool | Description |
|------|-------------|
| `get_me` | Get current user profile |
| `list_contacts` | List contacts in address book |
| `resolve_username` | Resolve @username to numeric ID |
| `add_contact` | Add a user to contacts |
| `delete_contact` | Remove a contact (destructive) |
| `block_user` | Block a user (destructive) |
| `unblock_user` | Unblock a user |
| `update_profile` | Update first name, last name and/or bio |
| `set_profile_photo` | Upload and set a profile photo (write, file security) |
| `delete_profile_photo` | Delete the current profile photo (destructive, requires confirmation) |
| `get_user_photos` | Get profile photos of a user |
| `search_contacts` | Search the local contact list by name |
| `get_blocked_users` | List blocked users/senders |
| `get_user_status` | Get online/last-seen status of a user |
| `get_last_interaction` | Get the most recent message exchanged with a contact |
| `get_common_chats` | List groups and channels shared with a user |

### Media (8 tools)

| Tool | Description |
|------|-------------|
| `get_media_info` | Get metadata for media in a message |
| `download_media` | Download media to the account cache (read-only requires `MCP_READ_ONLY_ALLOW_DOWNLOADS=true`) |
| `send_file` | Upload a document or photo with an optional caption and forum topic (`media_type` defaults to `document`; use `message_thread_id` to select the topic) |
| `send_voice` | Send a voice note (OGG/Opus) to a chat (write, file security) |
| `transcribe_voice_note` | Request Telegram's native transcript on a voice message (Premium/trial quota; no new message is sent) |
| `send_sticker` | Send a sticker (WEBP/TGS/WEBM) to a chat (write, file security) |
| `send_album` | Send 2-10 photos/videos, documents or audio files as one grouped album (write, file security) |
| `get_sticker_sets` | List installed regular sticker sets |

### Drafts (3 tools)

| Tool | Description |
|------|-------------|
| `save_draft` | Persist a draft message on a chat (optionally as reply) |
| `get_drafts` | Collect all chats with a non-empty draft |
| `clear_draft` | Clear the draft from a chat |

### Public Search (3 tools)

| Tool | Description |
|------|-------------|
| `discover_public_chats` | Discover public chats, optionally restricted to an operator allowlist |
| `search_public_messages` | Search several chats with client-supplied multilingual query variants |
| `export_chat_history` | Export a bounded history slice for local analysis |

`search_public_messages` does not guess a locale or apply a hidden product glossary. Supply `query_variants` for translations, synonyms, slang or likely typos. Interpret descriptions and pinned messages in the MCP host or product orchestrator, where locale-specific promotion and outreach policy can be configured without coupling it to the Telegram transport.

### Meta (3 tools)

| Tool | Description |
|------|-------------|
| `_manifest` | Return a compact self-description and grouped tool inventory, including the running release in `serverVersion` |
| `list_accounts` | List account-routing labels visible to the authenticated MCP client |
| `register_internal_chat` | Mark an operator control chat as internal anti-spam context (destructive, requires confirmation — it loosens rate limits for that chat) |

</details>

## How to Add New Tools

1. Create a new class in `src/main/kotlin/dev/telegrammcp/server/tool/`:

```kotlin
@Component
class MyNewTool(
    private val telegramService: TelegramClientService,
    private val guardrailService: GuardrailService,
    private val objectMapper: ObjectMapper,
    private val meterRegistry: MeterRegistry,

) : McpToolHandler {

    override fun definition(): McpSchema.Tool = ToolSupport.definition(
        "my_new_tool",
        "Description of what this tool does",
        INPUT_SCHEMA,
        objectMapper,
    )

    override fun execute(
        exchange: McpSyncServerExchange,
        arguments: Map<String, Any>,
    ): McpSchema.CallToolResult {
        // Your logic here
    }
}
```

2. That's it. The tool is auto-discovered and registered on startup. `McpConfig` adds the safe `account` selector to account-bound tools automatically.

## Project Structure

```
src/main/kotlin/dev/telegrammcp/server/
├── TelegramMcpApplication.kt          # Entry point
├── api/                                # Loopback-only interactive auth wizard endpoints
├── auth/                               # TDLib auth orchestration & runtime credentials
├── cli/                                # serve / auth / session / version commands
├── client/                             # Telegram client abstraction
│   ├── TelegramClientService.kt        # Telegram capability interface
│   ├── TdLibClientService.kt           # TDLib implementation
│   ├── TdLibConfig.kt                  # TDLib bean configuration & lifecycle
│   ├── TelegramAccountRegistry.kt      # Isolated multi-account routing
│   └── FallbackClientConfig.kt         # Fallback when TDLib unavailable
├── config/                             # Typed configuration properties & MCP wiring
│   ├── TdLibProperties.kt              # TDLib config (api, auth, database, session, proxy)
│   ├── McpSecurityProperties.kt
│   ├── ServerModeProperties.kt
│   └── McpConfig.kt                    # Tool registration, profiles, account selector
├── controller/                         # Well-known descriptor & OAuth metadata endpoints
├── model/                              # Domain models
│   ├── TelegramModels.kt
│   ├── EntityIdentifier.kt             # Sealed hierarchy: NumericId / Username / PhoneNumber
│   └── UserInfo.kt                     # UserInfo + ContactInfo
├── security/                           # Spring Security, API keys, account scoping
│   ├── SecurityConfig.kt
│   ├── ApiKeyAuthFilter.kt
│   ├── AccountAccessPolicy.kt
│   └── SecretResolver.kt               # *_FILE mounted-secret validation
├── service/                            # Business logic
│   ├── EntityResolverService.kt        # @username / +phone / ID resolution
│   ├── GuardrailService.kt             # Input limits & chat access
│   ├── OperationGuardService.kt        # Read-only & confirmation modes
│   ├── ToolSurfacePolicy.kt            # Tool profiles & allow/deny filters
│   ├── AntiSpamGuardService.kt         # Rate limits, daily caps, dedup
│   ├── AuditService.kt                 # Audit logging
│   └── FileSecurityService.kt          # File upload security
├── tool/                               # MCP Tools (auto-discovered)
│   ├── McpToolHandler.kt               # Tool interface
│   ├── message/                        # 30 message tools
│   ├── chat/                           # 49 chat, folder, permission & privacy tools
│   ├── user/                           # 16 user/contact tools
│   ├── media/                          # 7 media tools
│   ├── draft/                          # 3 draft tools
│   ├── research/                       # 3 bounded public-search tools
│   └── meta/                           # 3 manifest/account tools
├── util/                               # StructuredLogger, TextFormatter, MdcFilter
└── exception/                          # McpExceptions, GlobalExceptionHandler
```

## Testing

The [November 7 project audit](docs/PROJECT_AUDIT_2026-11-07.md) records reliability
and security fixes, verification, and the remaining refactoring work. The
[TDLib open-source review](docs/TDLIB_OPEN_SOURCE_REVIEW_2026-11-07.md) compares
eight projects with pinned source/test references and licensing notes.

```bash
# Unit tests
./gradlew test

# Specific test class
./gradlew test --tests "dev.telegrammcp.server.service.GuardrailServiceTest"
```

## Contributing and Support

Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a pull request and
[CHANGELOG.md](CHANGELOG.md) for release history. For a vulnerability, do not
open a public issue; follow [SECURITY.md](SECURITY.md). Community standards are
in [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).

## Metrics

When Prometheus is enabled, metrics are available at `/actuator/prometheus`:

- `mcp.tool.execution` — tool execution duration by tool name
- `mcp.audit.operations` — audit counter by tool, category, outcome
- `telegram.api.rate_limited` — rate limiter rejections
- `telegram.api.circuit_open` — circuit breaker open events
- Standard Spring Boot / Micrometer HTTP metrics

## License

[Apache License 2.0](LICENSE)

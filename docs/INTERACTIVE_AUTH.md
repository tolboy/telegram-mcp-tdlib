# Interactive Telegram Authentication

The preferred local first-run flow is the explicit CLI wizard:

```bash
telegram-mcp auth --account default --method qr
```

It starts a temporary nonce-protected loopback page, renders QR data locally,
and exits after TDLib persists the session. The server also exposes the
underlying `/auth/**` API for trusted launcher integrations.
Credentials are held in memory; TDLib persists only its normal account session
under the configured data directory.

The standalone CLI accepts a named account label. The long-running server's
`/auth/**` API remains limited to the default single-account setup so it cannot
replace an already running isolated account registry.

If `default` was started from server configuration, `POST /auth/credentials` and
`POST /auth/request-qr` answer `409 Conflict` with
`state: "configured_account_active"` and leave its client running. To sign that
account in, stop the server, run the CLI wizard above and start the server
again. To use other API credentials, change the configuration and restart.

## Network boundary

- All `/auth/**` endpoints, including state, require a request arriving directly
  from IPv4 or IPv6 loopback. A valid MCP API key or OAuth token does not grant
  remote login administration or access to QR tokens and password hints.
- A present `Origin` and `Host` must also identify loopback; duplicate headers
  are rejected. Keep `/auth/**` off public ingress and use MCP tools for ordinary
  remote client access.
- Requests with forwarding headers are not direct loopback, including when a
  reverse proxy connects from `127.0.0.1`. For a container, run authentication
  inside its network namespace or initialize the persisted session with the
  standalone local CLI wizard before starting the remote MCP deployment.
- Do not expose the auth endpoints to the public internet. Terminate TLS before
  any non-local HTTP hop.

This deliberately does not trust all RFC1918 addresses: another container or
LAN device is not the same security principal as the local process.

For direct HTTP POSTs in this guide, configure an MCP API key and include
`Authorization: Bearer <key>` or `X-MCP-API-Key: <key>`, including on localhost.
Keyless POSTs require a valid Spring CSRF token and otherwise return `403`.
These POSTs must also be direct loopback; a header key does not override that
network boundary. The standalone browser authentication wizard supplies its validated nonce header
automatically and does not need an additional CSRF token.

## QR login

Submit the Telegram application credentials without a phone number:

```powershell
$baseUrl = 'http://127.0.0.1:8080'
$headers = @{ Authorization = "Bearer $env:MCP_API_KEY" }
$credentials = @{
  apiId = [int]$env:TDLIB_API_ID
  apiHash = $env:TDLIB_API_HASH
} | ConvertTo-Json

Invoke-RestMethod -Method Post -Uri "$baseUrl/auth/credentials" `
  -Headers $headers -ContentType 'application/json' -Body $credentials
Invoke-RestMethod -Method Post -Uri "$baseUrl/auth/request-qr" -Headers $headers
Invoke-RestMethod -Uri "$baseUrl/auth/state" -Headers $headers
```

Poll `GET /auth/state` until it returns `waitingQr`. The `qrLink` value is a
sensitive, short-lived `tg://` login link. Render it with a trusted local QR
tool and scan it from Telegram on another device, or open it directly with a
locally installed Telegram client. Never paste the link into a public QR
website, log, issue, or chat.

TDLib refreshes expired QR links through the same state endpoint. Continue
polling until the state becomes `ready`. The interim `verifyingAccount` state
means TDLib has signed in and the server is preparing the client or checking
the configured account identity.

## Phone and code login

Include `phoneNumber` when submitting credentials:

```json
{
  "apiId": 12345,
  "apiHash": "your-api-hash",
  "phoneNumber": "+1234567890"
}
```

When `GET /auth/state` returns `waitingCode`, submit:

```json
POST /auth/submit-code
{ "code": "12345" }
```

If it returns `waitingPassword`, submit the Telegram 2FA password:

```json
POST /auth/submit-password
{ "password": "your-2fa-password" }
```

Do not save the code or password in shell history. Prefer an interactive local
client that reads them as secrets.

## Logout

`POST /auth/logout` applies to an interactively authenticated `default` account
(or the standalone auth wizard). It stops live Telegram access immediately
(resetting the active TDLib delegate and failing any expected-account
verification gate; previously exported local files/pages on disk, such as saved
`export_job` pages when no expected-account gate is configured, are not removed
and remain readable). It then sends `TdApi.LogOut` and waits up to a bounded
timeout (7 seconds) for both `LogOut` returning `Ok` and TDLib's
`AuthorizationStateClosed` before scheduling TDLib client factory teardown
asynchronously on the lifecycle thread (strictly serialized before any next
login build):

- **TDLib completed logout (`200 OK`, `state: "loggedOut"`, `logoutOutcome: "completed"`):**
  TDLib returned `Ok` for `LogOut` and reached `AuthorizationStateClosed`.
  Because TDLib does not expose a stronger remote-revocation signal via
  `TdApi` (in rare double-failure cases TDLib can still close locally), you can
  verify active sessions in **Telegram > Settings > Devices** if you are
  revoking access.
- **Unconfirmed logout (`502 Bad Gateway` with `logoutOutcome: "failed"`, or
  `504 Gateway Timeout` with `logoutOutcome: "timedOut"`, `state: "logoutFailed"`):**
  live Telegram access has been stopped and factory teardown runs asynchronously
  (so the database lock may remain held briefly after the response), but TDLib
  did not finish logout cleanly (error, timeout, or interrupted request wait).
  The Telegram session may still be active on Telegram's servers; revoke it
  manually in **Telegram > Settings > Devices**.
- **In progress (`GET /auth/state` while logout is running):**
  `state: "loggingOut"`, `logoutOutcome: "pending"`.
- **No authenticated interactive session or login still in progress (`200 OK`,
  `state: "idle"`, `logoutOutcome: "cancelledLocally"`):** cancels any local
  interactive client, pending code/password challenge, or in-flight build
  promptly without sending `LogOut` or claiming logout completed.
- **Startup-configured `default` account (`409 Conflict`,
  `state: "configured_account_active"`):** when `default` was started from
  configured `tdlib.*` credentials rather than interactive `/auth/credentials`,
  `POST /auth/logout` rejects the request without touching its active delegate;
  stop the server or revoke the session in **Telegram > Settings > Devices**.

This server does not directly delete files on disk, but **TDLib itself deletes
its local session database and binlog as part of a completed `TdApi.LogOut`**
(while failed/timed-out logouts and pre-auth cancellations leave existing local
files in place). Do not rely on local TDLib session files surviving a completed
logout. For offline inspection or explicit local-state clearing, use the session
maintenance CLI documented in [SESSION_MAINTENANCE.md](SESSION_MAINTENANCE.md).

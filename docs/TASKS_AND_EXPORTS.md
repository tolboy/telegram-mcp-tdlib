# Compact tasks, persistent exports and changes

All six tools use the usual account selection, read permission, chat restrictions,
typed result envelope and untrusted-content normalization. They leave messages,
read receipts and media downloads untouched. `reader` exposes all six. `inbox`
exposes the five compact read and wait tools. `research` exposes conversation,
changes, both waits and export.

## Compact reads

- `inbox_snapshot {"limit":50,"max_chars":8000}` returns allowed unread chats
  from a bounded recent-chat prefix. `truncated=true` deliberately does not claim
  that this prefix is the whole inbox. Titles are shortened to 160 characters.
- `conversation_bundle {"chat_id":"self","limit":20,"max_chars":8000}` returns
  IDs, sender names, text snippets and media types. Pass `nextMessageId` back as
  `from_message_id` to read older messages. Snippets start at 500 characters and
  may shrink to fit the budget; `contentTruncated` marks shortened fields and
  Rich Messages that Telegram returned only in part.
  Use `get_messages` to retrieve a selected full message. A nonempty page is
  bounded (`truncated=true`), including when Telegram returns fewer than `limit`.
- `changes_since {"limit":100,"max_chars":8000}` returns observed change metadata.
  Pass `nextCursor` back as `cursor`; keep paging while `hasMore` is true.

`max_chars` (512–32000, default 8000) bounds the serialized **normalized data JSON**,
including escaping and its data-level metadata. It is not a token estimate or
a bound on the entire MCP transport frame, which also contains the envelope
and a text representation. Counts bound Telegram work independently of this budget.

## Wait for changes

`wait_for_changes` long-polls the same persistent journal as `changes_since`.
It does not poll Telegram history or mark messages read. For example:

```json
{"chat_id":"@example","timeout_seconds":20,"limit":100}
{"chat_id":"@example","cursor":"<nextCursor from previous result>","timeout_seconds":20,"limit":100}
```

Omitting `cursor` starts at the current journal tail, skipping earlier entries.
To process an existing backlog, first call `changes_since` and then pass its
`nextCursor`. The wait returns the existing change-page fields plus `timedOut`.
Always retain the returned `nextCursor`, including after a timeout or an empty
page. A normal timeout is a successful response with `timedOut=true`; the wait
can end earlier to leave time inside the overall tool-call deadline.

`timeout_seconds` is an integer from 0 to 30 (default 20); zero checks immediately.
`limit` is 1–200 (default 100) and bounds scanned metadata entries, not message
bodies. Optional `chat_id` is resolved and authorized before waiting. Without it,
the tool returns only chats permitted by the account's and caller's policies.
Filtered entries still advance the cursor, and unrelated activity does not
extend the timeout. Keep the same account and filters when resuming; changing
filters cannot recover entries already skipped by that cursor.

A coverage gap returns immediately with `gap=true`, even with a chat filter.
Reconcile history before continuing; this tool cannot guarantee that every new
Telegram message was observed. New messages, edits, content changes and permanent
deletions are included; events may repeat. Use `get_messages` to hydrate a returned
ID. Up to 25 waits can run concurrently per account; excess calls fail fast with
`TELEGRAM_BUSY`. Waiting consumes no Telegram request or send permits. Server
shutdown and interruption cancel waits and release their permits.

## Wait for a settled burst

`wait_for_settled_messages` is for agents that answer in a conversation. It
returns once new incoming messages have arrived and then the watched chats have
been quiet for `settle_seconds`, so a person who sends several messages in a row
wakes the agent once, after they finish. It reads the same journal and cursor
as `changes_since` and `wait_for_changes` and can make read-only TDLib requests
for chat and message details when classifying addressing.

```json
{"chat_id":"@example","settle_seconds":5,"timeout_seconds":25}
{"chat_id":"@example","cursor":"<nextCursor from previous result>","settle_seconds":5,"timeout_seconds":25}
{"addressed_only":true,"cursor":"<nextCursor>","timeout_seconds":25}
```

| Argument | Range (default) | Meaning |
|---|---|---|
| `cursor` | string | Resume point; omit to start at the journal tail (no backlog replay) |
| `chat_id` | ID or `@username` | Settle one conversation; resolved and authorized before waiting |
| `settle_seconds` | 0–20 (5) | Quiet time after the last incoming message; 0 returns as soon as one arrives |
| `timeout_seconds` | 0–30 (25) | Budget for polling, journal locks and message lookups. A value of 0 checks the durable journal immediately, with up to 250 ms for lookups on the first scan. The tool-call deadline can shorten either budget |
| `limit` | 1–200 (50) | Most messages per result |
| `addressed_only` | boolean (false) | Count only messages addressed to the account |

The result has a `status`:

| `status` | Meaning | What to do |
|---|---|---|
| `settled` | Messages arrived and the chats went quiet | Handle `messages`, keep `nextCursor` |
| `timed_out` | Nothing settled in time | Call again with `nextCursor` |
| `limit` | `limit` messages arrived before the chats went quiet | Handle them; call again at once when `hasMore` is true |
| `gap` | Coverage broke (`gapReasons`: `reconnect`, `overflow`, `write_failed`, `retention`, `unknown`) | Read every followed chat from your last handled message, then continue with `nextCursor` |
| `reset` | A session or the journal started over (`restart`, `session_accepted`, `journal_replaced`); `gap` is also true | Same catch-up as `gap` |

Each message carries `chatId`, `messageId`, `senderId`, `observedAt`,
`addressed` and `addressedBy` (`private_chat`, `mention`, `reply`); `chats`
summarizes them per chat. Messages carry no content; hydrate them with
`get_messages` or `conversation_bundle`. A message is addressed when it is in a
private or secret chat (not Saved Messages), mentions the account (an @username
of the account, a text mention of its user ID, or Telegram's own unread-mention
flag when no reply explains it), or replies to one of the account's messages in
the same chat. Classification reads the messages from TDLib (usually its local
database) only when new messages appear in visible chats; chats the caller may
not see are never looked up.

Semantics worth knowing:

- **`settled` requires a complete scan.** The confirming scan starts after
  the quiet window and all addressing lookups. It must reach the end of the
  journal with no pending writes for that account and require no additional
  lookups. A message observed during classification can extend the burst.
- **Quiet time comes from the journal timestamps.** A resumed cursor whose burst
  is already older than `settle_seconds` settles immediately.
- **A timeout never splits a burst.** If messages are still arriving when the
  call times out, it returns `timed_out` with no messages, `pendingMessages` > 0,
  and a `nextCursor` just before the burst, so the next call returns all of it.
- **Without `chat_id`, every visible chat must be quiet.** A busy group can keep
  the wait open; pass `chat_id`, or `addressed_only: true` so only messages
  addressed to the account count. `limit` guarantees progress either way.
- **Only incoming new messages form a burst.** Everything else is passed over
  and counted in `skippedChanges`, broken down in `skippedReasons`:
  `not_a_new_message` (edits, content changes, deletions), `outgoing`
  (including the account's own replies from another device), `message_gone`
  (deleted before classification), `not_addressed` (with `addressed_only`),
  `lookup_failed` and `behind_gap`. Use `changes_since` with its own cursor when
  you need the other changes.
- **Lookups are bounded and cannot poison the cursor.** Classification shares
  the wait's time budget. If it runs out, the call returns `timed_out` with
  `hasMore: true` and a `nextCursor` before the unclassified entries and any
  pending burst. If a lookup fails for one chat (the chat or its messages are
  gone, or the account lost access), that chat's messages are skipped as
  `lookup_failed` and the cursor moves past them. Failures that are not about one
  chat (a closed or stopped client, Telegram unavailable, flood wait, server
  errors) fail the call without moving any cursor.
- **No server-side state.** Progress lives only in the cursor, so several
  clients can wait on one account without taking each other's messages. The
  wait shares the 25-waits-per-account limit with `wait_for_changes`.
- **`gap` and `reset` return at once,** together with messages collected from
  earlier pages. Entries in the same page as the marker are not looked up (they
  are counted as `behind_gap`); the catch-up from history covers them. Causes are known for markers written by the running
  process; markers from another process or an earlier run report `unknown`.
- **Cursors belong to their account and filters.** Keep them separate when
  following multiple accounts. A well-formed cursor with a different journal
  epoch reports `journal_replaced` and resumes at the current journal's tail.

For a live regression against an authorized account, install
`scripts/requirements-mcp-client.txt` and `jsonschema`, then run:

```sh
python scripts/mcp-agent-features-smoke.py --url http://127.0.0.1:8080/mcp \
  --api-key-file /private/client-key --account personal --chat-id 123456 \
  --expected-user-id 654321
```

The default only reads metadata and waits. Add `--allow-send` only for a test
chat you control; it posts one tagged message, checks final-ID event delivery
and keyed replay, and attempts malformed HTML that must be rejected before
sending. `--voice-message-id` separately opts into Telegram's transcription
quota for an existing voice message. Reports omit keys and message bodies.

## Persistent history export

Use `export_job` with these arguments, retaining the returned `job.jobId`:

```json
{"action":"start","chat_id":"self"}
{"action":"resume","job_id":"<returned UUID>"}
{"action":"status","job_id":"<returned UUID>"}
{"action":"page","job_id":"<returned UUID>","page":0}
{"action":"cancel","job_id":"<returned UUID>"}
{"action":"delete","job_id":"<returned UUID>"}
```

Jobs are **pull-driven**. Each `resume` fetches at most 100 messages, commits a
page, then atomically advances its checkpoint. Continue until `COMPLETE` or a
reported `reason` requires attention. `PAUSED` means ready for another resume;
there is no unattended background worker. A short page is not exhaustion; an
empty history page is. Cursors request messages strictly older than the last
committed message. A nonadvancing cursor remains paused and is never silently
declared complete. Telegram failures leave the checkpoint unchanged.

`status` and repeated `resume` on completed jobs do not fetch Telegram history.
`page` reads a committed page by zero-based index. Cancellation is terminal but
retains saved pages; deletion removes the local job and its pages. Neither action
changes Telegram. Limits: 100 retained jobs per account/client and 10000 pages per
job. Delete old jobs when the limit is reached.

Jobs are scoped to the selected account and authenticated client identity.
Every operation rechecks current chat access, including reading old pages. A new
process with the same data directory, account label and identity can resume.
Changing between STDIO (`stdio`) and the default HTTP key (`mcp-client`) changes
ownership. Clients sharing that key share job ownership; use named client keys
for separate identities.

Exports capture accessible history **at each page fetch**, not an atomic snapshot
of Telegram. Later edits/deletions can change previously read messages; new
messages arriving above the initial cursor require a new read or reconciliation.
Media payloads are not exported. Process-crash recovery uses flushed files and
atomic replacement; power-loss durability depends on the filesystem. An
unacknowledged page may be fetched again after a crash before checkpoint commit.
Uncommitted page files are ignored and replaced on the next resume.

## Change journal coverage and storage

The TDLib runtime and interactive authentication runtime record new messages,
content changes, edits and permanent deletions. Records contain IDs, kind and
observation time, not message bodies. They describe **locally observed updates**;
Telegram may replay updates, so consumers must tolerate duplicates. Message
changes can be hydrated with `get_messages`; deleted messages may be unavailable.
Other updates (reactions, read receipts, chat properties) are outside this journal.

Recording never delays Telegram: TDLib delivers updates on the same thread as
every request result, so update handlers only enqueue (up to 20000 pending
records). A single background writer appends batches and flushes them to disk;
`changes_since` first waits briefly for records observed before the call.

Restart/reconnect markers, a full queue, a failed journal write and retention
loss produce `gap=true`. A marker is written after the loss it reports, so any
reader that continues past the loss sees it. Reconcile affected history when a
gap appears; offline deletions or other missed events cannot be reconstructed
reliably from this journal alone.
Each account retains its latest 10000 records. The cursor includes a journal
epoch; a cursor from another account or a reset journal is rejected. A page can
be empty after access filtering while `hasMore=true`; its cursor still advances.

Local plaintext state lives under `TELEGRAM_MCP_DATA_DIR` (or the standard app
data directory): `changes/<account>.jsonl` and `exports/<owner-hash>/`. The
journal is append-only JSON lines, compacted to the retained records once it
doubles; an append interrupted by a crash is discarded on the next start. These
directories use owner-only permissions/ACLs. Locks serialize writers across
processes, and malformed state fails closed rather than being silently reset.
Back up or remove local data only with the server stopped. Keep the data directory
on a local filesystem supporting locks and atomic replacement.

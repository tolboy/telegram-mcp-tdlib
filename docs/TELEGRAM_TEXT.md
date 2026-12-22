# Telegram text tools and local HTML widget checks

## Choose the right access

Start with `get_telegram_capabilities` and `tools/list`. The first reports the
selected account type, Premium flag, style initialization and TDLight build
support. The second reports what this caller can invoke. `available_in_build`
does not establish a server rollout, chat eligibility or remaining quota.
`serverAvailability` stays `unknown` because discovery makes no paid or
quota-consuming probe. Use `account` on account-bound tools in multi-account mode.

The three remote text operations require a Telegram user account and a
non-secret chat. They send the text or message reference to Telegram. They
never post a message, change chat settings or save a draft. To enable just
these operations and their supporting reads, a local configuration can use
the following environment values.

```dotenv
MCP_TOOL_PROFILE=inbox
MCP_READ_ONLY=false
MCP_DESTRUCTIVE_APPROVAL=auto
MCP_TOOL_ALLOW=_manifest,get_telegram_capabilities,list_text_styles,get_rich_message,get_history,translate_message,summarize_message,prepare_reply,validate_widget
```

With a [permissions file](PERMISSIONS.md), grant `quota` for the intended
chats, and `read` to find messages in them. Server chat allow-lists and mutation
scopes also apply: with `TELEGRAM_MUTATION_CHAT_IDS` set, a message can be
translated or summarized only in those chats. A `mutate`
grant alone cannot run the three text operations. The default anti-spam
limits for each are 10 calls per minute per scope and 100 per UTC day per
account when anti-spam is enabled. These are local defaults and Telegram may
reject requests earlier. Content of `prepare_reply` and `validate_widget`
arguments is excluded even from verbose audit records.

## Read and transform text

Examples use TDLib IDs returned by the server. A chat may also be addressed
by username, phone or `self`.

| Tool | Example arguments |
|---|---|
| `translate_message` | `{"chat_id":42,"message_id":1048576,"to_language_code":"ru","tone":"formal"}` |
| `summarize_message` | `{"chat_id":42,"message_id":1048576}` |
| `prepare_reply` | `{"chat_id":42,"action":"fix","text":"Thanks for youre help"}` |
| `prepare_reply` | `{"chat_id":42,"action":"translate","text":"<b>Hello</b>","parse_mode":"html","to_language_code":"es"}` |
| `list_text_styles` | `{}` |
| `prepare_reply` | `{"chat_id":42,"action":"compose","text":"Thank you","style_name":"<name from list_text_styles>","add_emojis":true}` |
| `get_rich_message` | `{"chat_id":42,"message_id":1048576}` |

- `translate_message` works on text, captions and Rich Messages. Select the
  exact language identifier from the input schema, for example `zh-Hant` or
  `pt-BR`. Valid tones are `neutral` (default), `formal` and `casual`.
- `summarize_message` handles one message with a non-empty `summaryLanguageCode`.
  Omit `to_language_code` for the original language or supply a translation
  target. Use the separate inbox recipe for a digest of many conversations.
- `prepare_reply` accepts plain text by default and supports `html` and
  `markdown` (MarkdownV2) through TDLib parsing. `fix` takes no style or
  translation options. `translate` takes a target and optional tone.
  `compose` accepts a style name, target language and optional emoji addition.
  At least one transformation must be requested. The text is limited to 4,096
  characters. `initialized: false` means the client is still waiting for
  Telegram's styles. Style names belong to the chosen session.
- Check `text` and `entities` before using a result. Formatting depends on
  Telegram and account eligibility. Span offsets and lengths count UTF-16
  code units in the returned text. `changes` describes `diffText` separately.
  Invisible characters arrive as visible `\uXXXX` text, except joiners that
  build an emoji or a letter form. Replace such a sequence before publishing.
  To publish a reviewed preview, enable and call `send_message` explicitly.
- History projects Rich Messages to plain text up to 4,096 UTF-16 units.
  `get_rich_message` requests the full message from Telegram, then projects up
  to 32,768 units. The renderer also bounds traversal depth and node count.
  Check `richTextIncomplete` in history and `incomplete` on the explicit read
  or translation. Embedded content, media and unsupported blocks can cause
  partial output. No referenced URLs are fetched. `entities` lists links
  (`TextUrl`), mentions (`Mention`, `MentionName`) and dates (`DateTime`) whose target the
  visible text does not show. Table cells are separated by tabs.

## Local widget validation

`validate_widget` runs without a Telegram login and accepts no account
selector. It checks UTF-8, NUL, dimensions, the 32,768-byte HTML limit,
the 4,096-byte zlib level 9 limit and the 1,024-byte limit on each state
field. `compressedBytes` is null when raw size is already invalid. Read
`valid`, `errors` and `warnings` in the result. Network warnings use a
heuristic. The validator never runs or uploads the supplied document.

Try this local counter, then change the label or inline CSS and compare
the byte counts.

```json
{
  "html": "<style>button{padding:12px}</style><button id='n'>0</button><script>let score=0;const b=document.getElementById('n');b.onclick=()=>b.textContent=++score</script>",
  "width": 0,
  "height": 100
}
```

A passing check cannot guarantee [Telegram widget](https://core.telegram.org/bots/widgets)
rendering. TDLight 3.5.9 has no native widget delivery API. Do not pass widget
markup to `send_message` expecting an interactive message.

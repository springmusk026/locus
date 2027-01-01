# Reach-me channels: ntfy, Telegram, Gotify, Matrix and webhooks

Status: built, unit-tested, *not yet tried on the phone*. Research date: 2026-11-21 (Matrix: 2026-11-23, *not yet tried against a live homeserver*).

Code:
- `core/integrations/.../ReachMe.kt` (`ReachMe.send`, `notify_me`), `Gotify.kt`, `Matrix.kt`, `Webhook.kt`, `Ntfy.kt`, `Telegram.kt`.
- `core/data/.../integrations/ReachMeSetup.kt` (check, test, save, remove for Gotify, Matrix and the webhook).
- `core/ui/.../ReachMeSheet.kt` (and `MatrixSheet.kt`, which it opens for Matrix), shown from Settings → Integrations (`IntegrationsSettings`) and onboarding's Connectors step (`SetupSteps`).
- Scheduled task results: `core/data/.../tasks/ScheduledRun.kt` calls `TaskRepository.deliver`, which sends through the outbox (`core/data/.../outbox/ReachMeOutbox.kt`, see [Outbox](#outbox)). Links in a result follow the run's address rules first, as a notification's do ([taint](taint.md), "Notification links"). Results are then sent as [link-safe text](#link-safe-text).

Tests: `ReachMeChannelsTest` and `MatrixTest` (core/integrations), `ReachMeSetupTest` (core/data), `SettingsViewModelTest` (the Matrix sheet's actions), `TelegramTest`, `CatalogTextTest`, `IntegrationIconsTest`. Renders: `gotify-sheet`, `gotify-sheet-saved`, `gotify-sheet-lan-error`, `gotify-sheet-bad-address`, `webhook-sheet`, `webhook-sheet-saved`, `webhook-sheet-unsigned`, `matrix-sheet`, `matrix-sheet-checking`, `matrix-sheet-saved`, `matrix-sheet-encrypted`, `matrix-sheet-not-joined`.

## How it fits

- `notify_me` stays one tool whatever the user connects: a chat's tool list is fixed when it's created, so new channels add no tools. Its description is unchanged (it still names ntfy and Telegram), so existing chats keep their prompt cache. It says "on their own channels", which covers the new ones.
- `ReachMe.send` goes to every channel that has a usable vault value, in order ntfy, Telegram, Gotify, Matrix, Webhook. A failing channel doesn't stop the others; its error is scrubbed of the channel's URL and secret before the model sees it.
- Scheduled task results use the same `ReachMe.send`, so they reach every channel too; a channel that fails gets the result again later ([Outbox](#outbox)).
- Each channel only reaches the user, so background (read-only) runs may use it (`isObservation`).
- The values live in the encrypted vault (`connector:integration-gotify`, `connector:integration-matrix`, `connector:integration-webhook`). The model never sees an address or a secret. The sheet reads back the address (and Matrix's room ID) only, never the secret. Settings → Integrations lists each channel as connected once its value is saved.

## Addresses

An ntfy topic, Gotify's server address, the Matrix homeserver and the webhook URL follow the self-hosted rule ([integrations](integrations.md#server-addresses-serviceaddress)): `https://` by default; `http://` only for this phone or the local network, with the "Not encrypted" banner; no user name or password; no fragment. The webhook URL also keeps its query (`?key=…`) and its path exactly as typed, trailing slash included, since receivers may depend on either. A LAN address goes through `LocalNetworkGate` before Send a test or Save.

Redirects are never followed (Ktor doesn't follow them for POST, and Send a test turns them off): a token or signature only goes to the address the user typed. A redirect is reported with "use the address it redirects to".

A blank secret field keeps the saved one, but only for the same origin. If the user changes the host, they must paste the token (or the webhook's secret) again, so a saved secret never goes to a server it wasn't saved for.

## Gotify

Checked on 2026-11-21 against:
- the server's OpenAPI spec, [gotify/server `docs/spec.json`](https://raw.githubusercontent.com/gotify/server/master/docs/spec.json) (rendered at [gotify.net/api-docs](https://gotify.net/api-docs));
- [Push messages](https://gotify.net/docs/pushmsg), [Message extras](https://gotify.net/docs/msgextras) and [Priority](https://gotify.net/docs/priority).

Facts used:
- `POST {server}/message` with a `CreateMessage` JSON body. Only `message` is required; `title` (string), `priority` (int64) and `extras` (object) are optional. Responses: 200 with the message; 400, 401, 403 with an `Error` body (`error`, `errorCode`, `errorDescription`).
- An **application** token authenticates it. The spec lists three ways: the `X-Gotify-Key` header (`appTokenHeader`), `Authorization: Bearer` (`appTokenAuthorizationHeader`) and the `token` query parameter (`appTokenQuery`). Locus uses `X-Gotify-Key`, the one the push docs show, so the token is never in a URL or a proxy log. A client token would also be accepted by the spec, but the sheet asks for an application token (Apps → Create Application): it can only send messages.
- No endpoint other than `POST /message` takes an application token, so the test is sending a real message.
- `extras.client::display.contentType = "text/markdown"` renders the message as Markdown (HTML ignored). `extras.client::notification.click.url` opens a URL when the notification is tapped.
- Priority: the Android app shows nothing at 0, an icon at 1–3, plus sound at 4–7, plus vibration at 8–10. Without a priority the application's default applies.

What Locus sends:
- Headers: `X-Gotify-Key: <token>`, `Content-Type: application/json`.
- Body: `title` (one line, at most 250 characters, left out when empty), `message` (at most 10,000 characters), `priority` (notify_me's 1–5 mapped to 1, 3, 5, 8, 10; left out when not given), `extras` with the Markdown content type and, for an http(s) link, the click URL.
- Vault value: `<server address> <token>`.

## Matrix

A bot account the user makes on their homeserver posts into one room they choose. Outbound only, like Gotify: Locus never syncs or reads the room.

Checked on 2026-11-23 against the Matrix specification **v1.19** (the version [spec.matrix.org/latest](https://spec.matrix.org/latest/) served that day), [Client-Server API](https://spec.matrix.org/v1.19/client-server-api/), and the spec's own sources in [matrix-org/matrix-spec](https://github.com/matrix-org/matrix-spec) (`data/api/client-server/*.yaml`, `data/event-schemas/schema/*.yaml`, `content/client-server-api/modules/*.md`) where the rendered page was too long to read whole:

| Fact used | Spec section |
|---|---|
| `Authorization: Bearer <token>`; the `access_token` query parameter is deprecated (v1.11) "to prevent the access token being leaked in access/HTTP logs". 401 with `M_UNKNOWN_TOKEN` or `M_MISSING_TOKEN` for a bad or missing token. | [Using access tokens](https://spec.matrix.org/v1.19/client-server-api/#using-access-tokens), [Common error codes](https://spec.matrix.org/v1.19/client-server-api/#common-error-codes) |
| `GET /_matrix/client/v3/account/whoami` returns `user_id` (and `device_id`, `is_guest`); 401 `M_UNKNOWN_TOKEN`; 429 `M_LIMIT_EXCEEDED`. | [GET /account/whoami](https://spec.matrix.org/v1.19/client-server-api/#get_matrixclientv3accountwhoami) |
| `GET /_matrix/client/v3/directory/room/{roomAlias}` returns `room_id` and `servers`; 404 `M_NOT_FOUND` when no room has the alias, 400 `M_INVALID_PARAM` for a malformed one. | [GET /directory/room/{roomAlias}](https://spec.matrix.org/v1.19/client-server-api/#get_matrixclientv3directoryroomroomalias) |
| `GET /_matrix/client/v3/joined_rooms` returns `joined_rooms`, "the ID of each room in which the user has `joined` membership". | [GET /joined_rooms](https://spec.matrix.org/v1.19/client-server-api/#get_matrixclientv3joined_rooms) |
| `GET /_matrix/client/v3/rooms/{roomId}/state/{eventType}/{stateKey}`: 200 with the content, 403 "You aren't a member of the room and weren't previously a member of the room", 404 "The room has no state with the given type or key". | [GET /rooms/{roomId}/state/{eventType}/{stateKey}](https://spec.matrix.org/v1.19/client-server-api/#get_matrixclientv3roomsroomidstateeventtypestatekey) |
| `m.room.encryption` is a state event with an empty `state_key` and `algorithm` `m.megolm.v1.aes-sha2`: its presence means the room is encrypted. | [m.room.encryption](https://spec.matrix.org/v1.19/client-server-api/#mroomencryption) |
| `PUT /_matrix/client/v3/rooms/{roomId}/send/{eventType}/{txnId}` returns `event_id`. Clients make `txnId` "unique across requests with the same access token"; a retransmission gets the original response, so a retry can't post twice. | [PUT /rooms/{roomId}/send](https://spec.matrix.org/v1.19/client-server-api/#put_matrixclientv3roomsroomidsendeventtypetxnid), [Transaction identifiers](https://spec.matrix.org/v1.19/client-server-api/#transaction-identifiers) |
| 429 `M_LIMIT_EXCEEDED`: homeservers SHOULD send `Retry-After`; `retry_after_ms` in the body is deprecated in its favour but may still be there. | [Rate limiting](https://spec.matrix.org/v1.19/client-server-api/#rate-limiting) |
| `m.room.message`: with `format: org.matrix.custom.html` a `formatted_body` must be given, and the plain version goes in `body`. Allowed tags include `b`, `i`, `s`, `code`, `pre`, `a` (an absolute http(s) `href`), `blockquote`, `br`; `code` may carry a `language-…` class; at most 100 levels of nesting. | [m.room.message msgtypes](https://spec.matrix.org/v1.19/client-server-api/#mroommessage-msgtypes) |
| `m.notice` is "primarily intended for responses from automated clients" and must never be answered automatically; the default override push rule `.m.rule.suppress_notices` (`content.msgtype` = `m.notice`, no actions) means it doesn't notify. | [m.notice](https://spec.matrix.org/v1.19/client-server-api/#mnotice), [Default override rules](https://spec.matrix.org/v1.19/client-server-api/#default-override-rules) |
| "The complete event MUST NOT be larger than 65536 bytes, when formatted with the federation event format." | [Size limits](https://spec.matrix.org/v1.19/client-server-api/#size-limits) |

### What Locus does

- **Setup** (Send a test and Save, `ReachMeSetup.checkMatrix`), in the order a user can fix things: the address (the self-hosted rule above); `whoami` (401 → "didn't accept the access token"; an answer that isn't Matrix JSON → "didn't answer as a Matrix homeserver"); an alias resolved through the directory (404 → "doesn't know the room"); the room in `joined_rooms` (if not → "@bot isn't in that room yet: invite it, then accept the invite from the bot's account"); then the room's `m.room.encryption` state (present → refused). Save stores the resolved room ID, never the alias, so a re-pointed alias can't move the bot. Send a test then posts one message and shows "Test sent as @bot:server".
- **Every send** (`Matrix.send`) checks the encryption state again first, since a room can turn encryption on after setup: 200 → refused, nothing posted; 404 `M_NOT_FOUND` → go on; 403 → the bot isn't in the room. A 403 on the send itself means the room's permissions don't let the bot post.
- **Message:** `msgtype` `m.text`, or `m.notice` for notify_me priority 1–2 (quiet, like Telegram's silent messages). `body` is the title, the text and the link as plain text; `formatted_body` is the same Markdown through Telegram's converter (it only emits `b`, `i`, `s`, `code`, `pre`, `a`, `blockquote`, all on the spec's list), with line breaks as `<br>` outside `<pre>`.
- **Size:** parts of at most 4,000 characters, split at lines as for Telegram, at most five per notification (the last says "…(truncated)"). Even fully escaped, a part's content stays well under 48,000 bytes, leaving room in the 65,536-byte federation event for the envelope, hashes and signatures. A part over that budget, or one the server refuses with 400 or 413 (`M_TOO_LARGE`, `M_BAD_JSON`, `M_NOT_JSON`, `M_UNKNOWN`), is sent as the plain `body` alone, under a new transaction ID.
- **Transaction IDs:** `locus-<random UUID>` per part. A 429 waits `Retry-After` (seconds), else `retry_after_ms`, when that is at most 30 s, at most twice, and resends with the **same** transaction ID; a longer wait is reported ("try again in N seconds").
- **Path segments** (room ID, alias, transaction ID) are percent-encoded whole, `!`, `#` and `:` included.
- **Errors** are mapped to the user's language in the sheet and to short English for the model. The token is only ever in the `Authorization` header; it's scrubbed from server error texts and exception messages, and `ReachMe` scrubs the address, token and room ID from anything the model reads.
- Vault value: `<homeserver address> <access token> <room ID>`.

### Not supported

- **End-to-end encrypted rooms.** Posting there needs Olm/Megolm sessions (vodozemac or libolm), a new native dependency and device-key management. Rather than send plaintext into a room whose members expect encryption, Locus refuses: the sheet says so up front (an info banner), and a refused room gets its own banner. In a room without encryption the homeserver can read the messages; the sheet says that too.
- **Server discovery.** The address is the client-server base URL the user's Matrix app connects to (e.g. `https://matrix-client.matrix.org`), not the server name; `/.well-known/matrix/client` isn't followed, so the token only goes to the address typed. A server name that doesn't serve the API gets "didn't answer as a Matrix homeserver" with that example.
- **Joining.** Locus doesn't accept the room invite for the bot; the user accepts it from the bot's account.

## Webhook

For the user's own automation: Home Assistant, n8n, Node-RED or a small server.

### The request

```
POST <your URL>
Content-Type: application/json
X-Locus-Timestamp: 1795000000
X-Locus-Signature: sha256=30ebc855c89d6786961a863b049d9fe38aa25a48b4d464d8c6b28c34797fc518

{"version":1,"title":"Daily digest","message":"3 new *items*","priority":3,"click":null,"sentAt":"2026-11-18T11:06:40Z"}
```

Body fields (UTF-8 JSON, no extra whitespace, always all six keys):

| Field | Type | Meaning |
|---|---|---|
| `version` | number | The format's version, `1`. A new field may be added within version 1; a change to existing fields would raise it. |
| `title` | string or `null` | A short title, one line, at most 250 characters. |
| `message` | string | The text, Markdown allowed, at most 10,000 characters. |
| `priority` | number | 1 (min) to 5 (urgent); 3 when not given. Same scale as ntfy. |
| `click` | string or `null` | An http(s) link to open, when there is one. |
| `sentAt` | string | When it was sent, ISO 8601 in UTC, to the second. |

Any 2xx answer counts as delivered. A 3xx is reported as a redirect and not followed; anything else as `The webhook answered HTTP <code>.`

### The signature

Only when the user sets a signing secret (at least 16 printable characters, no spaces; the sheet can generate a 32-character one and copy it):

- `X-Locus-Timestamp`: the Unix time in seconds when the request was signed. Sent on every request, signed or not.
- `X-Locus-Signature`: `sha256=` and the lowercase hex HMAC-SHA256, keyed with the secret's UTF-8 bytes, of the string `<timestamp>.<body>`: the timestamp header's value, a full stop, and the exact request body bytes.

The secret itself is never sent, in a header, the body or the URL.

The shape follows two documented schemes:
- [Stripe](https://docs.stripe.com/webhooks#verify-manually) signs `t.payload` (timestamp, `.`, raw body) with HMAC-SHA256, so the timestamp is covered by the signature and an old request can be rejected; its libraries allow 5 minutes.
- [GitHub](https://docs.github.com/en/webhooks/using-webhooks/validating-webhook-deliveries) sends `X-Hub-Signature-256: sha256=<hex HMAC-SHA256>` and recommends a constant-time comparison. Its documented vector (secret `It's a Secret to Everybody`, payload `Hello, World!` → `757107ea…3e17`) is checked against Locus's HMAC in `ReachMeChannelsTest`.

### Checking it on your server

1. Read the raw body before any JSON parsing (a re-serialised body won't match).
2. Compute `HMAC-SHA256(secret, timestamp + "." + body)` as lowercase hex and compare it with the part of `X-Locus-Signature` after `sha256=`, in constant time.
3. Reject the request if `X-Locus-Timestamp` is more than about 5 minutes from your clock.

```python
import hmac, hashlib, time

def verify(secret: bytes, timestamp: str, body: bytes, signature: str) -> bool:
    expected = "sha256=" + hmac.new(secret, timestamp.encode() + b"." + body, hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, signature) and abs(time.time() - int(timestamp)) <= 300
```

Test vector: secret `whsec_test_secret_0123456789`, timestamp `1795000000` and the body above give the signature above.

Vault value: `<URL>` or `<URL> <secret>`.

## Outbox

Status: built, unit-tested, *not yet tried on the phone*.

A scheduled task's result that a channel didn't take is kept and sent again, instead of being dropped.

- **First send.** `TaskRepository.deliver(conversationId, title, message)` finds the task from the run chat (`conversations.runOfTaskId`, else the task whose last or running run is that chat) and calls `ReachMeOutbox.deliver`. That sends to every channel at once with `ReachMe.send`, exactly as before. Each channel whose outcome has an error gets one row in `reach_me_outbox` (v27): attempts 1, the next try a minute later, given up a day after it was queued. A channel that took it gets nothing. An exception is logged and swallowed (the run is recorded already); a stop is rethrown.
- **Retries.** `ReachMeOutboxWorker` (unique work `reach-me-outbox`, one-time, `NetworkType.CONNECTED`, REPLACE) runs `flush()` when the next row is due. The wait after the nth failed send is 1 min × 2^(n−1), capped at 2 h (`OutboxPolicy.backoff`). The 8 sends a row gets (`MAX_ATTEMPTS`) have 7 waits between them, which top out at 64 minutes: 1 + 2 + … + 64 = 127 minutes from the first send to the last, so the cap is never reached within one set of tries. A row out of tries, or past its day (`MAX_AGE_MS`, 24 h), is given up (`GAVE_UP`). A row left `SENDING` for 5 minutes (the process died mid-send) is sent again; the same bound makes Tasks show it as waiting and Retry take it. Before rows are marked `SENDING`, the worker is scheduled for when they'd go stale, so a send cut short always has a run coming; the send, its outcome and the next schedule run in `NonCancellable`, so a Retry whose screen goes away, or a worker that is stopped, still records how it ended. Delivered rows are pruned after a day and given-up rows after 7 days, whenever a result is queued, retried or flushed, and Tasks ignores a given-up row older than that even before it's pruned. Every schedule happens under the outbox's lock, with the earliest due row, and nothing waiting cancels the run. REPLACE also cancels a worker that's running (the one asking, too), which is harmless: what it had started finishes under `NonCancellable`, and the run just enqueued takes over.
- **Digest.** Due rows are grouped by channel. One row goes out as it was; several become one message (`OutboxDigest.of`): "Locus: 3 results", each result's title in bold over its text cut to 600 characters, oldest first, a blank line between, the whole under 3,500 characters with "…and N more in Locus" when cut. It's sent with `ReachMe.send(…, only = setOf(channel))`.
- **Results.** Delivered: every row of the message is `DELIVERED`. An error: attempts + 1 and the next try after the backoff, or given up at the 8th. The channel no longer set up (no outcome at all): given up, the try counted, with the code `locus:channel-removed`. Locus's own errors are stored as codes (`OutboxError`: `locus:channel-removed`, `locus:send-failed`) and worded by Tasks in the app's language; a channel's own error text is stored and shown as it came.
- **Markdown in a digest.** The digest still marks each title in bold Markdown, but task results go out as [link-safe text](#link-safe-text), which is plain: no channel renders the Markdown, so the marks show as typed, as in Matrix's plain `body`.
- **Quiet hours.** A due row whose task's trigger has quiet hours (`TaskTrigger.quietHours`, in the phone's zone) and is inside them waits until they end (`OutboxPolicy.quietUntil`). The first send and Retry don't wait: the first is the run's own result, as before, and Retry is the user asking.
- **Retry.** `retryNow(taskId)` takes the task's queued and given-up rows, resets their tries to 0 and gives them a new day. A send a dead process left (stale `SENDING`) is taken too. Offline (no network with `NET_CAPABILITY_INTERNET`; not `VALIDATED`, which fails behind a captive portal or where Google's check is blocked while the channel itself may be reachable), they're queued as due now and the worker, held until there's a network, sends them: `Offline`. Online, they're sent now per channel (a digest when several): `Delivered` or `Failed(error)`. Nothing waiting: `Nothing`.
- **Secrets.** A row holds the channel's name ("ntfy", "Telegram", "Gotify", "Matrix", "Webhook": `ReachMe.NTFY`…), never its URL, token or room: those are read from the vault at each send. The stored title and body go through `SecretScrubber(vault.valuesOrThrow())` and `Telegram.scrub` first; if the vault can't be read, the result isn't queued at all rather than stored unscrubbed. `lastError` is `ReachMe.Outcome.error`, already without the channel's secret. While the saved keys can't be read, a result that failed to send isn't queued.
- **Backups.** A backup copies the whole database, so a restore empties the staged copy's outbox before it's swapped in (`RestoredOutbox`, beside `RestoredProposals`): results waiting on the phone the backup came from aren't sent, late or twice, from another one.
- **No foreign key.** A run chat that retention deletes doesn't take a queued result with it. Deleting the task does (`TaskRepository.delete` → `forget`). A result whose first send is still out when the task is deleted isn't queued: the task is looked up under the lock `forget` takes, just before the rows are inserted.

### In Tasks

`TaskRepository.deliveries()` gives each task's `DeliveryStatus`: the most pressing state of its rows (sending, then queued, then given up, then delivered; a stale send counts as queued, a delivered row shows for a day and a given-up one for a week), with those rows' channels, the earliest next try, the latest error and the most tries. The row's second line, in place of what the last run found (a task on the amber or red surface shows only the box, once opened): "Not delivered · Retry at 14:05" (with the weekday, "Tue 09:00", when the next try isn't today), "Sending to Telegram…" with a spinner, or "Not delivered · Gave up" in red. Opened, a "Result delivery" box under the last result says what happened ("Not delivered to Telegram and ntfy", "Couldn't deliver to Telegram after 8 tries. Locus stopped trying.", "Delivered to Telegram after retrying"), when it's tried again and the channel's last error (for a removed channel, with a link to Settings → Integrations, #901), with Retry delivery (off while it sends; a second tap while a retry is going does nothing). Retry's message: "“Weather” delivered.", "Still not delivered: <error>" or "You're offline. It sends when you're back online."

Code: `core/data/.../outbox/` (`ReachMeOutbox`, `OutboxPolicy`, `OutboxDigest`, `DeliveryStatus`, `OutboxWork`, `ReachMeOutboxWorker`), `core/database/.../ReachMeOutbox.kt` (entity, DAO), `ReachMeOutboxMigration` in `LocusDatabase.kt`, `core/backup/.../RestoredOutbox.kt`, `feature/tasks/.../DeliveryUi.kt`.

Tests: `ReachMeOutboxTest`, `OutboxPolicyTest`, `OutboxDigestTest`, `TaskDeliveryTest` (core/data), `RestoredOutboxTest` (core/backup), `ReachMeOutboxMigrationTest`, `ReachMeOutboxSqlTest` (the due, next-due and prune queries on a real SQLite) and the v27 pin in `SchemaIdentityTest` (core/database), `ReachMeChannelsTest`'s `only` case (core/integrations), `DeliveryLinesTest` and `TasksViewModelTest`'s retry and double-tap cases (feature/tasks). Renders: `tasks-delivery-queued`, `tasks-delivery-sending`, `tasks-delivery-gave-up`, `tasks-delivery-delivered` (`DeliveryScreenshots`).

## Link-safe text

Status: unreleased (#707, #748, #826), unit-tested, *not yet tried on the phone*. Code: `OutboundText`, `OutboundView`, `OutboundKept`, `OutboundBareHosts`, `OutboundHosts`, `OutboundDots`, `OutboundEndings`, `OutboundSchemes`, `OutboundFileNames`, `OutboundLabels`, `OutboundNormal`, `OutboundGuard` (core/integrations); the `guard` parameter of `ReachMe.send` and of each channel. Tests: `OutboundTextTest`, `OutboundFoldedTest`, `OutboundChannelsTest` (core/integrations), `OutboundLinkifyTest` (Android's own linkifier, under Robolectric), `OutboundLinkPropertyTest` (the rule below, on generated text), `ReachMeOutboxTest`, `ScheduledRunTest`, `TelegramRemoteHubTest`, `RunAnywayLinkSafeTest` (core/data).

Some messages are sent with a guard ([taint](taint.md), "Notification links", says which): a notify_me from a run that read outside content or private data or that nobody can be asked in, a notify_me the user ran with "Run anyway" on an idle chat whose history holds outside content or private data (the guard trusts the hosts the user named in that chat or set up, as for a task result), task results (first send, retries and digests), remote-mode answers, and approvals mirrored to Telegram. A guarded message:

- **is plain text.** Telegram sends it with no parse mode (link previews stay off), ntfy without the `Markdown` header, Gotify with `contentType` `text/plain`, Matrix with only `body` (no `format` or `formatted_body`). The webhook's JSON keeps its fields; `message` is then plain text.
- **shows untrusted addresses as text.** The rule: in what is sent, no reader that decodes the text, drops invisible characters, maps compatibility forms or international names, and then looks for links, finds a host the user didn't name or set up. So the code doesn't look for ways to write an address; it decides what stays, and breaks every other dot that could join one:
  - The text is put in the form an app may read it in (character references and escapes decoded; invisible, control and half characters taken out; look-alikes mapped next to ASCII labels), and that form is sent. It is then read folded (`OutboundView`: compatibility forms, case and ideographic full stops mapped; a named character reference left in the text counts as an unknown letter), and what is found there is changed in the text.
  - Every character is part of a word except spaces, dots and ASCII punctuation other than `-`, `_` and `~`. A `.` between two parts of a word becomes `[.]` when what follows could be a top-level domain (two letters or more, of any script) or the word holds an IPv4 address. After a quote, bracket or dash, only a real top-level domain counts, so `“.gitignore”` stays. Numbers, versions, "e.g." and "U.S." stay.
  - Another character that reads as a dot (`。` in Chinese or Japanese, `⒈`, `…`) stays, with a space added after it when a real top-level domain follows: "完成。下一步" stays, "例子。中国" becomes "例子。 中国".
  - Any colon before `//`, and the colon of a known scheme, becomes `[:]` (`hxxps[:]//`, `mailto[:]`).
- **keeps addresses on trusted hosts byte for byte**, up to where the strictest linkifier ends them; what follows is checked as text. The host must be trusted both as written and as folded, and must not hold another host among its labels. A kept address is its host and port, then a path or query that starts with `/` or `?` (`OutboundText.URL_TAIL`, which the tap target check reads too): in it a `%` is only part of it as `%XX`, one of `.,;:!?` only when another of them doesn't follow, and a `-` only when two more don't; a `#` is part of it only after a path or query has started. An address whose authority ends in punctuation keeps its host only when a space, a closing bracket or quote, or the end follows; one followed by an `@` before its path keeps nothing. A bare host that is part of a longer label (after `_`, `~` or a symbol, or before a letter, digit or `_`) is never trusted. The path after a bare host is kept only when every linkifier knows the host's ending (`com`, a country's two letters, an IP address; not `nas.local` or `example.dev`), and it stops before a `://`, a `www.` or a character reference in it. Where other writing touches a kept address, a space is added so an app doesn't read it into the host (`https://example.com 查看`, `他说“ app.example.com”`). Doing it twice changes nothing.
- **keeps file names no part of which reads as an address.** A dotted word is left as written only when all of these hold: it is plain ASCII, its last label is a common file extension (the list the taint rules read file names by, `Taint.FILE_EXTENSIONS`) and its first label isn't `www`; no label after the first, the extension included, could end a host (`OutboundLabels.mayEndHost`: it starts with `xn--`, or it or the letters it starts with are a top-level domain on the Public Suffix List); no four of its labels hold an IPv4 address (the first ends in digits, the middle two are digits, the last starts with digits); and nothing around it makes it part of an address (what comes before it, back to a space, is at most a plain path such as `src/app/` or `../src/`, which may start with `./` or `../` segments and has no scheme, `//`, `@` or other dot; what follows it, past a line number such as `:42` or `:42:7`, isn't `/`, `\`, `?`, `#`, `@` or a port). So `build.gradle.kts`, `app.config.json`, `notes.txt`, `src/Main.kt:42`, `../src/Main.kt` and `locus-0.5.0.json` stay; a file name whose extension is also a top-level domain (`md`, `py`, `sh`, `rs`, `zip`) has its dot broken like a host's (`README[.]md`, `./build[.]sh`), and so does any other word with a top-level domain or an IPv4 address in it. The decision is made on the normalised text, so a zero-width space or a fullwidth dot changes nothing.
- **trusts only well-formed addresses.** An address with a malformed port (anything after the host but a port of 1 to 5 digits) has no host, so it is never kept as one on a trusted host, and a tap target needs one too. An IPv4 address is trusted only as a whole word's start (`10.0.0.1/x`); one later in a word (`v1.10.0.0.1`, `a-10.0.0.1`) is broken with the rest of the word, whatever is trusted.
- **is checked as sent.** Each channel runs the check after its own cutting: each Telegram and Matrix part after the split, ntfy's body after the 4,000-byte cut, Gotify's and the webhook's after the 10,000-character cut, and the title. A cut can't turn a trusted address into another host.
- **keeps a tap target only on a trusted host.** Otherwise it is dropped; notify_me's result tells the model.

A task result is made link-safe with its run's trusted hosts before the outbox stores it, so the stored row is what is sent (no schema change). A retry or digest has no list of trusted hosts, so it trusts exactly the hosts still intact in the stored results, which are those of the addresses kept, not names in their paths. Rows stored that way have an id starting with `safe-`; a row an older version stored (a bare UUID, its text as the run wrote it) adds no trusted host, and its title and text are made link-safe with no trusted host before they go into the message, so its addresses go out as text even beside a newer row that trusts the same host. A remote-mode answer is handled the same way before it is sent.

Messages that aren't guarded (a notify_me from a run that read nothing from outside, setup and test messages) are sent as before.

## Not done

- Retries for `notify_me`: a failed send is reported to the model, which can try again. Only scheduled task results go through the [outbox](#outbox).
- Per-channel choice: every message goes to every channel the user set up.
- Telegram-style replies: Gotify, Matrix and webhooks only send; nothing comes back into Locus.
- Matrix: encrypted rooms, `.well-known` discovery, and a live test against a real homeserver.

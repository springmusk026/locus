# Fallback chains and key pools

When a chat's model can't answer (out of credit, key refused, rate limited, overloaded), Locus can
try another API key of the same provider, and then other models, without the user starting over.
Roadmap item: "ordered backup models across providers; switch at once on quota errors, retry on
429/5xx, never replay a partial reply."

## What others do

Sources were checked on 2026-11-01.

| System | Key rotation | Model fallback | Retry-After | Partial streams |
|---|---|---|---|---|
| LiteLLM Router | Several deployments of one model (different `api_key`s) are load-balanced (`simple-shuffle` by default). A deployment cools down (`cooldown_time`, default 5 s) after a 429, 401, 404 or 408, or after `allowed_fails` failures | `fallbacks` run in order once `num_retries` are used up. Context-window and content-policy errors have their own lists (`context_window_fallbacks`, `content_policy_fallbacks`) | Honoured when it's between 0 and 60 s, plus jitter. With other healthy deployments it retries at once on another one | "Mid-stream fallbacks" pass the text so far to the fallback model as `previous_content` |
| OpenRouter | BYOK keys are tried in the order the user sets, then shared capacity. Ordered failover, not round-robin | `models: [...]`: "any error can trigger the use of a fallback model". The response's `model` field says which model answered, and you pay that model's price | – | Errors after the stream opens arrive as an SSE chunk with `error` and `finish_reason: "error"`, under HTTP 200 |
| Vercel AI SDK | – | Not built in. The community `ai-fallback` package switches on 401, 403, 408, 409, 413, 429, 498 and ≥ 500, and goes back to the first model after 3 minutes | `maxRetries` 2, 2 s exponential backoff. Reads `retry-after-ms`, then `retry-after`, and uses it when it's under 60 s | `streamRetries` defaults to off, and "partial output … cannot be retracted". `ai-fallback`'s `retryAfterOutput: true` appends the new model's stream onto the partial output |
| RikkaHub | Several keys in one field, picked least recently used on every request. Doesn't look at failures | Not found | – | – |
| Cherry Studio | Round-robin over enabled keys on every call. Keys can be switched off one by one | – | – | – |
| openai-python | – | – | Reads `retry-after-ms`, then `retry-after`. Waits at most 120 s, and doesn't retry beyond that. `x-should-retry` overrides | – |

Sources:
- LiteLLM: [docs.litellm.ai/docs/routing](https://docs.litellm.ai/docs/routing), [docs.litellm.ai/docs/proxy/reliability](https://docs.litellm.ai/docs/proxy/reliability), [`calculate_retry_after` in `utils.py`](https://raw.githubusercontent.com/BerriAI/litellm/main/litellm/utils.py)
- OpenRouter: [model fallbacks](https://openrouter.ai/docs/guides/routing/model-fallbacks), [provider selection](https://openrouter.ai/docs/guides/routing/provider-selection), [BYOK](https://openrouter.ai/docs/guides/overview/auth/byok)
- Vercel AI SDK: [`retry-with-exponential-backoff.ts`](https://raw.githubusercontent.com/vercel/ai/main/packages/ai/src/util/retry-with-exponential-backoff.ts), [`stream-text.ts`](https://raw.githubusercontent.com/vercel/ai/main/packages/ai/src/generate-text/stream-text.ts), [remorses/ai-fallback](https://github.com/remorses/ai-fallback)
- RikkaHub: [`KeyRoulette.kt`](https://raw.githubusercontent.com/rikkahub/rikkahub/master/ai/src/main/java/me/rerere/ai/util/KeyRoulette.kt)
- Cherry Studio: [`ProviderService.ts`](https://github.com/CherryHQ/cherry-studio/blob/main/src/main/data/services/ProviderService.ts)
- openai-python: [`_base_client.py`](https://github.com/openai/openai-python/tree/main/src/openai)

Takeaways:

- Rotating keys on every request (RikkaHub, Cherry Studio) spreads load but ignores failures. LiteLLM
  and OpenRouter switch keys because a key failed.
- Everyone who honours `retry-after` caps it, at 60 s (LiteLLM, AI SDK) or 120 s (openai-python).
- Appending a second model's output to a partial reply is a known bad pattern. It is `ai-fallback`'s
  default.

## Provider error shapes

| Provider | Rate limit (retry) | Out of quota (don't retry) | Overloaded | Retry hint |
|---|---|---|---|---|
| Anthropic ([errors](https://platform.claude.com/docs/en/api/errors), [rate limits](https://platform.claude.com/docs/en/api/rate-limits)) | 429 `rate_limit_error` | 402 `billing_error`. The 429 spend cap with `details.error_code: "enforced_spend_limit_reached"` and no `retry-after`. A 400 "You have reached your specified API usage limits" | 529 `overloaded_error`, also as a mid-stream SSE `event: error` | `retry-after` (seconds), plus `anthropic-ratelimit-*` |
| OpenAI ([error codes](https://developers.openai.com/api/docs/guides/error-codes), [rate limits](https://developers.openai.com/api/docs/guides/rate-limits)) | 429 `rate_limit_exceeded`, `slow_down` | 429 with `insufficient_quota`, `credit_balance_exhausted`, `*_spend_limit_exceeded` or `organization_usage_limit_exceeded` | 503 `server_is_overloaded` | `retry-after` "may appear on 429 and 503", plus `retry-after-ms` and `x-ratelimit-*` |
| Gemini ([troubleshooting](https://ai.google.dev/gemini-api/docs/troubleshooting), [rate limits](https://ai.google.dev/gemini-api/docs/rate-limits), [errors](https://ai.google.dev/gemini-api/docs/api-errors)) | 429 `RESOURCE_EXHAUSTED` with a per-minute `QuotaFailure` | The same 429 when the `quotaId` is counted per day (`…PerDay…`). Also 402 | 503 `UNAVAILABLE` | `google.rpc.RetryInfo.retryDelay` in the body (`"37s"`). The OpenAI-compatible endpoint has been seen to wrap the body in an array ([forum](https://discuss.ai.google.dev/t/gemini-api-returns-429-issue-when-using-openai-compatible-api/52253)) |
| OpenRouter ([errors](https://openrouter.ai/docs/api/reference/errors-and-debugging)) | 429 | 402 insufficient credits | 502, 503 | Mid-stream errors arrive as a chunk with `error.code` |
| DeepSeek ([errors](https://api-docs.deepseek.com/quick_start/error_codes)) | 429 | 402 Insufficient Balance | 503 Server Overloaded | – |
| Groq ([errors](https://console.groq.com/docs/errors)) | 429 | – | 498 (flex tier at capacity), 503 | `retry-after` on 429 |

Limits are counted per organization or project, not per key: Gemini says so outright, and Anthropic
and OpenAI count per organization. Pooling keys only adds quota when the keys come from different
accounts or projects. The editor says so.

## Design

### Classification (core/llm)

`LlmException` gains `kind: LlmFailure` and `retryAfterMs`. The kinds are `RATE_LIMIT`,
`OVERLOADED`, `TRANSIENT`, `QUOTA`, `AUTH` and `OTHER`.

- `httpError` reads the body: the `error` object, also inside an array, with its `code`, `type`,
  `status` and `details`.
- `throwIfFailed` reads `retry-after-ms`, then `retry-after` (as seconds or an HTTP date in any of
  RFC 9110's three forms: IMF-fixdate, RFC 850 and asctime). Gemini's `retryDelay` in the body is used
  when there's no header.
- Errors that arrive mid-stream are classified too: Anthropic's `event: error`, Responses
  `response.failed` and `error`, and OpenRouter's error chunks. An error chunk with an HTTP code is the
  same `LlmException` that response would have been, so it keeps its wait (`retryDelay`), its body for
  Diagnostics and its words in the user's language (#308).
- Calls that only pass `retryable` keep their old meaning (`TRANSIENT` or `OTHER`).

`Failover` holds the rules, so the key pool and the agent loop agree:

| Kind | Another key | Another model |
|---|---|---|
| `QUOTA`, `AUTH` | at once | at once |
| `RATE_LIMIT` | at once | after retries |
| `OVERLOADED`, `TRANSIENT` | no (it's the provider, not the key) | after retries |
| `OTHER` (bad request, unknown model) | no | no (another model wouldn't fix it) |

Retries keep the loop's bound of 3. Each one waits for the provider's `retry-after` if it gave one,
at least `MIN_WAIT_MS` = 1 s and up to `MAX_WAIT_MS` = 60 s, and otherwise 2^n s spread by ±20 %
(#304). The floor is for `retry-after: 0` and Gemini's `retryDelay: "0s"`, which spent every retry
within milliseconds; `retry-after` counts whole seconds, so 0 means under a second. The jitter keeps
phones that lost the same network or hit the same overloaded provider from all coming back at once
(LiteLLM adds jitter too). A provider's own wait isn't jittered: it already said when to come back. A `retry-after` longer than 60 s switches to the
next model at once. With no next model, the chat fails and the message says how long the provider
asked to wait, instead of retrying into the same wall.

### Key pools

- A provider keeps its own key under `provider:<id>`, unchanged.
- Backup keys go in the vault under `provider-keys:<id>`, one per line. That name is outside
  `provider:`, so it never counts as the key, and outside `connector:`, so no connector can name it.
- Backups are included in vault backups like every other secret. Removing the provider removes them.

`ProviderCredentials` wraps a provider that has two or more keys in a `KeyPoolChatModel`. The rule is
**sticky until error**: every request uses the key that last worked. Why sticky:

- Prompt caches belong to the account behind a key, so switching keys means a cache miss.
- For one person's chats, a cache miss costs more than spreading load saves.

Rotation is the one OpenRouter BYOK and LiteLLM's cooldowns use, not RikkaHub's or Cherry Studio's:

- A key that fails with a key-kind error before anything streamed rests, and the same request goes
  out at once on the next key.
- How long a key rests: `retry-after` if the provider gave one; otherwise 60 s for a rate limit, an
  hour for quota, and until the keys are edited for a refused key.
- If every key is resting, a request still goes out, on the key with the shortest rest.
- If every key fails, the last error surfaces.
- `KeyPool` remembers only indexes and timestamps, in memory. Keys never reach the model, the logs
  or the UI.
- Once output has streamed, the pool never switches keys. The agent loop decides instead.

### Fallback chain

- `AppSettings.fallbackModels` holds up to 4 `ModelRef`s, in order. It is one default list for all
  chats, set in Settings → Models → Backup models.
- `FallbackChain.resolve` leaves out the chat's own model, providers that were removed, on-device
  models and repeats. A chat on the on-device model gets no backups at all: nothing of it leaves the
  phone (#573, docs/design/privacy-map.md).
- `AgentRunner` gives the loop the chain as `FallbackModel`s. Each opens on demand, with the chat's
  effort mapped to that provider. A backup that can't open (for example, no key) is skipped.
- A backup known not to serve the request (no tool calling, no vision with images in the chat, a
  context window smaller than the chat so far) is skipped too; see docs/design/model-capabilities.md.

In `AgentLoop.streamWithRetry`:

- An error that `Failover` says should switch moves the run to the next model. It emits
  `AgentEvent.FellBack(from, to, reason)`, and the next model gets its own retries.
- The rest of the run stays on the backup. The next turn starts again on the chat's own model, like
  `ai-fallback`'s reset.
- A dropped connection doesn't switch models. It's usually the phone's network, and a chain of
  models would only make a network failure slower to report.

Fallbacks apply to the user's chats and scheduled runs. Helpers (sub-agents), titles, the reviewer
and compaction don't use the chain, but they do use key pools, which sit below every request. A
summary written during a task runs on whichever model is serving the run, a backup included.

### Per project and chat (#850)

The list is one default for all chats. A project, and a single chat, can say how much of it applies (`BackupUse`):

| Choice | What a failed run may move to |
| --- | --- |
| Use my list (default, never stored) | The whole list, as above |
| Same provider only | Only the list's models on the chat's own provider (the same provider entry, by id) |
| None | Nothing: the reply fails |

- **The stricter one applies** (`BackupRules.effective`). A chat can narrow what its project allows, never widen it, so a sensitive project can't be opened up from one of its chats. In a project chat the default reads "Same as project", and a looser option is disabled with the reason.
- **Read as each turn starts** (`TurnBackups.of`, the only place that builds a turn's chain). So scheduled and triggered runs, workflows, plan runs, resumed approvals, Telegram and voice mode follow their chat and its project. A chat moved into a project follows the new project; a branch keeps the source chat's own choice. On-device chats have no backups under any choice, and helpers still don't use the chain.
- **Narrowing applies at once.** A message typed while a run works joins that run, so a choice made then must not wait for the next turn. Before each switch, the backup's `open` reads the settings and the chat's project again (`TurnBackups.allowsNow`) and refuses a backup the choice no longer allows, as it refuses one with no key. A reply already running on a backup finishes on it. Widening waits for the next turn, since the turn's chain was built from the start's choice. A run that then fails names the stricter of the start's and the current choice (`TurnBackups.limitFor`).
- **Deleting a project** moves its chats out of it, so each first takes the project's choice where that's stricter than its own (`BackupRules.inherit`, one settings write, made while the chats are still in the project, so no moment is looser). Its scheduled tasks then run outside any project, on the usual list; the delete confirmation says both when the project limits backups. A chat moved out of a project by hand follows its own choice.
- **Not backup models:** another API key of the same provider (key pools), and Anthropic's server-side fallback (below), which stays in the same provider and request. Both work under every choice.
- **Where it's kept.** `AppSettings.projectBackupUse` and `chatBackupUse`, maps by id, so the database didn't change. Backups carry them with the settings. An entry goes with its project or chat, also when a scheduled task's old run chats are cleared or a coding agent's chat is deleted from the Agents screen. At start-up, next to the sweep of orphaned helpers, entries whose chat or project no longer exists are dropped (`ConversationRepository.pruneBackupUse`), so the counts on the privacy map stay true: the choices are read before the rows, a chat waiting in a staged delete still has its row and keeps its entry, nothing is written when nothing is stale, and a read that fails or finds no chat or no project prunes nothing. A name this version doesn't know reads as None. They aren't sealed: they only narrow a list the user made, which isn't sealed either.
- **When a reply fails.** If the error is one a backup would have been tried for (`Failover`) and the setting left out at least one backup, the message adds "Backup models are off for this project. Try again, pick another model, or change it in the project's settings." (or the same-provider and chat wordings), and the banner has a button to that setting (`RunFailure.backupLimit`), shown only where it can act: a project's limit needs the chat's project to open, a chat's needs the chat's backup sheet to have a choice (`ChatBackups.openerFor`). When the banner's own advice already says what to try (out of credit: "Another model can carry on…"), it shows only the reason and "You can change it in the project's settings." (or "in this chat's options"), so it doesn't say it twice (`bannerErrorInWords`). A scheduled run's notice, Telegram and the receipt say it in English. Nothing is added for a dropped connection, a bad request, an on-device chat, or with no backup set up.
- **Where it's set.** The project's editor → Backup models; a chat's + sheet → Backup models. Settings → Models says how many projects and chats narrow the list, and the [privacy map](privacy-map.md) says it on each backup provider's row.

### Never replay a partial reply

A switch happens at the same clean point the existing retry uses. Errors can arrive at any time,
and a dropped connection is retried also after a tool call started streaming (#304): a long
`write_file` cut off halfway on mobile data asks for the step again instead of failing the run. Tools
run only after a completed turn, so neither a retry nor a switch can repeat a tool call; the
half-streamed call is discarded with the rest.

`FellBack`, like `Retrying`, tells the UI to discard what streamed. The backup gets the original
request, so its reply never includes the partial text, either as an assistant prefill or as a "continue
from here". The saved reply comes from one model only. This is deliberately not LiteLLM's mid-stream
continuation or `ai-fallback`'s append.

### Keeping the request valid

The backup gets the same `ChatRequest` object:

- the chat's frozen system prompt;
- the chat's fixed tool list, in the same order;
- the same messages and cache key.

Adapters already rebuild other formats' assistant turns from `parts` and ignore their `rawPayload`
(`Message` docs), the same way they handle a chat whose model the user switched.

**Tool-call ids in the target's form (#526, checked 2026-12-17).** Rebuilt turns keep the ids their calls were made
with, and providers disagree on what an id may be, so each adapter sends ids through `WireIds`:

| Target | Rule | Source |
|---|---|---|
| Anthropic Messages | `^[a-zA-Z0-9_-]+$` (64 characters at most) | the API's "String should match pattern" on `tool_use.id`; Kimi ids such as `functions.read_file:0` fail it |
| OpenAI's own Chat Completions | 40 characters at most | `string_above_max_length` on `messages[].tool_calls[].id` (developer reports; not in the API reference) |
| Mistral's API, Mistral models on any Chat Completions host, every on-device template | exactly nine letters or digits | mistral_common ("Tool call id was … but must be a-z, A-Z, 0-9, with a length of 9"), Mistral Nemo's chat template |
| Anything else | as stored | |

An id that already fits goes as it is, so a chat that never left its provider sends the same bytes as before. One that
doesn't is replaced by a stand-in derived from it (SHA-256, letters and digits), the same for the call and the result
that answers it, and the same on every request, so the prompt cache holds after the first. A replayed Anthropic turn's
raw blocks get the same treatment (an Anthropic-compatible server's foreign ids). The chat keeps its own ids.

An error result with no text (a tool that failed without a message) is refused by Anthropic, so it goes as "(no
output)", as Chat Completions already sent empty results; the agent loop also says "The tool failed without saying
why." for such a failure. An empty ordinary result still goes to Anthropic as `""`, which it accepts.

**The prompt cache is lost when the provider changes.** Caches belong to a provider and an account,
so the first reply on a backup provider pays full input price. Settings → Models says so. A backup
on the same provider (another model) may still miss, since caches are also per model.

### Errors after the stream opened (#525)

A Chat Completions `error` chunk is classified like any other failure (`streamError`): OpenRouter's numeric `code` as
that HTTP status, and OpenAI's own shape (`{"type":"server_error","code":null}`, or a string code such as
`rate_limit_exceeded`) through the same code table as the Responses adapter (`responsesFailure`), `code` first and then
`type`. So a brief server fault, rate limit or overload mid-stream is retried, rotates the key and fails over; quota
codes fail over without retrying. Before, anything without a numeric code ended the chat as a plain failure. An error
object that names nothing is treated as transient.

### Showing it

- While it happens, the progress line reads "<model> couldn't answer, switching to <backup>…".
  Retries now say how long they'll wait when the provider asked ("retrying in 37 s").
- `ReplyInfo` already records the provider and model that answered. It gains `fallbackFrom`: the
  chat's own model, named as in the note. This is a new nullable Room column `messages.fallbackFrom`,
  added in v11 by an AutoMigration.
- The reply then shows a small line under it: "Answered by gpt-5.2 · claude-opus-5-5 (Anthropic)
  couldn't answer".
- Insights and budgets already use `ReplyInfo`'s provider and model, so cost is counted against
  the model that actually answered. "What was sent" shows the backup's provider.

### UI

- **Settings → Models → provider:** a "Backup keys (optional)" password field under the API key.
  Keys are separated by commas. Once saved, it shows "saved — type to replace", with Remove.
- **Settings → Models → Backup models:** the chain in order, with move-up and remove on each row and
  "Add a backup model". Adding opens a sheet: pick a provider, and optionally another of its models
  (the same model field as the helper model).

### Anthropic's server-side fallback

Separately from the chain above, first-party Anthropic requests send `fallbacks: "default"`. A model
that declines on policy grounds is then retried by Anthropic on another model, within the same request.
The reply is priced and recorded as the model that answered, not the one requested
(`AssistantTurn.servedModel`, from the `fallback_message` entry in `usage.iterations`, which the final
`message_delta` carries). Top-level `usage` covers only that attempt. A declined attempt that's billed
is recorded against the task budget at its own model's rates (`AssistantTurn.declinedAttempts`). That is
one that produced output before declining, or one that declined before any output in a billed category
(`bio`, `frontier_llm`, `reasoning_extraction`, read from its `fallback` block's `trigger`). The reply
notes the model it fell back from, as for the chain. Not yet: Insights doesn't count declined attempts,
because chat replies are priced from the stored reply, which holds one model.

### A router's choice (`openrouter/auto`)

With `openrouter/auto`, `openrouter/auto-code` or another `openrouter/…` router as the model, "The `model` field in each
response tells you which model answered", and the request is billed at that model's rate
([Auto Router](https://openrouter.ai/docs/guides/routing/routers/auto-router), read 2026-12-25). OpenRouter's Jev Router
(`typesafe/jev-router`) reports it the same way
([Jev Router](https://openrouter.ai/docs/guides/routing/routers/jev-router), read 2026-12-25) and counts as a router too.
That page doesn't say how it bills, and an "expert advisor" may help the model, so its cost here is an estimate from the
answering model's price alone. The `<author>/auto` ids it also mentions aren't recognised.

The Chat Completions adapter reads the field from the stream (`ModelRouter.chosen`) into `AssistantTurn.servedModel`, so
the reply, its price, the task budget and Insights go by the model that answered. The reply says "Answered by Claude Sonnet 5.5 · chosen by
OpenRouter".

`fallbackFrom` holds the router's bare id for such a reply (`ReplyInfo.router`), which needs no new column. A backup's
always names the provider too ("openrouter/auto (OpenRouter)"), so receipts don't list a router's choice as a backup.
Compare and plan cards still know the reply by the router (`ReplyInfo.askedModel`), which is what the chat picked.
Ordinary models are left alone: a dated variant in the response isn't another model. A cost limit still can't be set on
a router chat, because models.dev has no price for the router itself.

## Not done

- **A chain per chat.** One list covers every chat; a project or chat can narrow it (above) but not have a list of its
  own.
- **Context-window fallbacks** (LiteLLM's `context_window_fallbacks`). A 400 for a prompt that's too
  long doesn't switch models (`LlmFailure.CONTEXT_OVERFLOW`): the run summarises and retries the
  step once instead (docs/design/compaction.md).
- **On-device models as a backup.** They run one reply at a time and have a much smaller context.
- **Remembering a model that's out of quota across turns.** The next turn tries the chat's own model
  again, which costs one failed request.
- **A total time cap across retries and fallbacks.** Each model's retries are bounded (3, each wait at
  most 60 s), so a long chain can still take minutes before the run fails. Not capped as a whole yet.

# Provider failures: no opaque errors, details, and ways out

A long agent task on the ChatGPT plan (gpt-6.1-sol, about 120k tokens of context, 24 minutes of tool
calls) ended with a red banner that said only "ChatGPT: the response failed". Try again failed the same
way every time. The run card read "Failed · checks failed", and release logcat held nothing. The cause
was in the stream, and Locus threw it away. This page covers how Locus now reads failures, what it
keeps, what the user sees, and what is still unknown about that run.

## Failure shapes (checked 2026-11-03)

| Where | Shape | Source |
|---|---|---|
| Platform `error` event | `{"type":"error","code":…,"message":…,"param":…,"sequence_number":n}`, with the fields at the top level | openai-python `types/responses/response_error_event.py` |
| ChatGPT backend `error` event | `{"type":"error","status":429,"error":{"type":"usage_limit_reached","message":…,"plan_type":"plus","resets_at":…},"headers":{…}}`, nested, sometimes with only a `type` | openai/codex `codex-api/src/sse/responses.rs` (reads `event.error`) and `endpoint/responses_websocket.rs` tests |
| `response.failed` | The whole response, with `response.error` = `{code, message, param, type}`. The ChatGPT backend can add `plan_type`, `resets_at` and `headers`. `error` may be null or empty | openai-python `response_failed_event.py`, `response_error.py`; codex `sse/responses_error.rs`, whose tests include `{"type":"response.failed"}`, `"response": {}` and `"error": null` |
| `response.incomplete` | The response, with `incomplete_details.reason` set to `max_output_tokens`, `max_messages`, `content_filter` or `steered` (WebSocket only) | openai-python `response_incomplete_event.py`, `response.py` |
| Non-2xx before the stream | `{"error":{code, message, type, param}}`. The ChatGPT backend uses `{"error":{"type":"usage_limit_reached", "plan_type", "resets_at"}}` with HTTP 429, and some routes send `{"detail":"…"}` | codex `codex-api/src/api_bridge.rs`; developers.openai.com/siwc/token-sharing-open-source/errors-and-recovery |
| Request id | Response headers: `x-request-id`, else `x-oai-request-id`, else Cloudflare's `cf-ray`. The response's own id is `response.id` on `response.created` and on the terminal event | codex `api_bridge.rs` (`extract_request_tracking_id`), `sse/responses.rs` (`REQUEST_ID_HEADER`) |

The plan route's errors page documents codes and HTTP statuses. It says to keep the request id, but it
documents no streaming shapes and no size or context limits. The preview-limitations page lists the
omitted parameters, and it rejects `system`-role items. It says nothing about item counts, reasoning
items, `include` or `prompt_cache_key`.

**What Locus did before.** On `response.failed` it read only `response.error.code` and `.message`. On
`error` it read only the top-level `code` and `message`. So a backend error with only a `type`, or with
nothing, came out as "ChatGPT: the response failed". That error was not retryable, and no body was kept
for Diagnostics.

## Reading a failure (core/llm)

- `ResponsesError` reads the code, type, message, param, status and `resets_at` from every place listed
  above. `codeOrType` classifies the failure. On the ChatGPT backend, `type` carries the usage errors.
- `ChatGptErrors.fromCode` treats these as a usage limit (QUOTA, not retried, so a fallback model can take
  over), and says when the limit resets:
  - `usage_limit_reached`
  - the workspace limit and credit types
  - the plan's own `subscription_sharing_usage_limit_exceeded`

  `usage_not_included`, the billing codes, `server_is_overloaded` and `slow_down` each get their own
  handling.
- When the provider gives no code, no type and no message, the chat says: "ChatGPT ended the response
  with an error and gave no reason (request id …)." The failure is retried like a transient one,
  because Codex retries an unreadable `response.failed` too.
- An error with a code but no message names the code: "the response failed with “invalid_prompt”".
- `response.incomplete` is still kept as a turn when it has text or calls, with a stop reason of
  MAX_TOKENS or REFUSAL. One with nothing to show or run, such as a turn whose output went entirely on
  reasoning, now fails with its reason. Before, it ended the task as if the task were done.
- Each `LlmException` now carries `errorCode`, `requestId` and `responseId`. `rawBody` holds a scrubbed
  copy of the failure event (`scrubbedFailureEvent`), built like this:
  - The event's own fields are kept.
  - Of `response`, only the metadata is kept: id, status, model, error, `incomplete_details` and usage.
    Its `output` (model text and encrypted reasoning), `instructions` (the system prompt), `tools` and
    any echoed input are dropped.
  - Echoed headers that name a credential or cookie are dropped.
  - Every string loses bearer tokens, JWTs, `sk-` keys and base64 blobs (`FailureText`).
  - The result is capped at 4,000 characters.
- Wrappers (fallback notes, `retry-after` waits, `ScrubbingChatModel`) keep these fields
  (`LlmException.withMessage`). `Throwable.llmFailure()` finds the failure in a cause chain.

## What the user sees

- **The banner** shows the error in words. For a model failure, it also shows **Details** and, where they
  apply, **Summarise chat** and **Switch model**. A usage, spending or rate limit also gets **Usage & limits**, which
  opens that page at the provider ([ways in](usage-limits.md#ways-in)). A failure that keeps coming back adds a line saying it's
  probably something in the request, with the chat's size.
- **A retired model** (#781): a "model not found" refusal for a model its maker switched off on that provider says
  so, with the day and the replacement, and offers **Switch model** the first time
  (`RetirementAwareChatModel`, `RunFailure.modelRetired`; docs/design/model-retirements.md). Before the day the
  provider's own error shows.
- **A message that names another model** ("Try again, or pick another model", a full context window, a Claude model
  that needs data retention or data sharing, backup models limited for the chat or its project, an on-device model that
  was deleted, is being deleted, is still held by a stopped reply ([ondevice-silence.md](ondevice-silence.md)), is too large for the phone, ran out of memory while loading or has an architecture
  Locus's llama.cpp can't run) offers **Switch model** the first time too, also in the
  banner for unsent messages (`RunFailure.suggestSwitchModel`). `RunFailureTest` checks every `LlmErrorText` kind, the
  full context window and the backup limit against the button; the on-device ones come from `OnDeviceRefusals`
  and, for a load llama.cpp gave up on, `GgufErrors.load`. A damaged model file says to delete and import it again.
  For these loads llama.cpp's own words are in Details and Diagnostics (`LlmException.rawBody`), not in the banner.
- **Details** (`FailureDetailsSheet`, built from design-system components) lists:
  - provider and model
  - HTTP status ("None (the stream had started)" for a mid-stream failure)
  - error code
  - request id and response id
  - time
  - how many times in a row it has failed
  - the provider's response, pretty-printed

  **Copy** puts all of it on the clipboard. The payload is scrubbed twice: once in core/llm, and once
  more with the vault's values (`ProviderAccess.scrubForDisplay`, SecretScrubber). It never includes the
  request, the auth header or the chat's messages.
- **Diagnostics.** `ProviderErrorLog` already recorded failures that carry a body. Stream failures now
  carry one, so each lands in Settings → About & privacy → Diagnostics with its code and ids. It is kept
  across restarts and capped like every other entry. The sheet links there.

### Checking a saved provider (#553)

Saving a provider in Settings → Models checks it at once, with nothing spent: `ProviderAccess.checkKey` lists its models (`GET /models`, Anthropic's `GET /v1/models`, ChatGPT's list), which needs a valid key at OpenAI, Anthropic, Gemini, Groq and most others. OpenRouter's model list is public, so its key is checked first with `GET /api/v1/key` (openrouter.ai/docs/api-reference/api-keys/get-current-key), which returns the key's limits and usage. A provider whose address isn't confirmed, or that has no key or sign-in yet, gets no request (`ProviderAccess.problem`). No answer within 15 seconds counts as unreachable. The message comes through the view model (`providerChecks`), so a rotation during the check doesn't lose it. A server that lists its models without asking for a key (some local OpenAI-compatible ones) passes the check whatever the key is; the first chat still shows a refusal. The message (`ProviderCheck`): "saved and checked: it lists N models", "turned the key down" (401/403), "couldn't reach it" (no connection, unknown host, timeout), or "the check failed (HTTP n)". The provider stays saved in every case. A phone model has nothing to check. `SettingsViewModelTest`.

## Repeat failures (core/agent `RunFailure`)

`AgentRunner` keeps each chat's last failure across runs. A new failure counts as a repeat when two things
match:

- the same provider, model, status, code and kind;
- the same transcript point (the last message's id). Nothing new was added, so the same request went
  out again.

| Failure | First time | Repeated |
|---|---|---|
| QUOTA (usage limit) | USAGE_LIMIT: Switch model offered | the same |
| AUTH | AUTH: Open Models (from the message) | the same |
| CONTEXT_OVERFLOW | CONTEXT: Summarise chat, and Switch model when the message suggests a larger window | the same |
| Rate limit, overload | TRANSIENT | TRANSIENT, with Switch model offered |
| A dropped connection | TRANSIENT | TRANSIENT (it's the network) |
| No code, or `server_error` | TRANSIENT | **REQUEST**: Switch model, plus Summarise chat when the context is large (64k tokens or more, or half the window) |
| Any other code | OTHER | **REQUEST**, as above |

A failure the provider couldn't explain, which comes back after every in-loop retry and then again on Try
again at the same point, isn't a passing glitch. The request itself is the likely cause.

**Continue in a new chat with a summary** doesn't exist as a feature. Forking copies the same history,
including whatever breaks the request, so it isn't offered. Summarise chat does the same job inside the
chat: the model sees only the checkpoint from then on.

## Empty turns and replies with no answer (#494, checked 2026-12-17)

Two chats on UncensoredLabs (Chat Completions, a Qwen model) failed with HTTP 400 `content_required`
and stayed broken. Qwen-style servers can put a whole reply in `reasoning_content`, leave `content`
empty and finish with `stop`. Locus stored that reply as a finished turn. `Message.forModel` strips the
reasoning, so the turn went out as `{"role":"assistant","content":null}` with no `tool_calls`, and the
completion check's note sent the next request straight away. History is append-only, so every later
request carried the same turn.

What the servers accept:

| Server | Assistant `content: null` without `tool_calls` | Source |
|---|---|---|
| OpenAI spec | Not allowed: content is "Required unless `tool_calls` or `function_call` is specified" | openai/openai-openapi `openapi.yaml`, `ChatCompletionRequestAssistantMessage` |
| vLLM | Accepted (null becomes no parts) | vllm-project/vllm `vllm/renderers/chat_utils/content_parser.py`, `parse_chat_message_content` |
| llama.cpp server | Accepted; only a message with neither `content` nor `tool_calls` is refused | ggml-org/llama.cpp `common/chat.cpp` ("Expected 'content' or 'tool_calls'") |
| LiteLLM | Fills `content: ""` on reasoning-only assistant messages before sending to vLLM and Perplexity, "strict OpenAI-compatible servers … reject one without it"; Moonshot refuses an empty assistant message with "must not be empty" | BerriAI/litellm `prompt_templates/common_utils.py`, `llms/moonshot/chat/transformation.py` |
| UncensoredLabs | Refuses with `content_required` (from the issue; its validator isn't public) | #494 |

What Locus does now, all while it builds the request, so chats saved by earlier versions need no change:

- **Chat Completions and on-device** (`EmptyContent.sendable`, `OpenAiChatModel.toWireMessages`, `GgufWire`,
  `OnDeviceChatModel`): an assistant turn with no text (or only whitespace) and no calls is left out; so is a
  user message with no text and no attachments. A user message the dropped turn would leave right after
  another one joins it, with a blank line between, so the roles still alternate where they did (Gemma and
  Mistral chat templates refuse two user turns in a row). An empty tool result says "(no output)", as a
  project rule's empty output does. A tool-call-only turn keeps `content: null`, the spec's form, and text
  before a call goes as stored, whitespace too, so a chat with no empty turns is sent byte for byte as
  before and its prompt cache still hits.
- **Anthropic** sends no blank text block (the API refuses them); **Responses** sends no empty
  `input_text` and no blank assistant message.
- **One retry in the strict shape.** A 400 or 422 whose text says `content_required` or "content is
  required", or "empty content" or "must not be empty" about a message (not about the tools or a schema),
  is sent once more with `content: ""` on tool-call-only turns (whitespace alone counts as none there) and
  all consecutive user messages merged. It is checked after the usage, effort and cache retries and
  before the strict-schema one, whose words it doesn't share. The reply then carries `Part.StrictContent`,
  and a chat with that record in its request keeps the strict shape (after a summary drops the record from
  the request, one refusal brings it back). Refused again, the banner says the provider refused a message
  with no text even in the strictest form, and offers another model; the provider's body is in Details.
- **A reply with no answer is not an answer** (core/agent `EmptyReply`). No text and no calls, other than a
  refusal or a paused turn: the reply is kept for its reasoning only, with no format or payload so no
  adapter sends it, and the request goes once more. A second one ends the run with "… returned only its
  reasoning, no answer" (or "an empty reply" when it showed none), Try again, and Regenerate on the turn.
  One cut off by the output limit isn't asked again, since the same request would hit it again: it fails
  at once with "reached its output limit before it gave an answer". A strict-shape record stays on the kept
  turn. Right after the completion check's note it means the model has nothing to add: the task is done
  with the answer before the note, and the thought is kept after it.

## Unfinished replies: the output limit and paused turns (#524, checked 2026-12-17)

A reply without calls used to end the task as done whatever its stop reason (only a refusal was told apart), so an
answer cut off mid-sentence, or a helper's half report, was saved and reported as finished.

What the providers say:

| Provider | Signal | What it means, what to do | Source |
|---|---|---|---|
| Anthropic | `stop_reason: "max_tokens"` | "The response reached your `max_tokens` limit": raise it or continue the response | [Handling stop reasons](https://platform.claude.com/docs/en/build-with-claude/handling-stop-reasons), `max_tokens` |
| Anthropic | `stop_reason: "pause_turn"` | The server-side tool loop reached its iteration limit (10 by default). To continue: add the response's `content` unchanged as an `assistant` message, "including any `server_tool_use` block that has no result block", and send it again "with the same `tools` as before and no user message after the `assistant` message". Never returned for a tool Locus runs (that is `tool_use`) | same page, `pause_turn` |
| Chat Completions | `finish_reason: "length"` | "the maximum number of tokens specified in the request was reached" | [Chat Completions reference](https://developers.openai.com/api/reference/resources/chat), `choices[].finish_reason` |
| Responses | `status: "incomplete"`, `incomplete_details.reason: "max_output_tokens"` | the response stopped at the output limit | [Responses reference](https://developers.openai.com/api/reference/resources/responses), `incomplete_details.reason` |

The adapters map these to `StopReason.MAX_TOKENS` and `StopReason.PAUSE_TURN` (core/llm). What the loop does
(core/agent `OutputLimit`, `AgentLoop.answered`):

- **Cut off by the output limit, no calls.** The reply is kept, and Locus's note asks the model to continue exactly
  where it stopped, without repeating or apologising, in smaller pieces if a lot is left; it is sent with the
  next request like any Locus note. Up to 2 times in a row (`OutputLimit.CONTINUES`). Still cut off after that,
  the run ends as `Outcome.CutOff`: the chat says "This reply stopped at the model's output limit before it was
  finished. Send “continue” for the rest.", the receipt says "Stopped: the reply reached the model's output limit",
  and a helper's report is `PARTIAL` ("its report was cut off at the model's output limit"), never `COMPLETED`.
  The before-finishing rules and the completion check don't run on a cut-off reply.
  A run that ends this way still gets its title and after-turn jobs (its reply stays in the chat), and a run the
  user started posts its "couldn't finish" notification.
- **A reply of only a picture isn't continued**: the run ends as `Outcome.CutOff` at once ([reply-pictures.md](reply-pictures.md)).
- **On-device cut-offs aren't continued.** The on-device engines report `MAX_TOKENS` when they stop decoding for
  critical heat (the reply ends with a note to wait for the phone to cool), at Light mode's length cap, or with the
  context full. Asking the model to go on would start it again on a hot phone or undo the cap, so these replies
  end as they are, as before #524 (`OutputLimit.unfinished`).
- **Paused (Anthropic).** The paused reply is stored as it came (its raw blocks, `server_tool_use` included, are
  what the adapter sends back) and the next request goes with nothing after it, as the docs say. Anthropic
  combines the two assistant turns. Up to 3 rounds in a row (`OutputLimit.PAUSE_ROUNDS`), then `Outcome.CutOff`
  with "The provider kept pausing this reply, so it may be incomplete." Locus uses no code-execution container,
  so there is no container id to send back.
- **Cut off in the middle of a call:** the call isn't run (as before), and the loop breaker stops after 3 such
  steps in a row (docs/design/model-capabilities.md, "The loop breaker").
- **Cut off with nothing to show:** unchanged, it fails at once (above).

Tests: `OutputLimitLoopTest` (core/agent).

## The run in question: what code and docs say, and what's still unknown

Possible causes, checked against the code and docs:

- **Context limit.** Ruled out as a plain overflow. models.dev lists gpt-6.1-sol at 1,050,000 tokens of
  context (922,000 input), and 120k is far below that. A real overflow comes with
  `context_length_exceeded` (codex tests), which Locus already handles by summarising.
- **One huge tool output.** Bounded on every route. `AgentLoop.bound` cuts each result to 16,000
  characters inline in a chat, and 60,000 for tools that page their own output, before it is stored. So
  no single item is unbounded. A model-written tool call (a whole file in one `write_file`) is replayed
  as written. The 8 MB stream limit caps it.
- **An invalid item sequence.** None found from Stop, tool errors or crashes: `executeAll` answers
  cancelled calls, and `recoverTranscript` answers calls lost to a crash. Locus now normalises the input
  anyway, as Codex does (`context_manager/normalize.rs`). `ResponsesInput` does four things:
  - It gives a call with no output a "Not run" output right after it.
  - It drops an output with no call.
  - It drops a reasoning item without `encrypted_content`, which can't be resolved with `store: false`.
  - It drops a repeated item id.

  On a sound history it returns the very same list, so the request and its cached prefix don't change.
  Unit tests build bodies for 150 steps of reasoning, call and 16k output; a tool error; a stop
  mid-step; a lost result; an orphan; and a mix of providers. All are valid.
- **Replayed reasoning items.** No documented limit on their number or size. The reasoning guide says
  items come back with `encrypted_content` by default and that the API "will smartly ignore" ones that
  aren't relevant. Locus now also sends `include: ["reasoning.encrypted_content"]`. The guide calls it a
  legacy value the API still accepts, and Codex sends it on the plan route. This makes sure replayed
  reasoning always resolves. It doesn't change the prompt, so the cache holds.
- **`prompt_cache_key`.** Constant per chat (`locus-chat-<id>`, hashed past 64 characters), and accepted
  on the plan route for the 24 minutes before the failure. An invalid key would be refused at once with
  a 400, which Locus already handles by sending again without it.

**Most likely cause:** a usage limit. The ChatGPT backend reports one as an error whose only field is
`type: "usage_limit_reached"`, often without a message (codex tests). Locus read only `code` and
`message`, so it showed exactly "ChatGPT: the response failed". A 24-minute agent task that sends about
120k tokens on every step is the kind of run that reaches a plan's 5-hour limit. Try again then fails the
same way until the limit resets. Locus now says it's a usage limit and when it resets, and offers another
model.

**Still unknown:** the raw event of that run wasn't kept, so this can't be confirmed from the code. If
it happens again, Details (and Diagnostics) will show the event, the request id and the response id. That
is what to look at, or to send to OpenAI.

## Claude: history checks, discarded replies and data retention (#782, #783, checked 2026-12-22)

None of this has been tried against the live API yet; it follows the docs, with hand-written responses in the tests.

**Thinking bound to a different conversation.** On Claude Fable 5.2, Opus 5.6 and Sonnet 5.6 a request fails with a 400
when something before a replayed thinking block changed (`system`, `tools`, an earlier message); some earlier models may
do it too ([prefix checks](https://platform.claude.com/docs/en/build-with-claude/preserved-thinking/prefix-checks)). The
same history fails every time, so without a recovery the chat is stuck. Locus keeps the prefix as it was (found tools
[stay as they were found](tool-discovery.md#found-tools-stay-as-they-were-found-782)), and if the 400 still comes, the
adapter (`ThinkingBinding`) sends the request again, one step further each time:

1. with `thinking.block_binding.prefix_mismatch_behavior: "drop_block"` and the `thinking-binding-controls-2026-08-01`
   beta: the API leaves out only the blocks that don't match;
2. without any thinking block, if the setting didn't get through (a gateway dropped it, or refused it in its own words);
3. then the error is shown.

The turn that recovered carries `Part.ThinkingDropped`, so the chat's later requests on that model start from what
worked, and other chats never send the setting: dropped reasoning can cost more output tokens and cached input. After step 2, thinking from
before that turn stays out and thinking since then is kept. The stored chat is never changed. The error is recognised by
"The block is bound to a different conversation" alone, as the docs ask, and before the strict-schema and effort
retries, because the rest of its text can name tools and schemas.

**`fallback` blocks.** The API takes one in the history only with a `server-side-fallback` beta, on any model, so a chat
that once fell back sends the beta from then on. Other hosts don't know the block; it's left out there.

**Replies that are thrown away.** `stop_reason: "schema_enforcement_failed"` means a strict tool call never fitted its
schema ([docs](https://platform.claude.com/docs/en/build-with-claude/structured-outputs/output-that-never-matches)).
Nothing of the reply is run or stored, its cost is counted in full, and the step is sent again at most twice; then the
fallback chain, or an error. A reply with tool calls and a stop reason Locus doesn't know is treated the same, on
Anthropic's API, Bedrock and Vertex (other hosts use names of their own for an ordinary call). Without
calls, an unknown stop reason still ends the reply as an ordinary answer. A call that was still open when a reply stopped
early (the output limit, a refusal) is neither run nor sent back; at the output limit the model is asked to make it again
with smaller arguments (`OutputLimit.CALL_NOTE`).

**Data retention.** The 400 for a model that needs 30-day data retention says what to do and names Claude Opus 5.5, which
doesn't need it (`LlmErrorText.Kind.DATA_RETENTION`). Bedrock's data retention mode, a bare Bedrock id and Vertex's data
sharing have words of their own ([Claude on cloud hosts](anthropic-cloud.md#how-these-refusals-are-handled), #785).

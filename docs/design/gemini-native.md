# Gemini's own API

Issue #326, part 1. Gemini used to be reachable only through its OpenAI-compatible endpoint (`…/v1beta/openai`,
`ApiFormat.OPENAI_CHAT`), which reports no cached or thinking tokens, carries thought signatures only as
`extra_content`, and has no explicit context caching. `GeminiChatModel` (`core/llm`) speaks the Gemini API itself
(`ApiFormat.GEMINI`). Bedrock, Vertex, Azure and a "Test connection" button are not part of this.

Sources, read 2026-12-18 (the ai.google.dev pages now redirect to aistudio.google.com/docs; the `generateContent`
versions are the `?generate-content=true` pages):

- API reference: https://aistudio.google.com/api-reference/generate-content
- Thought signatures: https://aistudio.google.com/docs/thought-signatures.md?generate-content=true
- Thinking: https://aistudio.google.com/docs/thinking.md?generate-content=true
- Function calling: https://aistudio.google.com/docs/function-calling.md?generate-content=true
- Caching: https://aistudio.google.com/docs/caching.md?generate-content=true
- API errors: https://aistudio.google.com/docs/api-errors.md?generate-content=true
- Models: https://aistudio.google.com/api-reference/models

## Who gets it

- The "Google Gemini" preset now adds a provider with `ApiFormat.GEMINI` and `https://generativelanguage.googleapis.com/v1beta`.
- Providers already saved with `OPENAI_CHAT` and `…/v1beta/openai` are not changed: no migration. The compatible
  route stays available through the Custom preset and the agent's `provider_draft` (`api_type: gemini`, which keeps
  its old meaning; `gemini_native` drafts the native format). The draft review lists both.

## Request

`POST {base}/models/{model}:streamGenerateContent?alt=sse`, key in `x-goog-api-key` (never in the URL). Extra
headers and the proxy come with the provider's HTTP client, as for every adapter. The `ChatModel` interface only
streams, so `generateContent` is never called.

- `contents`: `user` and `model` turns, consecutive turns of one role joined. Images, PDFs and [recordings](audio-files.md) go as `inlineData`;
  other attachments as a note naming the workspace file.
- `systemInstruction.parts[].text`.
- `tools: [{functionDeclarations: [...]}]`, sorted by name, with the schema in `parametersJsonSchema` (JSON Schema,
  so type lists with null stay as they are) after refs are inlined. `parameters` takes only Gemini's OpenAPI subset,
  which is what `ProviderSchemas.gemini` rewrites to for the compatible endpoint; it isn't needed here.
- `generationConfig.maxOutputTokens`, and `thinkingConfig` for models not known to lack thinking:
  `includeThoughts: true`, plus `thinkingLevel` on Gemini 3 and 4 or `thinkingBudget` on the models the guide's
  budget table lists (2.5 Flash-Lite, Robotics-ER 1.6, the 2.5 Flash Live native audio preview) when the provider
  sets an effort. The retired `gemini-2.5-pro` and `gemini-2.5-flash` route to `gemini-3.8-flash` and
  `gemini-3.5-flash-lite` (models pages), so they get those models' levels: effort off on 2.5 Pro is `low`. Never both: Gemini 4 answers both with a 400. Levels are fitted to the guide's per-model table
  (`GeminiThinking`); a blank effort sends no level.
- Locus's own output limit isn't sent to an image model (an id with `-image` or `nano-banana`): "setting it can cause
  incomplete or failed requests" ([image generation](https://aistudio.google.com/docs/image-generation.md?generate-content=true),
  read 2026-12-28). A limit the user set still goes.
- A 400 that refuses the level, `includeThoughts` or the output limit gets the request once more without it, and the
  refusal is remembered for half an hour (`RejectedFields`).
- No cache fields: implicit caching is automatic on 2.5 and later. The one exception is a one-off request to a
  Gemini 4 model, which sends `"cacheControl": {"mode": "OFF"}` so it pays for no cache write; a 400 that names it
  gets the request once more without it (`RejectedFields`). See [cost](cost.md#cache-writes-on-gemini-4-784).

## Reply

Each SSE event is a whole `GenerateContentResponse`. Text parts stream as text, `thought: true` parts as reasoning,
`functionCall` parts as tool calls (Gemini's `id` when it gives one the chat hasn't used, else a fresh `call_…` id).
The parts are stored as received in `rawPayload` (`{"parts": [...], "callIds": [...]}`): streamed text pieces are
joined only while neither has a signature, and a part with a signature is kept even with empty text. A picture
(`inlineData` of an image type) is shown and replaced by a note ([reply-pictures.md](reply-pictures.md)).

`usageMetadata`: input is `promptTokenCount + toolUsePromptTokenCount` (the prompt count includes the cached part),
cache reads are `cachedContentTokenCount`, output is `candidatesTokenCount + thoughtsTokenCount` (thinking is billed
as output), reasoning is `thoughtsTokenCount`. No cache writes are reported: from 2027-01-12 Gemini 4's are estimated
from the prompt size (`GeminiCacheWrites`, [cost](cost.md#cache-writes-on-gemini-4-784)).

Usage is reported to the agent once per request (`UsageSoFar` on the first `usageMetadata`), also when the reply then
fails: the agent counts each report as a billed request.

Endings: `STOP` ends the turn (tool use when it has calls); `MAX_TOKENS` and `CONTINUATION` are the output limit;
`SAFETY`, `RECITATION`, `BLOCKLIST`, `PROHIBITED_CONTENT`, `SPII` and the other content filters, and a
`promptFeedback.blockReason`, end as a refusal with the reason as its detail. `MALFORMED_FUNCTION_CALL` and
`MALFORMED_RESPONSE` fail as retryable; `MISSING_THOUGHT_SIGNATURE` fails as is. A body that ends before any
`finishReason` was cut off and is retried.

## Replay

- A Gemini turn goes back as its stored parts, unchanged, except that a picture in it is a note
  ([reply-pictures.md](reply-pictures.md)), and a first `functionCall` part without a
  signature (Gemini 2.5 signs the first part of any type) gets `skip_thought_signature_validator`.
- A Gemini turn sent to Gemini's OpenAI-compatible endpoint (a backup model, a switch mid-task) carries each call's
  signature as `extra_content.google.thought_signature`, the dummy on an unsigned first call.
- A turn from another format is rebuilt from its text and calls; its first call carries
  `skip_thought_signature_validator` (the guide's dummy for calls the API didn't write), or the signature Gemini's
  compatible endpoint returned for it.
- Tool results go as `functionResponse` parts in one user turn after the step's calls, `response.output` or
  `response.error`, with the call's own `id` (none when Gemini gave none). Images a tool showed follow as `inlineData`.

## Errors

Through `httpError` like the other adapters: 429 `RESOURCE_EXHAUSTED` is a rate limit waiting `RetryInfo.retryDelay`
(or `retry-after`), a per-day `QuotaFailure` is a quota; 402 is a billing limit; 401 and 403 are a refused key, and so
is a 400 whose `ErrorInfo.reason` is `API_KEY_INVALID`; a 400 saying the input token count exceeds the maximum is a
context overflow; 500, 503 and 504 are transient. The gRPC `status` is kept as the error code for 4xx only, so
repeated 500s read as a likely request problem, as for other providers. An `error` object inside the stream is classified by its code.

## Not done

- Explicit context caching (`cachedContents`).
- `functionResponse.parts` for tool images (Gemini 3 and later); images follow the responses instead, which every model takes.

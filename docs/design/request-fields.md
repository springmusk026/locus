# Extra request fields and Longest reply

Status: built, *not yet tried on the phone or against a live provider*. Issues: #898, and the first item of #901.
Code: `core/model/.../RequestFieldRules.kt` (what Locus owns), `RequestFields.kt` (reading, checking, merging),
`RequestFieldValues.kt` (placeholders, what counts as secret), `core/llm/.../AddedFieldsChatModel.kt` (refusals),
`core/data/.../network/AddedFields.kt` (vault to request), `feature/settings/.../ProviderFieldsEditor.kt`.

## What it does

Providers and gateways take fields in the request's JSON that Locus doesn't send: `metadata` or `user`, OpenRouter's
`provider` routing, `service_tier`, a gateway's tags, a local server's `chat_template_kwargs`. Settings → Models → a
provider → **Extra request fields** takes a JSON object and adds it to every request to that provider. Nothing is preset
and no provider is treated specially. ChatGPT sign-ins and the phone's own models take none, so the row isn't there.

- The text is checked while it's typed: strict JSON, an object, at most 16 fields, 8,192 characters and 16 levels, no name
  twice. What it adds is listed under it before anything is added.
- Fields go to every request made for the provider: chats, titles, suggestions, summaries, side questions, sub-agents,
  the reviewer, scheduled tasks, backup models and Test connection. Speech requests (own voice) are another API and
  don't get them, and neither do model lists.
- They are merged into the finished body, after Locus's own fields, objects key by key, always in the same order. Bedrock
  signs the merged body.
- The same bytes go out for the whole chat, so the prompt cache keeps working; changing the fields can cost each open chat
  one cache miss, as changing the model settings does.

## What can't be added

`RequestFieldRules` lists, per API, the fields that are Locus's own. The page names the field and says why.

1. **Everything the adapters write.** `RequestFieldsOwnedTest` builds requests for each adapter over several hosts, models and
   options and requires every key in them to be listed, and reads each `buildBody`'s source for the names it writes. A new
   field in an adapter fails the test until it's listed.
2. **Fields that would get around something Locus decides**, though it doesn't send them: tools the provider runs by itself
   with no approval (`plugins`, `web_search_options`, `mcp_servers`), `tool_choice`, a second output limit, other models
   (`models`, `route`), several replies (`n`, `candidateCount`), conversations kept on the server
   (`previous_response_id`, `conversation`), compaction, and the prompt cache.

In an object Locus also writes to, only its keys are owned: `output_config.format`, `stream_options.include_obfuscation` and
`generationConfig.topP` are free, `output_config.effort` isn't. `speed` (Anthropic) and `service_tier` (OpenAI) are written only for
[fast mode](cost.md#fast-mode) and stay free: with one of the user's own, Locus writes none. Names are compared without case and underscores, because
Gemini takes `max_output_tokens` for `maxOutputTokens`. The merge itself also refuses to replace a key.

The second list is what the providers' references had on 2026-12-24: [Messages](https://platform.claude.com/docs/en/api/messages/create),
[Chat Completions](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create),
[Responses](https://developers.openai.com/api/reference/resources/responses/methods/create),
[OpenRouter](https://openrouter.ai/docs/api-reference/chat-completion) and Google's
[discovery document](https://generativelanguage.googleapis.com/$discovery/rest?version=v1beta). A provider can add a field of
its own that runs tools or switches models; one that isn't listed goes through, since the user typed it. Fields that are
allowed can still change the price (`service_tier`) or make a model behave differently. Locus counts
another tier when the reply names it, at the tier's own price where models.dev lists one, else roughly, and the page says so
([cost.md](cost.md#the-model-that-answered-and-its-tier)).

## Values

A value may be a secret, so it's treated as an extra header's is ([network.md](network.md)):

| Where | What is there |
|---|---|
| Settings | The names only (`ProviderNetwork.fieldNames`), covered by the endpoint seal when there are any. |
| Vault | Each value as JSON, `provider-field:<provider id>:<name>`. Removed with the field or the provider. |
| The page | Names and "Value saved in the vault". A value is shown only while it's typed, in a secure window. |
| Backups | With "Include keys and passwords" only. Without it the names come back and show "No value". |
| "What was sent" | The names, each value as `[hidden]`. |
| Errors, Diagnostics, tool output | Scrubbed of the values' strings and long numbers. |

Scrubbing leaves out strings under 6 characters and plain lowercase words of up to 12 letters (`priority`, `anthropic`):
replacing those everywhere would garble ordinary text. Such a value could show in an error that quotes it.

`{chat_id}` in a text value becomes an id made for the chat: an HMAC of the provider and the chat under a random key in the
vault, so it's the same for all of the chat's requests, differs between providers and phones, and isn't Locus's own id.
Helpers send their chat's. Requests of no chat send `none`. `{app_version}` becomes Locus's version. There is no placeholder
for a chat's title, files or text.

## When it goes wrong

- A 400 or 422 that points at an added field (its `param`, its path, or its name in quotes or as a "parameter" in a sentence
  that says something is wrong) says "… refused a field you added to its requests: …", with the provider's words and a button
  to Settings → Models. A sentence that only contains the word, or is about the conversation or a tool's schema, doesn't count.
- A field with no saved value, or one Locus sets itself since an update, stops the request and says so. Nothing is left out
  quietly.

## Drafted providers

`provider_draft` takes `fields` (at most 8). It refuses fields Locus owns and anything that looks like a key, by name or value.
The review sheet lists each with its whole value and a way to remove it, and checks them again for the API type chosen there.
See [provider-drafts.md](provider-drafts.md).

## Longest reply

`ProviderConfig.longestReply`, next to the context window, is the most tokens one reply may use. Empty is what Locus always
did: 64,000 on Anthropic, Responses and Gemini, and nothing on Chat Completions.

| API | Sent as |
|---|---|
| Anthropic | `max_tokens` |
| Responses | `max_output_tokens` |
| Gemini | `generationConfig.maxOutputTokens` |
| Chat Completions, OpenAI and Azure | `max_completion_tokens` |
| Chat Completions, other hosts | `max_tokens`, the name OpenRouter, Groq, Ollama and others take |

- Thinking counts toward it on every API that says ("Thinking tokens count toward your `max_tokens` limit", Anthropic; "including
  thought tokens", Gemini), so the least is 1,024. Locus sends no thinking budget except on the Gemini models that only take
  one; there it's held to half the limit, so the answer has room.
- It has to be below the context window when that is filled in. Locus doesn't know the model's own output limit (model lists
  and the catalogue code don't carry it), so a number above it is refused by the provider, in its words.
- A side job's smaller limit (a title, a summary) still wins where one was sent before. On Chat Completions side jobs were never
  limited, and get Longest reply itself, because a title's 60 tokens could all go to thinking.
- When Gemini refuses a limit the user set, the error is shown; Locus only drops its own default.

## Not done

- Fields per model (the issue leaves them for later).
- Fields on speech requests.

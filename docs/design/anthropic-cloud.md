# Claude on Amazon Bedrock and Google Vertex AI

Part of #326. Both platforms serve Claude through the Messages API, so they run on the existing `AnthropicChatModel`
(format `ANTHROPIC_MESSAGES`); which platform a provider uses follows from its stored address (`AnthropicCloud.parse`),
as Azure's does. No new wire format and no new dependency.

## Sources (read 2026-12-19)

- Claude in Amazon Bedrock (`bedrock-mantle`): https://platform.claude.com/docs/en/build-with-claude/claude-in-amazon-bedrock
- Claude on Amazon Bedrock (`bedrock-runtime`, InvokeModel): https://platform.claude.com/docs/en/build-with-claude/claude-on-amazon-bedrock-legacy
- Claude Models on Google Cloud (Google managed): https://platform.claude.com/docs/en/build-with-claude/claude-models-on-google-cloud/google-managed
- AWS SigV4: https://docs.aws.amazon.com/IAM/latest/UserGuide/create-signed-request.html; test suite: awslabs/aws-c-auth `tests/aws-signing-test-suite/v4`
- Google service-account OAuth: https://developers.google.com/identity/protocols/oauth2/service-account#httprest

## Sources for #785 and #804 (read 2026-12-23)

- AWS, model endpoint availability: https://docs.aws.amazon.com/bedrock/latest/userguide/models-endpoint-availability.html.
  Claude Opus 5.6, Sonnet 5.6, Fable 5.2 and Mythos 5.2 are on `bedrock-runtime` only, not `bedrock-mantle`.
- AWS, Anthropic Messages API on Bedrock: https://docs.aws.amazon.com/bedrock/latest/userguide/inference-messages-api.html,
  and the model cards https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-anthropic-claude-opus-5-6.html,
  …-sonnet-5-6.html and …-fable-5-2.html. `bedrock-runtime` serves the Messages API itself:
  `POST https://bedrock-runtime.{region}.amazonaws.com/anthropic/v1/messages`, model in the body, `anthropic-version`
  header, `"stream": true`, as on mantle. The curl sample with a Bedrock API key sends it as `x-api-key`.
- AWS, endpoints: https://docs.aws.amazon.com/bedrock/latest/userguide/endpoints.html. SigV4 and API keys both work on
  `bedrock-runtime`; its SigV4 service name is `bedrock` (`--aws-sigv4 "aws:amz:us-east-1:bedrock"` in the invoke samples).
  IAM: `bedrock:InvokeModel` and `bedrock:InvokeModelWithResponseStream` on runtime, `bedrock-mantle:CreateInference` on mantle.
- Anthropic, API versioning: https://platform.claude.com/docs/en/api/versioning. `2026-10-21` works on Bedrock for
  Claude 4.7 and later.
- Anthropic, Claude on Amazon Bedrock: https://platform.claude.com/docs/en/build-with-claude/claude-on-amazon-bedrock-legacy.
  These models take only the `global.` and `us.` prefixes (AWS's Sonnet 5.6 card also lists `in.`). A bare id fails in
  most regions with a 400: "Invocation of model ID anthropic.claude-opus-5 with on-demand throughput isn’t supported.
  Retry your request with the ID or ARN of an inference profile that contains this model."
- AWS, data retention: https://docs.aws.amazon.com/bedrock/latest/userguide/data-retention.html.
- Anthropic, data sharing on Google Cloud:
  https://platform.claude.com/docs/en/build-with-claude/claude-models-on-google-cloud/google-managed#data-sharing.
- Anthropic, tool search tool: https://platform.claude.com/docs/en/agents-and-tools/tool-use/tool-search-tool.

## Bedrock

- Stored address: `https://bedrock-mantle.{region}.api.aws/anthropic`, as before. Model ids carry `anthropic.`
  (`anthropic.claude-opus-5-5`).
- Endpoint, chosen per request by the model (#785, `AnthropicCloud.Bedrock.endpoint`, the one place this is decided):
  - Claude Opus 5.6, Sonnet 5.6, Fable 5.2 and Mythos 5.2 (by Claude API id, `AnthropicCloud.RUNTIME_MODELS`, with any
    prefix, in any case, with a `-v1:0` version, or as an inference profile's ARN) → `https://bedrock-runtime.{region}.amazonaws.com/anthropic/v1/messages`;
  - every other model → `https://bedrock-mantle.{region}.api.aws/anthropic/v1/messages`, byte for byte what it was (URL,
    headers, signature, body).
  The stored provider doesn't change: no migration, no new field.
- Both endpoints take the same request: the Claude API's body (model in the body, `"stream": true`), the
  `anthropic-version: 2026-10-21` header, standard SSE back. So the adapter, its tests and Test connection apply to both.
- Why runtime's Messages route and not InvokeModelWithResponseStream: AWS documents `/anthropic/v1/messages` on
  `bedrock-runtime` (Messages API page and the Opus 5.6, Sonnet 5.6 and Fable 5.2 cards), so no `bedrock-2023-05-31`
  InvokeModel body and no AWS event-stream decoder are needed. (#785's text predates that page and assumed both.)
- Auth, from the provider's one encrypted secret:
  - a Bedrock API key → on mantle `Authorization: Bearer <key>` (the page: "pass the token in the x-api-key header or
    as Authorization: Bearer"); on runtime `x-api-key: <key>`, as AWS's curl sample sends it;
  - AWS access keys, stored as `{"accessKeyId","secretAccessKey","sessionToken"?}` (`CloudSecrets.awsKeys`) → SigV4 in
    the provider's region for the endpoint's host and service (`bedrock-mantle` on mantle, `bedrock` on runtime), path
    `/anthropic/v1/messages`, signing `host`, `x-amz-date` and, with temporary keys, `x-amz-security-token`, over the
    exact body bytes sent. `SigV4` is hand-written on `javax.crypto` and reproduces AWS's `post-vanilla`,
    `get-vanilla-with-session-token` and `post-x-www-form-urlencoded` vectors (`SigV4Test`).
  - IAM: runtime needs `bedrock:InvokeModel` and `bedrock:InvokeModelWithResponseStream`, mantle
    `bedrock-mantle:CreateInference`. Keys that work for one may not work for the other.
- Model list: `global.anthropic.claude-opus-5-6`, `global.anthropic.claude-sonnet-5-6` and
  `global.anthropic.claude-fable-5-2` come after the models served on mantle, so a new Bedrock provider still
  starts on the preset's `anthropic.claude-opus-5-5`. `global.` because these models take only `global.` and `us.`
  (`in.` too for Sonnet 5.6, per AWS's card), and `global.` works in any region. Mythos 5.2 isn't listed (Project
  Glasswing only) but is sent to runtime when typed. `in.` joins the prefixes `canonicalModel` and `ModelNames` strip.
- A bare id (`anthropic.claude-opus-5-6`) is a 400 "… with on-demand throughput isn't supported" in most regions. On a
  Bedrock provider a 400 that says "on-demand throughput" becomes `LlmErrorText.Kind.BEDROCK_PROFILE_NEEDED`: put
  `global.` (any region) or `us.` (US regions only) in front of the ID in the model field.

### Data retention on Bedrock

Opus 5.6 and Fable 5.2 (and Fable 5 and 5.1) need the account's or project's data retention mode `aws_review` in the
region; otherwise `bedrock-runtime` answers a ValidationException (400). With it, AWS keeps prompts and replies for up
to 30 days and may review them; it doesn't share them with Anthropic. There's no console switch:
`aws bedrock put-account-data-retention --mode aws_review --region …`. Runtime and mantle
keep separate settings and that command sets only runtime's; mantle's is `PUT /v1/data_retention` on its own host. The
message gives the command for the endpoint that serves the model (`BedrockEndpoint.retentionCommand`). The
runtime's exact words aren't documented (the model listing says "This model is not available under data retention mode
'default'."), so on a Bedrock provider any 400 that mentions "data retention" (any case) becomes
`LlmErrorText.Kind.BEDROCK_DATA_RETENTION`: the model needs `aws_review` in this region, what AWS then keeps, the
command, and that Claude Opus 5.5 works without it. Anthropic's own "must have data retention enabled" passed through
Bedrock gets the Bedrock words, since the Claude Console setting doesn't apply there; on Anthropic's API, Vertex and
gateways it keeps the existing `DATA_RETENTION` words.

## Vertex AI

- Endpoint: `https://{host}/v1/projects/{project}/locations/{location}/publishers/anthropic/models/{model}:streamRawPredict`.
  Host: `aiplatform.googleapis.com` for `global` (the default; newer models are only on global and multi-region),
  `aiplatform.{us|eu}.rep.googleapis.com` for the multi-regions, `{region}-aiplatform.googleapis.com` otherwise.
- Body: the Messages body without `model`, with `"anthropic_version": "2026-10-21"` (the page accepts it alongside
  `vertex-2023-10-16`); no `anthropic-version` header.
- Auth: `Authorization: Bearer <token>`. The secret is either
  - a service-account key file (JSON): Locus signs an RS256 JWT (`iss` = `client_email`, `scope` = cloud-platform,
    `aud` = token endpoint, one hour) with the file's PKCS#8 key (`java.security`), exchanges it at
    `https://oauth2.googleapis.com/token` and caches the token in memory until five minutes before it runs out. Each
    account has its own lock, the token request gives up after 30 seconds, and it carries none of the provider's extra
    headers (`NoProviderHeaders`). A 401 from Vertex drops the cached token and the request is tried once more with a
    new one. A key whose `token_uri` isn't Google's is refused, when it's pasted (`CloudSecrets.vertexKeyProblem`) and
    when it's used, so a crafted file can't send the assertion elsewhere. The key never leaves the phone and is never
    sent to the model.
  - anything else: an access token used as is (`gcloud auth print-access-token`, about an hour).

### Data sharing on Vertex

Requests to Claude Opus 5.6 on Vertex return 403 until data sharing is on, with a message that includes
`requires data sharing`. "Data sharing gives Anthropic access to your prompts to this model and its responses." It's
turned on by consenting to the Advanced AI Safety Addendum in Model Garden, Enable on the model card, then a
`setPublisherModelConfig` request per location with `dataSharingEnabledProvider = ANTHROPIC`. Opus 5.5 doesn't need it.
A Vertex 403 whose body contains `requires data sharing` becomes `LlmErrorText.Kind.VERTEX_DATA_SHARING`: both
steps (Model Garden, then the request for the provider's location), that Anthropic then gets the prompts and replies for this model, and that Claude Opus 5.5 doesn't need it.

### How these refusals are handled

All three worded errors (`AnthropicFailures.worded`) are `LlmFailure.OTHER` and not retryable, with the status and body
kept for Diagnostics: no other key of a pool is tried (`Failover.rotatesKey`), Vertex mints no new token (that's only for
a 401), the fallback chain doesn't treat it as a refused key (`Failover.switchesNow`), and nothing says the key is wrong. Words for each are in
`feature/chat` in English, Spanish, Portuguese and Simplified Chinese (`CloudErrorTextUiTest`). Look-alikes stay what
they were: the same words from another host or with another status (a 429 about on-demand throughput is still a rate
limit, a plain Vertex 403 still a refused key). Tests: `CloudRefusalsTest`.

## What cloud hosts don't get

Both pages list the Models API, server-side fallback (`fallbacks`), server tools and the Files API as unsupported, and
neither lists the betas Locus sends to Anthropic's own API. The tool search tool page (read 2026-12-23) says tool search
is now available on Bedrock and Vertex, but Locus doesn't turn it on there yet (a separate change). On Bedrock and
Vertex Locus sends no `anthropic-beta` header (no thinking progress updates, no server-side compaction, no task
budgets), no `fallbacks`, no tool search and no strict tools; the agent compacts long chats on the phone instead (`AnthropicChatModel.compactsOnServer(model, baseUrl)`).
`thinking: {"type": "adaptive", "display": "summarized"}` is sent as on Anthropic's own API (#895): the
[configuration page](https://platform.claude.com/docs/en/build-with-claude/thinking/reference/configuration) (read
2026-12-23) lists both Bedrock endpoints and Google-managed Vertex as stable, and says `display` changes neither the
answer nor the bill. The model is looked up without its prefix, ARN, `-v1` / `-v1:0` or date (`AnthropicCloud.apiModel`). A cloud
that refuses the field gets the request again without it (`ChosenThinking.refuses`), and for half an hour after.
Of the models that think only when asked, Bedrock gets it for Opus 4.8 and 4.7: Opus 4.6 and Sonnet 4.6 aren't in the
model table of the `bedrock-mantle` endpoint, where Locus sends them. An application inference profile's ARN doesn't
name its model, so nothing is sent for one.
Effort and the rest of the 2026-10-21 request shape are sent, with capabilities looked up by the Claude API id
(`AnthropicCloud.canonicalModel`: `us.anthropic.claude-opus-4-8` → `claude-opus-4-8`, `claude-haiku-4-5@20251001` →
`claude-haiku-4-5-20251001`). The model list is the ids each page documents (`AnthropicCloud.BEDROCK_MODELS`,
`VERTEX_MODELS`), without a request, each with its context window from Anthropic's models overview ("All models":
Claude Haiku 4.5 200,000 tokens, every other listed model 1,000,000; `AnthropicCloud.documentedContextWindow`), so
picking one stores it (#671). A provider with no saved window still compacts on the phone: `compactionSetup`, the
header's meter and `/context` use the documented window of the model's Claude API id, or 200,000 (the smallest
current Claude window) for an id the table doesn't have (`PlatformContextWindow`). The long-context price step is
looked up by the Claude API id too, so `us.anthropic.claude-haiku-5-5` compacts below 100,000 as Haiku 5.5 does.

Saving a Bedrock or Vertex provider doesn't check its credential (#676): the built-in list would say any key works, and
every request these platforms take is paid. Settings says it was saved but not checked and points to Test connection;
onboarding says the same and leaves it to the Check step (`KeyCheck.NotChecked`, `ProviderCheck.NotChecked`).

## Pasted and stored credentials

- Typed keys, secrets and tokens lose every space and line break (`CloudSecrets.cleanCredential`), and so do stored
  ones when they're read, so a key saved with a line break before typed keys were cleaned works. A value that still
  has a character outside printable ASCII is refused before the request with an error that doesn't quote it
  (`AnthropicCloudAuth.sendable`), on Bedrock and Vertex alike.
- Scrubbing: a stored cloud credential counts only its secret parts (`CloudSecrets.secretParts`): the three AWS values,
  or a key file's `private_key` (whole, its base64 body and each line) and `private_key_id`. The file's project ID,
  client email and `googleapis.com` addresses are public and stay visible. Only a provider's key is read this way;
  any other vault entry is scrubbed whole.
- Errors: a provider's key and backup keys are scrubbed from its errors (`errorSecretValues`), but not a key or piece
  shorter than 8 characters or found in the provider's address (`ollama`, `none`), which would turn a network error
  into something else. A scrubbed network error stays an `IOException` of its class (`scrubbedError`).

## UI

Settings → Models → Add a model provider and the onboarding provider step: the region (Bedrock) or the project ID and
location (Vertex) replace the address field (`CloudFields`), with "Requests go to …" under a valid form and a reason
under a wrong value. The key field becomes `CloudCredentialFields`: Bedrock switches between "Bedrock API key" and
"AWS access keys" (access key ID, secret access key, optional session token); Vertex takes the key file or a token,
says why a pasted JSON isn't a usable service-account key, and fills a blank project ID from the file. Backup keys
aren't offered for cloud providers. Test connection works through the same adapter.

## Prices

Costs come from models.dev when model details are on, as for every provider (`ModelCatalogIndex.lookup`, `CloudPrices`).

- **Listed ids.** models.dev lists Bedrock's ids with their own prices: a bare or regional id (`anthropic.claude-opus-5-5`,
  `us.anthropic.…`) at 1.1 times the `global.` one. Those are used as they are. Of the 13 ids Locus lists only
  `anthropic.claude-haiku-4-5` is missing (compared with `https://models.dev/api.json` on 2026-12-27).
- **Other ids** are looked up by their Claude API id (`AnthropicCloud.apiModel`: no region, `anthropic.`, version or date), so a new
  model or region has a price as soon as models.dev lists the model at Anthropic. Its retirement date isn't taken over. The price is
  only ever Anthropic's own: on 2026-12-27 that list no longer had Sonnet 4.5, and the first reseller that did asked 10% more for it.
  Without Anthropic's entry the cost is unknown.
- **Regional addresses.** "Regional and multi-region endpoints include a 10 percent premium over global endpoints", starting with
  the Claude 4.5 models ([pricing](https://platform.claude.com/docs/en/about-claude/pricing), read 2026-12-27; the
  [Bedrock](https://platform.claude.com/docs/en/build-with-claude/claude-in-amazon-bedrock#regions) and
  [Google Cloud](https://platform.claude.com/docs/en/build-with-claude/claude-models-on-google-cloud/google-managed#global-multi-region-and-regional-endpoints)
  pages say the same). So a Vertex location other than `global`, and a Bedrock id priced by its Claude model without `global.`, count
  1.1 times the global price. That's worked out, not listed, so the cost is marked rough.

## Tool search blocks off Anthropic's API (#804)

A chat that used Anthropic's tool search has `server_tool_use` blocks for the search and `tool_search_tool_result`
blocks whose `tool_reference`s name deferred tools. A request sends the deferred tools' definitions only when it uses
tool search (`toolSearchFor`: Anthropic's own API, a listed model, deferred tools), so a request that doesn't (Bedrock,
Vertex, a gateway, a model without it) was refused: "Tool reference '…' not found in available tools" (tool search
tool page: when "a `tool_reference` points to a tool not in your `tools` array"). Such a request now leaves the search
blocks out (`AnthropicHistory.forWire`, as for `fallback` blocks): every `tool_search_tool_result`, and each
`server_tool_use` that a result answers or whose name starts with `tool_search_tool`. Other server tools' blocks stay.
The found tools' `tool_use`/`tool_result` pairs stay. A turn left with no blocks sends no message (the user turns
around it merge). The stored chat never changes, so back on Anthropic's API with tool search everything is sent as
before, and chats without search blocks send exactly what they did. Thinking made after a search was signed over a
prefix that had the blocks, so leaving them out can be refused as a binding mismatch; `ThinkingBinding` recovers as on
any host (the drop-block setting, then no thinking blocks). Tests: `ToolSearchOffHostsTest`.

## Not verified

No live AWS account or Google Cloud project was used: requests are checked against the documented formats with
MockEngine, and signing against AWS's published vectors. The regional premium under "Prices" is worked
out from Anthropic's pages, not compared with a bill. For #785 and #804 in particular:

- That the SigV4 service name for `bedrock-runtime`'s `/anthropic/v1/messages` route is `bedrock`: AWS documents it for
  the invoke samples; for this route it's inferred.
- The runtime's exact words for a model that needs `aws_review` (any 400 mentioning "data retention" is matched).
- Vertex's full 403 body for data sharing (only "requires data sharing" is documented and matched).
- That Bedrock and Vertex pass the prefix-check refusal through in Anthropic's words, which `ThinkingBinding` matches.
- Whether these hosts accept a replayed `tool_use` naming a found tool that the request's `tools` don't define; the
  #804 change keeps those calls, as the issue asks.
- China regions (`cn-…`), where runtime's host ends in `amazonaws.com.cn`; Locus builds `amazonaws.com`.

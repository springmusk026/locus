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

## Bedrock

- Endpoint: `https://bedrock-mantle.{region}.api.aws/anthropic/v1/messages`, standard SSE and the Claude API's body
  (model in the body, `anthropic-version` header). Model ids carry `anthropic.` (`anthropic.claude-opus-5-5`).
- Why `bedrock-mantle` and not `bedrock-runtime`'s InvokeModelWithResponseStream: mantle is the Messages API itself
  (same body, same SSE events), so the adapter, its tests and Test connection apply unchanged; runtime would need the
  older `bedrock-2023-05-31` body and an AWS event-stream decoder. Models served only on runtime (Claude Fable 5.2 and
  Mythos 5.2 at the time of writing) aren't reachable through this preset yet.
- Auth, from the provider's one encrypted secret:
  - a Bedrock API key (bearer token) → `Authorization: Bearer <key>` (the page: "pass the token in the x-api-key header or
    as Authorization: Bearer");
  - AWS access keys, stored as `{"accessKeyId","secretAccessKey","sessionToken"?}` (`CloudSecrets.awsKeys`) → SigV4 for
    service `bedrock-mantle` in the provider's region, signing `host`, `x-amz-date` and, with temporary keys,
    `x-amz-security-token`, over the exact body bytes sent. `SigV4` is hand-written on `javax.crypto` and reproduces
    AWS's `post-vanilla`, `get-vanilla-with-session-token` and `post-x-www-form-urlencoded` vectors (`SigV4Test`).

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

## What cloud hosts don't get

Both pages list the Models API, server-side fallback (`fallbacks`), server tools and the Files API as unsupported, and
neither lists the betas Locus sends to Anthropic's own API. On Bedrock and Vertex Locus sends no `anthropic-beta`
header (no thinking progress updates, no server-side compaction, no task budgets), no `fallbacks`, no tool search and
no strict tools; the agent compacts long chats on the phone instead (`AnthropicChatModel.compactsOnServer(model, baseUrl)`).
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

## Not verified

No live AWS account or Google Cloud project was used: requests are checked against the documented formats with
MockEngine, and signing against AWS's published vectors. Prices for `anthropic.`-prefixed ids aren't looked up in the
catalogue yet; their context windows come from the documented table above.

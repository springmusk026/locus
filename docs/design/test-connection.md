# Azure OpenAI and Test connection

Status: built, checked against Microsoft's documented request format and scripted replies (MockEngine, fake keys), *not yet against a live Azure resource or on the phone*. Part of #326.

Code: `core/model/.../AzureEndpoint.kt` (`AzureEndpoint`, `AzureForm`), `ProviderPresets.AZURE`, `core/llm/.../ProviderAuth.kt`, `ConnectionTest.kt`, `ConnectionVerdict.kt`, `core/data/.../auth/ConnectionTestResult.kt` (`ProviderAccess.testConnection`), `SettingsRepository.testConnection`, `core/ui/.../AzureFields.kt`, `feature/settings/.../ConnectionTestViewModel.kt`, `ConnectionTestSection.kt`, `ConnectionTestText.kt`.

## Azure OpenAI

Only Azure's **v1 API** is supported. Microsoft made it generally available in August 2025 and recommends it going forward ([API version lifecycle](https://learn.microsoft.com/en-us/azure/ai-foundry/openai/api-version-lifecycle)):

- Base URL `https://{resource}.openai.azure.com/openai/v1/` (Foundry resources also answer on `{resource}.services.ai.azure.com`; `{resource}.cognitiveservices.azure.com` is the other host Azure resources use).
- No `api-version` parameter. The request's `model` is the **deployment name**.
- Key auth in the `api-key: <key>` header (the page's REST examples). Entra ID would use `Authorization: Bearer`, which Locus doesn't offer.
- The OpenAI paths under it: `/chat/completions` (streaming, `stream_options.include_usage`, tools), `/responses` and `/models`.

So the preset is `OPENAI_CHAT` on `OpenAiChatModel` with the body OpenAI gets. `ProviderAuth` is the one place an OpenAI-style key goes on a request (Chat Completions, Responses with a key, and the model list): an https Azure host (`AzureEndpoint.isAzure`) gets `api-key` and no `Authorization`; every other host keeps `Authorization: Bearer` as before. A ChatGPT sign-in token is always Bearer. `api-key` is already a credential header for the extra-headers rules (`HeaderRules`), and its value is scrubbed by `FailureText` and `SecretScrubber` (tests in `AzureWireTest`, `SecretScrubberTest`).

The editor (Settings → Models, and onboarding) shows **Resource name or endpoint URL** and **Deployment name** in place of the address and model fields for the preset and for any provider whose address is an Azure resource. `AzureEndpoint.parse` accepts a bare resource name (letters, digits and hyphens, 2 to 64), the endpoint with or without `/openai` or `/openai/v1` (or an endpoint under it), and stores `https://{host}/openai/v1`. The old per-deployment URL, `…/openai/deployments/{deployment}/chat/completions?api-version=…`, is accepted as input only: pasting it fills both fields with the v1 address and its deployment. http, other hosts, ports, logins and unknown paths are refused with a line under the field; Save stays off until both fields are valid. The model list (`GET /openai/v1/models`) names the resource's models, not its deployments, so the editor doesn't offer it as a picker, and neither do the model sheet, "your models", the backup models or the helper model: `ModelDirectory` lists nothing for an Azure OpenAI provider and Settings' pickers offer its deployment alone (`loadPickerModels`), so only the saved deployment is offered (#670). "Azure OpenAI" means an OpenAI format at exactly a resource's v1 address (`AzureOpenAi.matches`, the same test as the editor's Azure fields); other addresses on Azure hosts (Foundry's `/models` path, a Claude-format Foundry address) list their models as before. The save-time check still uses the list, as for other providers. With no context window saved, an Azure chat compacts below the catalogue's window for the deployment's name, else 128,000 ([compaction](compaction.md), #671).

Drafts (`provider_draft`, [provider-drafts.md](provider-drafts.md)) with `openai_chat` or `openai_responses` and an Azure URL are stored at the v1 address, a legacy URL's deployment first among the models. Azure hosts aren't "known" hosts in the review: anyone can own an Azure resource.

## Test connection

Saving a provider checks its key for free (its model list, #553); that says nothing about streaming, usage or tools. Claude on Bedrock and Vertex has no free check (its list is built in), so saving one says it wasn't checked and points here (#676). **Test connection**, under a saved provider's settings, sends **one** small streaming request with the provider's **own saved key only** (`ProviderAccess.chatModel(primaryKeyOnly = true)`: never a backup key, not through the shared key pool, so no key is rested, and no rate-limit or limit-hit reports; the network settings, secret scrubbing and Diagnostics as for chats), with prompt caching off and output capped at 1,024 tokens; the effort setting is kept. The caption beside the button says it sends one request with the saved key and costs a few tokens.

The request asks the model to call a `ping` tool once with `echo: "ok"`. `ConnectionVerdict` reads the outcome into four checks, each passed, failed or not run:

| Check | Passes when | Fails with |
|---|---|---|
| Address and key | the provider answered | wrong key (401, or the provider's own key error such as Gemini's `API_KEY_INVALID`; a 403 is shown as its status and message, since Azure also uses it for disabled public access and network rules), wrong address (404 without a model code), unreachable (DNS, refused connection), timeout (30 s), model or deployment not found (`model_not_found`, `DeploymentNotFound`, "model … does not exist", Gemini `NOT_FOUND` or Anthropic `not_found_error` naming the model), quota, rate limited, or another status with the provider's short message |
| Streaming | events arrived and the reply completed | cut off mid-stream, or a body that wasn't a stream |
| Token usage | the reply reported input tokens | no usage reported, so costs can't be tracked |
| Tool calls | a `ping` call with JSON-object arguments | tools refused by the provider (400, 404 or 422 naming tools or functions), the model answered in text, arguments not JSON, or the output cap reached first |

A failed request is put down to the first check it shows failing; the checks after it are not run (a tools refusal passes the connection and leaves streaming and usage not run). Cancellation is rethrown. Every HTTP adapter goes through it: OpenAI-compatible, Azure, Anthropic, Gemini, Responses and the ChatGPT plan; phone models don't show it.

It tests what's saved: the button is off, with the reason under it, for a provider not saved yet, with unsaved changes, without its key or sign-in, with an address to confirm, or while the phone is offline. A provider that can't answer isn't asked (`ConnectionTestResult.NotRun`). A result lasts until the editor saves or removes the provider (which also covers a new key), or the settings change elsewhere. Every message shown, the provider's or a set-up failure's, is scrubbed with the vault's values first and only then shortened. A saved provider on an Azure host but not at its v1 address (Foundry's `/models` path, an `/openai` root) keeps the plain address field, so it can still be saved as it is.

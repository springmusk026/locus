# Usage & limits

Status: built 2026-12-17. Not yet tried on the phone. Code: `core/llm/.../RateLimits.kt` (header parsing, `ResponseObserver`), `core/data/.../usage/` (`Balances.kt` sources and parsers, `ProviderLimits.kt` the store, `LimitWatchingChatModel.kt`, `UsageLimits.kt` the report and the headline, `UsageLimitsRepository.kt`), `feature/analytics/.../limits/` (the page and its words), and the usage widget in `app/.../widget/`.

The most repeated request in the December research (openai/codex#58530, Happy #2035, OpenMinis, Operit, ACP #3012 and #3027; [market research](../ROADMAP-HISTORY.md#december-2026-opportunities) item 3): see plan usage, balances and limits in one place on the phone. **Usage & limits** is one page, opened from the top of Insights, from the usage widget and from where the question comes up ([Ways in](#ways-in)). It puts together what Locus already knew in three places (Insights' spend, the coding agents' plans, the ChatGPT plan's limit errors) and adds two things it didn't read before: rate-limit headers and, for three providers, the provider's own balance.

## What it shows

**On top**, the limit closest to stopping work (`limitHeadline`): a limit a provider refused requests for and that hasn't reset (a hit with no reset time counts for a day), then a balance the provider says is used up, then the highest share used of an agent's plan window or a key's spending cap; a plain balance only when nothing else is known. The usage widget shows the same line.

**Providers**, each one that needs a key or a sign-in, and a server on the user's network once it answered in the last 30 days (a model on the phone isn't listed: nothing to limit). Most spent first. For each:

- **Spend in Locus**: Insights' 30-day estimate from models.dev prices, with tokens and requests; "Cost unknown" without prices.
- **Balance**, for providers that document a balance endpoint an ordinary key may call (below). For any other nothing is said: nobody can act on a missing balance (2026-12-30).
- **Rate limits** the provider's last response stated, with their time ("Rate limits · As of 9:38").
- **Limit reached**: the last time the provider refused a request for a usage or spending limit (`LlmFailure.QUOTA`), with the reset it gave. The next successful answer clears it.
- **The ChatGPT plan** says that OpenAI doesn't share plan usage with other apps, and links to ChatGPT → Settings → Usage, as OpenAI's [errors and recovery](https://developers.openai.com/siwc/token-sharing-open-source/errors-and-recovery) page recommends for `subscription_sharing_usage_limit_exceeded`. Its `resets_at`, when a limit error carries one, is shown as "Reached at 9:10" with "Resets 14:00" under it.

**Coding agents** with a plan reading or a reported cost: the plan's windows with meters and resets, as [external agents](external-agents.md#plan-quota) reads them (nothing new is asked here), the reading's time, why a check failed, and what the agent said its turns cost in the last 30 days (#508). Antigravity says its plan is in its terminal; OpenCode that it uses its provider's; an agent Locus knows no way to read (a custom one) that it doesn't share its plan.

States: loading, empty ("Add a provider or set up a coding agent…"), checking (a spinner per balance and per plan, and in the top bar instead of Refresh), offline and other failures (the last reading stays, with its time and why), not checked yet, unsupported. "Open Insights" at the end goes back to Insights, or opens it from the widget.

## Ways in

Added 2026-12-23 (#842): the page was built, but only Insights and the widget led to it. Links are provided once at the app root (`ProvideUsageLinks`, core/ui `UsageLinks.kt`), as Settings links are, and Back returns to where the link was.

| From | Opens |
|---|---|
| `/usage` (or `/limits`) in a Locus chat ([built-in commands](saved-prompts.md#built-in-commands)) | The page with the chat's provider first |
| Settings → Models → **Usage & limits**, whose second line is the page's own headline, or what the page holds when no limit is known | The page |
| A run stopped by a usage, spending or rate limit (`LlmFailure.QUOTA`, `RATE_LIMIT`): the banner, also with queued messages, and its Details | The provider that refused first, a backup's own when it was the backup |
| The task budget's pause, and the notice after stopping at it | The chat's provider first |
| A task's details, under what it cost | The chat's provider first |
| The model picker, under the model in use: one line with the provider's limit, only once it's reached, out of balance or at least 80% used (`nearLimit`) | That provider first |
| Test connection, when the provider says out of credit or rate limited | That provider first |
| `/usage` (or `/limits`) in a coding agent's chat ([below](#in-a-coding-agents-chat)) | That agent first |
| A coding agent's usage sheet, at the end, under its plan | That agent first |
| A coding agent's error about a limit, between Retry and Open link | That agent first |

The tightest limit is the page's one filled surface, in its state's colour; with "Limit reached" (or "Out of balance") and when it works again, or "Closest to a limit" from 80%. Near or reached, it ends in what to do: ChatGPT's usage page for that plan, "Choose another agent" (Coding agents) for a coding agent's, or "Choose another model" (Settings → Models and network). Each provider and agent is a joined list under it; a limit has its amount beside its name, a meter, and its reset under that. What couldn't be read is said in amber, and one note at the end says where the figures come from. The look: joined, chosen by the owner from pictures, 2026-12-30 ([design system](design-system.md#look-c-parts)).

Opened for a chat, the page has a **This chat** section under the headline with that provider's card (`UsageLimitsRoute.providerId`) or that coding agent's (`agentId`); the others follow as usual. When the page has nothing for the provider (a model on the phone), the section isn't shown. A coding agent is always there (`UsageLimitsInputs.chatAgent`), and with nothing read its card says why. None of the links reads anything new: they use readings Locus already has, and balances are still read only when the page opens or on Refresh.

### In a coding agent's chat

Added 2026-12-24 (#842). Code: `AgentUsage.kt` (feature/chat), `AgentLimitErrors.kt` (core/data).

**Whose `/usage`.** A word the agent has is always the agent's, as for `/context`. Claude's adapter answers `/usage` itself ([source](https://github.com/agentclientprotocol/claude-agent-acp/blob/v0.118.1/src/usage-markdown.ts)), and Kiro documents [one](https://kiro.dev/docs/reference/slash-commands/) (its docs don't say whether ACP clients are told of it); both read 2026-12-24. Such a command, once the agent lists it, stays first in the list, and picking or sending it goes to the agent. Locus's command then takes the word that's left, `/limits`, and is still listed while `/usage` is typed, so both can be seen and told apart by icon and words. An agent with both words keeps both, and Locus's command isn't listed (the usage sheet still links to the page). Sent as a whole message, a word that's Locus's opens the page and isn't sent to the agent. While the agent starts for the first time its commands aren't known, so a `/usage` sent then waits for it like any message; picking Locus's row opens the page.

**On a computer.** A chat over SSH may use another account there, and Locus reads plans on the phone only. The agent's card then says which computer the chat runs on (`UsageTarget.host`) and either that the plan isn't read there or that the plan shown is this phone's.

#### Coding agents' limit errors

ACP v1 has no released error for a limit, so `AgentLimitErrors` goes by what the agent states, then by its words. Sources read 2026-12-24:

| Agent | What it sends |
|---|---|
| Claude, Codex | `-32003` "Quota exceeded", from ACP's [draft errors](https://github.com/agentclientprotocol/agent-client-protocol/blob/main/docs/protocol/v1/draft/error.mdx); else `-32603` with `data.errorKind` `rate_limit` or `billing_error` ([claude-agent-acp v0.118.1](https://github.com/agentclientprotocol/claude-agent-acp/blob/v0.118.1/src/result-end.ts)) or `data.codexErrorInfo` `usageLimitExceeded` ([codex-acp v2.17.0](https://github.com/agentclientprotocol/codex-acp/blob/v2.17.0/src/CodexEventHandler.ts)) |
| OpenCode | `-32603` with `data.errorName` `provider.free-limit`, `go-limit`, `budget-limit`, `quota`, `rate-limit` and others, and `data.status` ([v2.5.1](https://github.com/anomalyco/opencode/blob/v2.5.1/packages/cli/src/acp/error.ts)); newer versions send `-32003` for `provider.quota` |
| Gemini CLI | the HTTP status as the code: `429` ([source](https://github.com/google-gemini/gemini-cli/blob/main/packages/cli/src/acp/acpSession.ts)) |
| Kiro, Copilot | words only: "You've reached your monthly usage limit" ([Kiro #12313](https://github.com/kirodotdev/Kiro/issues/12313)), "The request was throttled by the service" ([Kiro #11201](https://github.com/kirodotdev/Kiro/issues/11201)), "You have no quota" ([copilot-cli #730](https://github.com/github/copilot-cli/issues/730)) |

The phrases are ones only a limit has: a full context window, a token limit and a full disk's quota don't count. An agent that ends its turn normally and only writes in its reply that a limit was reached gets no banner, so no link.

## Balances

Only the documented endpoint on the provider's own host, with the key the user already saved for that provider, through that provider's own HTTP client (its proxy, extra headers and CAs). Matched by the exact host of an `https` base URL (`BalanceSource.of`); a look-alike host, plain `http` or another format is never asked.

| Provider | Endpoint | What's read | Docs |
|---|---|---|---|
| OpenRouter | `GET https://openrouter.ai/api/v1/key` | `effective_budget` (`limit_usd`, `remaining_usd`, `reset_interval`, `resets_at`), else `limit`, `limit_remaining`, `limit_reset`; `usage_monthly`; `free_model_daily_requests` (only when `is_free_tier`: it's reported for every account). A budget whose `scope` isn't `key_limit` (a guardrail, member or workspace budget) is labelled "Spending limit", not the key's | [limits](https://openrouter.ai/docs/api/reference/limits) (any key may call it; the account's total credits need a management key, so they're not read) |
| DeepSeek | `GET https://api.deepseek.com/user/balance` | `is_available`, `balance_infos[].currency` and `total_balance` | [get user balance](https://api-docs.deepseek.com/api/get-user-balance) |
| Moonshot (Kimi) | `GET https://api.moonshot.ai/v1/users/me/balance` | `code` 0, `data.available_balance` (USD) | [balance](https://platform.kimi.ai/docs/api/balance) |
| OpenAI | not read | the [usage and costs APIs](https://developers.openai.com/api/reference/resources/admin) need an admin key | |
| Anthropic | not read | the [usage and cost API](https://platform.claude.com/docs/en/manage-claude/usage-cost-api) needs an Admin API key | |
| ChatGPT plan | not read | no documented usage endpoint or headers for Sign in with ChatGPT | |

Locus never asks for a bigger key than the one it has. An answer in another shape is "unreadable", never a guess. A 401 or 403 drops the old reading (it may have been another key's); offline and other failures keep it with its time. With backup keys, only the provider's own key is asked.

**When.** When Usage & limits opens, for balances whose last good reading is older than 15 minutes (a failed read is tried again on the next open), and on its Refresh (all of them). Reads wait for the saved file to load, so a cold start from the widget never replaces a saved reading with an empty one. A key replaced within 15 minutes of a read shows the old key's balance until Refresh or 15 minutes pass (*accepted*: no fingerprint of a key is stored to tell them apart). Never in the background: closing the page stops nothing because nothing runs. One provider at a time, 20 seconds each at most.

## Rate limits

Read from the headers of responses Locus already gets (`ResponseObserver`, called in each model's `execute` before the body), so nothing is sent for them:

- OpenAI and Groq (and hosts that copy them): `x-ratelimit-{limit,remaining,reset}-{requests,tokens}`, the reset a duration ("1s", "6m0s", "2m59.56s"). [OpenAI](https://developers.openai.com/api/docs/guides/rate-limits), [Groq](https://console.groq.com/docs/rate-limits) (whose request headers are per day and token headers per minute).
- OpenRouter sends `X-RateLimit-*` only with a 429, so its rows show no rate limits; a bare-number reset that would be an epoch timestamp, an infinity, or more than 31 days is dropped, never shown as a wait.
- Anthropic: `anthropic-ratelimit-{requests,tokens,input-tokens,output-tokens}-{limit,remaining,reset}`, the reset in RFC 3339. [Anthropic](https://platform.claude.com/docs/en/api/rate-limits#response-headers).

OpenRouter sends `X-RateLimit-*` only on a 429 ([limits](https://openrouter.ai/docs/api/reference/limits)), and the ChatGPT plan documents none, so those usually show no rate limits. Only counts and times are kept; no workspace or request id.

## Limits reached

A `LlmFailure.QUOTA` refusal (`LimitWatchingChatModel`) notes the provider and its reset: the ChatGPT plan's `resets_at`, OpenRouter's budget `resets_at` (its 403 with `error.metadata.limit_source` `openrouter_*` is now a spending limit, not a key problem; [errors](https://openrouter.ai/docs/api/reference/errors-and-debugging)), else now plus a `retry-after`. With no reset it counts for 24 hours. The widget's line and the page work it out again at the next reset or staleness (`nextLimitChange`; the page also once a minute while open), so "Limit reached" never outlives the limit. The next successful answer from that provider clears it.

## What's kept

`usage-limits.json` in no-backup storage: the last rate limits and limit hit per provider id, and the last good balance reading. No key, no key label, no account id. Written at most every 2 seconds. Agents' plans stay in `agent-quota.json` as before.

## The usage widget

`UsageWidgetModel.limit` is the headline above. It shows under the tokens when the widget is tall enough (`WidgetLayout.usage`, `hasLimit`), in the error colour at a limit. A tap opens Usage & limits (`LaunchActions.USAGE_LIMITS`) instead of Insights. Names on it are a provider's or an agent's, never a chat's, so Lock Locus doesn't hide it ([android bridge](android-bridge.md#the-usage-widget)).

## Privacy

Redirects: the balance GET uses the provider's shared client, whose Ktor `HttpRedirect` drops `Authorization` on a change of host and won't follow https to http; the three endpoints don't redirect.


A provider whose balance Locus reads says so on the [privacy map](privacy-map.md) ("Its balance is read on Usage & limits, with its key"). The request goes to the same host the provider's chats go to, with the same key. Nothing else leaves the phone for this page.

## Tests

`RateLimitHeadersTest` (OpenAI's, Groq's and Anthropic's documented samples, durations, junk, and that each model tells the observer), `BalanceParsersTest` (each provider's documented sample, capless and spent OpenRouter keys, other shapes, host matching), `ProviderLimitsTest` (headers, a success clearing a hit, each failure state, the 15-minute rule, an unconfirmed address, the file across a restart, the quota watch), `UsageLimitsTest` (rows, sorting, agents, the headline's order), `WidgetLayoutTest` (where the limit line fits), `PrivacyMapTest`, `UsageLinksTest`, `ChatUsageTest` and `AgentUsageTest` (each way in and what it opens), `AgentLimitErrorsTest` (each agent's limit errors, and errors that aren't), `AppNavigationTest` (Back). Screenshots: `usage-limits`, `usage-limits-plan`, `usage-limits-empty`, `usage-limits-loading`, `usage-limits-from-chat`, `usage-limits-from-agent-chat` (and `-computer`, `-computer-unread`), `usage-limits-from-opencode-chat`, `usage-limits-from-custom-agent-chat`, `usage-link-*` (the chats' links) and `settings-models-usage`, in light, dark and 200% font.

Not verified on the phone: a real OpenRouter, DeepSeek or Moonshot answer (the parsers follow the docs' samples), and which OpenAI-compatible hosts beyond OpenAI and Groq send the headers.

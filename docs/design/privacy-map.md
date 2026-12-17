# Where your data goes: the privacy map

Status: built 2026-12-08. Not yet tried on the phone. Code: `feature/settings/.../PrivacyMap.kt` (the map, a plain function over the settings), `PrivacyViewModel.kt` (reads the stores), `PrivacySettings.kt` (the page); the host each built-in integration calls is `Integration.host` in `core/agent/.../integrations/Integrations.kt`.

Settings → About & privacy → **Where your data goes** lists everything that can leave the phone with the settings as they are now: to whom (a host, where Locus knows it), what, and when. It's built from the app's real configuration, not from fixed copy, so it changes as the user adds a provider, a key or a connector. Every row opens the control that changes it. The pattern is ChatGPT's Privacy Center (release notes, 2026-09-21), which gathers memory, data and connected-app controls on one page (item 7 of the 2026-12-08 feature research).

It adds no data collection: the view model reads settings, the vault's key *names*, the agent's connector files and the update setting. The only values read out of the vault are the addresses the Integrations sheets already show (Gotify, Matrix, webhook, the mailbox's servers). ntfy's topic URL is itself the secret, so the map says "the address you saved" instead of its host.

## Sections

| Section | Built from | Opens |
|---|---|---|
| AI models | each provider: name, host from its base URL (port kept when it isn't the scheme's), the proxy its requests go through (its own mode: the default proxy, its own, or direct); chips for default, helper and backup model; a model on the phone says nothing leaves; a provider whose balance [Usage & limits](usage-limits.md#balances) reads (OpenRouter, DeepSeek, Moonshot: `BalanceSource.of`) adds "Its balance is read on Usage & limits, with its key" | Settings → Models |
| Helper model, reviewer, model details | `helperProviderId` / `helperAutomatic`; `reviewerMode` (the reviewer runs on the helper model, or each chat's own: `ReviewerModel`); `modelCatalog` (the models.dev list) | Extras, Permissions, Models |
| Web | `web_search`'s service: the first of `Integrations.searchOrder` with a key, as the tool picks it; Firecrawl's page reading; direct requests (`fetch_url`, the browser; WebView's Safe Browsing is left at Android's default); Open-Meteo and Wikipedia | Integrations, Permissions |
| Services and connectors | built-in integrations with a key (search and channels aside), with `Integration.host`; every connector in Library → Connectors with its host, or "runs in Linux on this phone" for a local MCP server | Integrations, Library → Connectors |
| Messages and mail | Telegram (with approvals, and remote mode while it lasts), ntfy, Gotify, Matrix, webhook, the agent's mailbox | Integrations |
| Your machines (SSH) | each SSH host | SSH |
| Coding agents and voice | the external agents (run in Linux or over SSH, talk to their own vendor under their own sign-in; Locus passes them no keys: [external agents](external-agents.md#security); an agent chat's helper-model title, when a helper is chosen, sends only the user's own messages, never the agent's replies: [titles](external-agents.md#titles)), the user's custom agents by name; speech recognition ([voice mode](voice-mode.md#speechrecognizer)) | Coding agents, Voice |
| Locus itself | the update check from `UpdateInfo` (daily, Check now only, off, not in this build, the store's job, or in the Play build installed from Play, Google Play's in-app updates through the Play Store app: [updates](updates.md#play-build)); no analytics or crash reporting (crash details stay in [Diagnostics](diagnostics.md) until shared); downloads the user starts (on-device models, Linux packages, skills) | About, Diagnostics |
| Locus itself: reports | only in a build with `-Plocus.reportUrl` (the Google Play build): the host a reply's Report sheet posts to, and what a report holds (the reply, reason, note, model, app version, and the user's message only when turned on), sent only on Send ([report a reply](report-reply.md)) | Activity |
| Stays on this phone | files, memory and chats; keys and passwords; backups (`allowBackup="false"`, so only the file the user picks) | Backup |

Each section that can be empty has an empty row that says what that means ("Nothing is sent until you add one", "Notifications stay on this phone") and opens the place to set it up. While the settings load the page shows `LoadingState`.

A connector's host is the only place its key goes. Both `connector_call` and remote MCP connections refuse a redirect to another origin rather than follow it with the key ([redirects](mcp-connectors.md#redirects-on-remote-mcp-connections-2026-12)), so the host the map shows is the whole story. The same goes for what stays on the phone: the workspace the Files app shows follows Lock Locus ([the workspace in other apps](app-lock.md#the-workspace-in-other-apps)), and logcat gets a provider error's status, never its body.

**Fix with a coding agent** ([fix with agent](fix-with-agent.md), 2026-12-17) adds no row: it sends nothing by itself. It puts a draft in a new chat's box: what failed, the command, its exit code, the last 60 lines (at most 4,000 characters) of the output the failing screen showed or a crashed service's log, Alpine's version, the CPU, Android's and Locus's versions, and for an agent's install its package versions. Every part is cleaned of escapes, then scrubbed of the vault's values, running local MCP servers' environment values, known credential shapes and credential-named flag values, before it is cut; with the vault unreadable, a service's log and a server's stderr are left out. No file contents, environment values or chat history go in. Only when the user sends it does it go where that chat's messages go (its model's provider, or the coding agent under its own sign-in), as listed above.

"What was sent" exists per reply (a reply's ⋯ menu, kept in memory for recent requests only), so the map can't link to one request; the models section says where to find it. Activity, the log of every action, is linked at the bottom.

## Navigation

Rows open other Settings pages, so Settings keeps a trail of the pages opened inside it (`SettingsTrail`): back from Models opened on the map returns to the map, not to the hub. Opening a page already on the trail cuts back to it. A page a "Settings → X" link opened still leaves Settings on back, and `settingsBack` is the fallback when the trail holds only that page.

## Tests

`PrivacyMapTest` covers each source (providers and proxies, helper and reviewer, search order, built-ins and connectors, channels with their hosts, remote mode running out, SSH and custom agents, each update state, hosts) and the trail. `IntegrationHostsTest` checks that every `Integration.host` is a host the integrations' code really calls. Screenshots: `settings-privacy`, `settings-privacy-empty`, `settings-privacy-loading`.

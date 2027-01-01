# Model retirements: saying so, offering the replacement, never switching silently (#781)

Model makers retire models on their own APIs. A request to a retired model fails with a "model not found" error, which
on its own reads like a typo in Settings. Locus now knows the retirements its users are most likely to meet, says
so before the day and after it, and offers the replacement. Only a tap changes a model.

## The table (core/model `ModelRetirements`)

Looked up by (API format, address, model id) and a clock passed in. Each row has the day (a UTC calendar day), the
replacement, and whether the maker gave a firm day or only a plan. Checked on the makers' pages on 2026-12-22; OpenAI's speech models and Alibaba Cloud on 2026-12-25 (#973).

| Maker, host | Day | Models | Replacement |
|---|---|---|---|
| OpenAI, `api.openai.com` ([deprecations](https://developers.openai.com/api/docs/deprecations)) | 2027-01-14, firm | `gpt-4o`, `gpt-4o-2024-08-06`, `gpt-4o-2024-11-20`, `gpt-4o-mini`, `gpt-4o-mini-2024-07-18`, `gpt-4.1`, `gpt-4.1-2025-04-14`, `gpt-4.1-mini`, `gpt-4.1-mini-2025-04-14` | `gpt-6-luna` |
| | 2027-01-06, firm | `tts-1`, `tts-1-hd`, `gpt-4o-mini-tts`, `gpt-4o-mini-tts-2025-03-20`, `gpt-4o-mini-tts-2025-12-15` | none that works in Locus |
| | 2027-04-01, firm | `gpt-5.4-nano`, `gpt-5.4-nano-2026-03-17` | `gpt-6-luna` |
| | 2027-04-01, firm | `gpt-5.1`, `gpt-5.1-2025-11-13`, `gpt-5.3-codex` | `gpt-6.2-sol` |
| | 2026-12-11, firm (already off) | `gpt-5`, `gpt-5-2025-08-07`, `gpt-5-pro`, `gpt-5-pro-2025-10-06`, `o3`, `o3-2025-04-16`, `o3-pro`, `o3-pro-2025-06-10` | `gpt-6.2-sol` |
| | | `gpt-5-mini`, `gpt-5-mini-2025-08-07` | `gpt-6.1-terra` |
| | | `gpt-5-nano`, `gpt-5-nano-2025-08-07` | `gpt-6-luna` |
| Anthropic, `api.anthropic.com` ([model deprecations](https://platform.claude.com/docs/en/about-claude/model-deprecations)) | 2027-01-22, firm | `claude-opus-4-5`, `claude-opus-4-5-20251101` | `claude-opus-5-6` |
| | 2026-11-30, firm (already off) | `claude-sonnet-4-5`, `claude-sonnet-4-5-20250929` | `claude-sonnet-5-6` |
| Moonshot AI, `api.moonshot.ai` and `api.moonshot.cn` ([pricing](https://platform.kimi.ai/docs/pricing/chat), [models](https://platform.kimi.ai/docs/models)) | by the end of 2026-12, planned | `kimi-k2.6`, `kimi-k2.7-code`, `kimi-k2.7-code-highspeed` | `kimi-k3.1-pro` |
| Alibaba Cloud Model Studio, pay-as-you-go [addresses](https://www.alibabacloud.com/help/en/model-studio/base-url) ([offline page](https://www.alibabacloud.com/help/en/model-studio/model-depreciation)) | 2027-01-19, a day that may change | `qwen3.5-plus`, `qwen3.5-plus-2026-02-15`, `qwen3.5-plus-2026-04-20`, `qwen3.5-397b-a17b` | none named |
| | 2027-03-01, a day that may change | the 32 chat models of the page's long list, among them `qwen-plus`, `qwen-max`, `qwen-flash`, `glm-5`, `kimi-k2.5` (all in `ModelRetirements`) | none named |

- **Firm and planned.** A firm model is "after" from 00:00 UTC on its day. Moonshot wrote "We plan to retire all K2
  series models by the end of December 2026", so its rows are a plan for 2026-12-31: "after" starts at 00:00 UTC on
  2027-01-01, and nothing says they are certainly off. Before, they say Moonshot AI *plans to* retire them; after,
  that it *planned to*, so the model may no longer answer.
- **A planned day.** Alibaba Cloud gives days "subject to the actual change time" (`PLANNED_DAY`): the texts name the day
  but say it *plans to*, and from 00:00 UTC on that day that the model may no longer answer.
- **No replacement.** `replacement` is null when the maker names none, or none that does the same job here: OpenAI points
  its speech models to `gpt-realtime-2.1-mini`, which its page says "can't run on `/v1/audio/speech`". The texts then say
  to choose another model, and nothing offers a switch.
- **Alibaba Cloud's addresses** are the four shared DashScope hosts and `<workspace>.<region>.maas.aliyuncs.com`, the trial
  one included. The Coding Plan and Token Plan addresses aren't: the page says a retirement covers those only where its
  announcement says so. The images, video, speech and embedding models on its list can't be chosen in Locus, so they
  have no rows; neither has `qwen3.6-flash`, which goes only in the US deployment mode.
- **Anthropic's page names Claude Opus 5.6 or Opus 5.5 for Opus 4.5.** It says to move to 5.6, or to 5.5
  without 30-day data retention, which 5.6 needs. Locus offers 5.6; a refusal for that says so and names 5.5.
- **Ids match exactly**, with or without the date suffix the maker lists, in any case. Never by prefix:
  `gpt-4o-audio-preview`, `tts-1-1106` and `gpt-4.1-nano` are not on the list.
- **Only the maker's own API.** Azure, Bedrock, Vertex, OpenRouter and other resellers set their own dates, local
  servers have none (one that serves its own `tts-1` is never warned about), and the ChatGPT plan sign-in isn't the API, so none of them gets a row.
- **No Gemini rows.** Google routes retired ids to their replacements, and calls the Gemini 3.1 Flash-Lite date the
  earliest possible one.

`ModelRetirements.status` also says whether to warn: from 60 days before "after" (`NOTICE`), and from then on.

## What the user sees

Nothing switches on its own. Every "Switch to" goes through the path the user would take by hand.

1. **Model rows.** The model sheet (chat and Home) and the model browser show a caution chip on a retiring row:
   "Retiring 14 Jan 2027" (the day in the language's format), "Retiring by Dec 2026" (planned), "Switched off",
   "May be switched off" (a plan past its day). A model the models.dev catalogue marks `deprecated` with no row in
   the table says "Being retired". The labels show whatever the date.
2. **The chat's banner.** While the chat's model is within 60 days of its day or past it, the dock shows a caution
   banner (`RetirementBanner`, a design-system `Banner`): who retires it and when, or that it was switched off, and
   the replacement, with **Switch to GPT-6 Luna**, the model sheet's own `setModel`. It comes after every run banner
   (an error, a notice, unsent messages, "no reply") and only shows when none of them does, so it never hides a run
   error. **Dismiss** hides it for that chat, model and phase: the banner comes back once when the model goes from
   "retiring" to "switched off". Dismissals are kept in a small preferences file (`RetirementNotices`), not the
   database; a lost file only shows a banner again.
3. **Settings.** Settings → Models warns under the providers for each provider whose default model is retiring, and
   under the backup chain for each retiring backup model, each with **Switch to …**. The helper model, when chosen
   by hand, warns on Helper model & extras and, while the safety reviewer uses it, on Permissions. Switching a
   default saves the provider as the editor does (its saved context window, for the old model, goes); one whose
   address needs checking is switched in its editor instead, because saving confirms the address.
4. **Scheduled tasks.** A task stores no model: each run uses the default provider's default model, or its
   workflow's project's model. When that model is retiring, the task's row shows the label and its editor (and the
   opened row) the warning, which says that switching changes the default for new chats too.
5. **Failures.** `RetirementAwareChatModel` (core/llm) wraps every chat model `ProviderAccess` builds. When a request
   fails because the model isn't there (`ConnectionErrors.modelNotFound`: Anthropic's 404 `not_found_error` naming the
   model, OpenAI's `model_not_found`, "Not found the model …") and the table has the model past its day on that
   provider, the failure says "OpenAI switched off GPT-4o on 14 January 2027. Its replacement is GPT-6 Luna." (or
   "Moonshot AI planned to switch off Kimi K2.6 by the end of December 2026, and it now says the model can't be
   found."). The status, code, ids and body are kept for Details, retries and backups. Before the day, or for any
   other error, the provider's error stays. This reaches the chat's banner (which then offers Switch model at once),
   a scheduled run's report and notification, and a helper's report.
6. **Helpers.** The automatic helper never picks a retiring or retired model (`HelperModelChoice`). A helper model
   chosen by hand that is past a firm day isn't used: helpers and side jobs fall back to the chat's own model, as they
   do when the helper model can't serve, and a helper's start and report say why ("OpenAI switched off GPT-5 on 11
   December 2026. … This helper ran on the chat's own model (…) instead."). A planned retirement keeps the model; if it
   fails, the failure says so as above.
7. **The user's own voice.** Settings → Voice warns under the voice choice when the speech model is on the list, with **Use
   the phone's voice** and the other providers right below. See [voice mode](voice-mode.md#when-the-speech-model-is-switched-off).

Without a replacement, the chat's banner has **Switch model**, which opens the model sheet; Settings has the text only,
under the setting it is about; a task's row and editor say where to change the model.

## A task whose model is gone

Issue #668. Before this, a scheduled task whose model the provider no longer has failed on every run, each time with its own
notification and its own red tile. Now it asks for another model:

- **Recognised by the failure.** A task keeps only its last run's text. `ConnectionErrors.saysModelGone` reads it: Locus's own
  words (5 above) or a provider's 400 or 404 about the model, so a model with no row in the table counts too.
- **Tasks** puts it with what needs the user, on amber: "Can't run: its model is gone", why, whose model it uses, and **Switch to
  …** (the same switch as the warning's) or, without a known replacement, **Choose a model**, which opens Settings → Models and
  network. A project's model is changed in the project, and the text says so.
- **Once another model is set** the task is a failed one again, with **Run again** as its main button. What its next run uses is read
  from the settings and compared with the model the failure names (`LostModel`).
- **Home's Needs you** has one row for all such tasks instead of a tile each. It opens Tasks and marks them read.
- **One notification.** A run that fails for the same reason as the one before doesn't notify again. A run that works, or fails for
  another reason, does as before.

The task still runs at its times, since the provider may have the model back (a local server whose model was deleted). A refused
request costs nothing.

## Tests

- core/model `ModelRetirementsTest`: every row on both sides of its day, the 60-day notice, hosts that don't count,
  look-alike ids.
- core/llm `RetiredModelErrorsTest`: the wording after the day, the provider's error before it and for other errors
  and hosts, the planned wording; `HelperLunaTest`: the helper pick.
- core/agent `RetiredModelFailureTest`; core/data `RetiredHelperModelTest`.
- feature/chat `RetiredModelTextTest`, `ChatRetirementTest` (the banner's window and dismissal, and that the model
  changes only on Switch); feature/settings `SettingsRetirementsTest`; feature/tasks `TaskRetirementTest`.
- Screenshots, rendered locally only: `RetirementScreenshots` (feature/chat: `chat-retirement-banner-before`,
  `-after`, `sheet-model-retirement-labels`), `ModelBrowserRetirementTest` (core/ui: `model-browser-retirement`),
  feature/settings `RetirementScreenshots`, feature/tasks `TaskRetirementScreenshots`.

## Not done

- The table is updated by hand from the makers' pages; Locus doesn't fetch it.
- Times are read when a screen's state is built: a screen left open over midnight UTC changes phase on its next update.
- Not yet tried on a phone.

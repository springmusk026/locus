# The model picker: your models

Status: unreleased. Code: `PickerModels.kt` (core/model), `AppSettings.pickerModels`, `SettingsRepository.changePickerModels`
and `seedPickerModels`, `ModelDirectory.seedPicker` and `reload` (core/data), `ModelBrowser.kt` (core/ui),
`ModelPick.kt` `buildModelPicker`, `ModelSheet.kt` and `ModelSheetRows.kt` (feature/chat), `ModelsSettings.kt`
(feature/settings). No database change; one new read-only query (`ConversationDao.modelOverrides`). The sheet's layout
was redesigned on 2026-12-08 ([The sheet](#the-sheet-redesign-2026-12-08)).

## The problem

The model sheet listed every model of every provider: favourites and recents on top, then each provider's whole
list (the chat's provider open). An aggregator or a local server lists hundreds: OpenRouter's `/models` returns
500+ ids, so the chat's provider alone was a wall of rows (capped at 40 with "N more; search to narrow"), and the
models a person actually uses were somewhere in it.

## What the sheet lists now

Each provider has **your models**: the models its group lists. The sheet shows favourites, recently used models, then per
provider its default, the chat's own model (marked In use, even when it isn't one of your models) and your models,
in the provider's list order. Nothing else is listed until searched.

- **Search still finds every model of every provider.** Matches among the listed models stay under their provider;
  matches from outside your models come after, all providers together, under **Other models** ("Not in your
  models. Pick one for this chat, or add it so it's always listed."). A row there can be picked for this chat
  directly (once a message is sent with it, it's under Recent), and its trailing **+** adds it to your models (TalkBack: "Add
  GPT-5 to your models"). At most 40 show, with "N more; search to narrow."
- **The provider header** shows how many models it lists ("12", read as "12 of 534 models" while choosing, "534
  models" while listing all), once the list has loaded. It no longer names the default's id; the default's row says
  Default.
- **Choosing the listed models** happens in Settings → Models → a provider → **Models in the picker** (the browser
  below), reached from the sheet's one **Manage models** row. The sheet's own "Add models" and "Choose which models
  are listed" rows were folded into it in the redesign.
- **Nothing chosen beyond the default:** the card says "Only the default is listed. Search to find any model, or
  choose yours under Manage models."
- **Loading / failed / offline:** your models are listed from the stored ids even before the list loads or when
  it can't (offline): "Loading models…", or "Couldn't load the model list: …. Your models are still listed." with
  **Try again** (`ModelDirectory.reload`, which fetches whatever the list's age). A chosen model the loaded list no
  longer has is still listed, marked "Not in the provider's list".
- **Footer:** one **Manage models** row opens Settings → Models (listing, on-device models, models.dev details).

Compare's second model and the plan's "Run with" model are listed under their provider in those modes even when
they aren't your models (`keep`), and the Compare / Run with rules (the chat's own model, models that can't serve
the chat) apply to Other models rows the same way.

## The model's name outside the sheet

The composer's model pill, Home's "Ready · …" line, the chat's effort sheet, Compare and plan-run labels, the
"What was sent" and failure sheets, Projects, Settings rows, onboarding and Analytics name a model as the sheet's row
does (`modelDisplayName` in `ModelPick.kt`): the provider list's name, else the models.dev catalogue's. Where neither
is at hand, `ModelNames.display` (core/model) humanises the id: `claude-opus-5-5` reads "Claude Opus 5.5", `gpt-5.2`
"GPT-5.2", `o3-mini` stays "o3-mini" (its KDoc has the rules). A long name ends in an ellipsis on one line. The
details sheets keep the exact id in a row of its own when it reads differently (`ModelNames.idIfDifferent`). Logs,
exports, copied bug reports, task receipts and notes stored with messages keep `ModelNames.short`.

## The sheet (redesign, 2026-12-08)

An audit of the renders found rows four to six lines tall (name, raw id · provider, wrapping Tools / Vision /
Reasoning chips), the model in use buried in an open provider card, the same model up to three times, a star on every
row, the Coding agents card pushing every provider below the fold, and four similar links and a models.dev card at
the foot. The sheet now reads top to bottom:

1. **Title and subtitle.** In a chat: "For this chat only; other chats keep their own." On home
   (`ComposerSettings.home`): "For the chat your next message starts." Compare and Run with keep their own.
2. **Current** (`CurrentModelCard`, `currentPickerRow`): the model in use, pinned: logo, name, "In use · provider"
   ("Next chat · provider" on home), its context window, and the chat's thinking level as a chip where the provider
   has effort (`onEffort` opens the composer's own `EffortSheet`; no second copy of the state). From 150% font the
   chip goes under the name. On home with an agent picked, the agent is pinned instead (`CurrentAgentCard`). Not in
   Compare or Run with, whose header says what's picked. Under it, only when the provider's limit is reached or at
   least 80% used: that limit in one line and a link to [Usage & limits](usage-limits.md#ways-in) (`NearLimitLink`).
3. **Search**, "Search models and agents" when there are tabs.
4. **Models | Coding agents** (`Segmented`), only where agents are offered and there are some or a computer
   (`agentsTabShown`). It opens on Coding agents for `/acp` and when home has an agent picked (`initialPickerTab`).
   While searching each tab says how many matched ("Models · 0", "Coding agents · 1").
5. **Models tab**: the chat-only note when it applies; "Long-press a model to add it to favourites." while there are
   none; **Favourites**; **Recent** (at most `MAX_RECENT` = 5, never a favourite or the pinned model; see
   [Recent](#recent-2026-12-17)); then **By
   provider**, each provider a card whose header is its badge, its name, the count and a chevron. The chat's
   provider starts open (in Compare and Run with, the picked model's provider too).
6. **Manage models** (one row), then the cache note (not on home: a new chat has no cache).

**Rows** (`PickerModelRow`): logo, name (wraps to a second line rather than cutting; above 130% font the design
system lets a two-line title wrap further), and a quiet line only when it says something: the provider when another
provider lists a model by the same name (`ambiguousTitles`), Default, an on-device file's details, "In use; not in
the provider's list", "Not in the provider's list", Compare's "This chat's model", why it can't serve this chat, or
what couldn't be confirmed. The trailing column holds only exceptions (a crossed-out tool, `LocusIcons.ToolOff`, for a
model known not to call tools; a crossed-out eye for one known not to see images), the context window in mono ("1M",
read as "1M context window") and the check on the picked row, which is also outlined in the accent
(`Stroke.regular`). Tools, vision and reasoning when known yes are no longer chips: almost every model has them.
A model its maker retires on that provider gets one caution chip under its name, on its row and on the pinned row
("Retiring 14 Jan 2027", "Switched off", "Being retired"; docs/design/model-retirements.md). Picking plays the `Tick`
haptic and closes the sheet.

**Long press** (`modelRowActions`, a `DropdownMenu` as Home's chat rows): Add to / Remove from favourites; Details;
and **Make default for new chats** on a provider's default model when that provider isn't already new chats' one
(`SettingsRepository.setDefaultProvider`; "New chats start on …"). New chats start on a provider's default model, so
that is the one thing "default for new chats" can mean without changing the provider's own default, which every chat
that follows it would pick up. **Details** (`ModelDetailsSheet`) shows the model id in mono (an on-device file's
details instead of its `gguf:` key), the context window, and Tools, Vision and Reasoning as Yes / No / Not known,
how it fits this chat, and, with models.dev off, a link to turn it on in Settings → Models.

**Coding agents tab** (`AgentsTab`, `agentTab`): what a pick does here as its caption (or why agents can't be used in
a temporary chat); agents that can be picked, connected or signed in first (`readiness`); agents not on the phone yet
folded under **More agents** with Install (open while searching); agents that can't run here last under "Can't run
here", at full contrast with the reason as their line and no chip; then Set up Linux (when some wait on it) and Set
up coding agents. With nowhere for any agent to run, the set-up row as before. The picked agent (home) has the check
and outline.

**States**: a provider's list loading ("Loading models…") or failed (the message, "Your models are still listed",
Try again) inside its card; offline is the failed state, with your models still listed; no provider at all: "No
models yet" with **Add a model** (Settings → Models) and nothing else; an empty search: "No model or agent matches
“…”", or, when only the other tab has matches, "No model matches “…”" with "Show 1 coding agent".

**models.dev** moved out of the sheet: its opt-in card is gone, the switch is in Settings → Models as before, and a
model's Details links there when what it can do isn't known.

## The browser: "Models in the picker"

`ModelBrowserSheet` (core/ui), opened from Settings → Models → a provider →
**Models in the picker** (its line: "Every model the provider lists", "12 of 534 models", or "12 models chosen"
before the list has loaded), placed under the model and context window fields. Changes apply at once; Done closes it.

- **List every model** switch on top. Off: only the ticked models, plus the default.
- A count: "12 of 534 models in the picker" (plural on the total).
- Search over name and id (every word must match).
- Quick filters, each shown only when some model qualifies from what's already known (the provider's list, the
  models.dev catalogue when it's on, the built-in rules): **Your models** (while choosing), **Tools**, **Vision**,
  **Long context** (128K or more), **Free** (OpenRouter's `:free` variants, or a catalogue price of zero).
- One row per model: logo, name, id or detail, chips (a retirement label such as "Retiring 14 Jan 2027", "Switched
  off" or "Being retired", docs/design/model-retirements.md; window, Tools, Vision, Free), and a checkbox. The whole row
  toggles it (TalkBack: a checkbox, "In the picker" / "Not in the picker"). The default is ticked and can't be
  cleared ("Default, always listed"). Unticking a model while every model is listed switches to choosing all the
  others.
- States: loading ("Loading the provider's models…"), failed (a caution banner: "Couldn't load the model list: …",
  "The models you chose stay in the picker. Try again when you're online.", **Try again**; the chosen ids stay
  listed, without being called missing, so they can still be removed), an empty list ("This provider lists no
  models. Chats can still use its default."), and no match ("No model matches.").

The list is a `LazyColumn` in a non-scrolling `LocusSheet`, so 500+ rows don't compose at once.

## Defaults and migration

`AppSettings.pickerModels: Map<providerId, PickerChoice(all, chosen)>`, in the settings DataStore. Settings saved
before it read as an empty map (the field has a default; the JSON store ignores unknown keys both ways), and
reading writes nothing. It isn't sealed: it only decides what a sheet shows.

A provider with **no entry** (`PickerModels.view`):

- list not loaded yet, or **20 models or fewer** (`SMALL_LIST`): lists every model, exactly as before. Nothing is
  stored, so a local server that later grows past 20 is seeded then.
- **more than 20:** lists the **seed**, and the first time such a list loads `ModelDirectory` stores it
  (`seedPicker`), so it stays put as recents come and go. The seed (`PickerModels.referenced`) is every model
  something uses for that provider: its default, favourites, recent picks, backup models, the helper model,
  Compare's turns and tallies, every chat's own model (`ConversationDao.modelOverrides`) and projects' default and
  helper models. A stored choice is never replaced.

New providers follow the same rule. Removing a provider removes its entry. Switching **List every model** off
starts from the stored choice, or from the seed when none was made; switching it on keeps the choice for later.

**Why 20:** the sheet showed whole lists comfortably at Anthropic's, OpenAI's or Groq's sizes; a home server or an
aggregator is where lists run to hundreds. Lists at or under it see no change at all.

## What it doesn't change

Nothing here changes a request. A chat whose model isn't one of your models keeps working and shows it ticked in
its provider's group. Favourites and recents list as before. The prompt cache invariants are untouched: the
choice only filters the sheet.

## Screens

Screenshot cases (rendered locally, never committed): `ModelPickerScreenshots` (feature/chat: `sheet-model-chosen`,
`sheet-model-only-default`, `sheet-model-search-other`, `sheet-model-list-failed`), `ModelSheetScreenshots`
(`sheet-model-redesign-chat`, `-home`, `-home-agent`, `-empty-search`, `-search-agent`, `-no-providers`, `-details`,
`-details-ondevice`), `AgentPickerScreenshots` (`sheet-model-agents*`: the Coding agents tab in each state),
`sheet-compare-picker`, `sheet-plan-run-picker`, `ModelBrowserScreenshots` (core/ui:
`model-browser`, `model-browser-filtered`, `model-browser-loading`, `model-browser-failed`) and
`settings-models-provider-picker-row` (feature/settings), with an aggregator listing 300 models. Retirement labels:
`sheet-model-retirement-labels` (feature/chat `RetirementScreenshots`) and `model-browser-retirement` (core/ui).

## Recent (2026-12-17)

**Recent** lists the models messages were actually sent with, newest first, across every provider, on-device models
included. Before, it was the models picked in the sheet, so a pick tried and abandoned counted and the default a
chat was sent on all along never did. The idea comes from OpenMinis 1.16's recent models; the design is Locus's own.

- **Recorded on send** (`SettingsRepository.recordSentModel`): a chat's send, Send anyway and the heat hold's
  sends (all through `ChatViewModel.sendNow`), an edited message sent as a new branch, a Compare send (both
  models, the chat's own newest), and home's first message (`ConversationsViewModel.start`, after the chat opens).
  Picking a model no longer records anything, and recording never holds up or fails a send. The provider is the one
  the runner sends with: the chat's, else the default when the chat's was removed. The model is the chat's effective
  one (`effectiveModel`: its override, else the provider's default). A temporary chat records nothing, and an
  agent chat has no Locus model.
- **Stored locally** in the settings DataStore (`AppSettings.recentModels`), deduped (`ModelRefs.pushRecent`),
  at most `ModelRefs.MAX_RECENT` = 10, more than the sheet's 5, so favourites and the chat's own model (both left
  out of Recent) don't leave it short.
- **Hidden when empty**, and rows whose provider is gone are skipped (`refRow`).
- **Removed with what it points at:** deleting a provider drops its recent and favourite models (its id never
  comes back); deleting an on-device model's file drops it from Recent (`forgetOnDeviceModel`, from Settings → Models
  and the on-device model page). A favourite of that file stays, to come back with a new download.
- **Shown in both places, not moved.** A model under Recent is still listed under its provider: moving it would
  make it vanish from the provider's card for someone browsing by provider, and the card's order would shift with
  every send. Recent never repeats a favourite or the pinned model (the chat's own, shown on top already), which
  were the repeats that read as noise in the 2026-12-08 audit.
- **Coding agents aren't in Recent.** They have their own tab, which lists every installed agent (a handful); a
  Recent group there would repeat the whole list.

## Tests

`PickerModelsTest` (core/model: threshold, seed sources and order, never replacing a choice, add/remove/show all,
the count, JSON compatibility), `PickerModelsStoreTest` (core/datastore: an old settings file reads and isn't
rewritten until a change), `PickerSeedTest` (core/data: a long list seeds with chats' and projects' models, a short
one stores nothing, removing a provider forgets its choice), `RecentModelsTest` (core/data: recorded on send across
providers, not for temporary chats, the stored cap, dropped with a provider or a deleted file), `ChatViewModelTest`
(a pick alone isn't recent, a send is), `ModelBrowserTest` (core/ui: rows, search, filters,
free), `YourModelsPickerTest` (feature/chat: grouping, onlyDefault, the chat's model kept, offline listing, Other
models, its cap, Compare and Run with rules, the provider header's count), `ModelPickerTest` (Recent's dedupe and
cap, providers that are gone, hidden when empty, the pinned row, ambiguous names, the long-press actions), `AgentPickerTest` (the tab: shown, which opens,
grouping and order, search).

## Not done

- Reordering your models: they follow the provider's list order.
- Price ranges as a filter: only Free; the catalogue's prices aren't shown per row in the browser.

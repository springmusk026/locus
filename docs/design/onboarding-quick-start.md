# Quick start in onboarding

Status: built 2026-11-06 ([ROADMAP](../ROADMAP.md), "Quick start in onboarding"; [Product U4](../research/product-platform-2026.md#u-ux-patterns)). Code: `SetupItem` and `AppSettings.setupLater` in `core/model`, `SettingsRepository.deferSetup` / `clearSetup` and `core/data/.../setup/SetupChecklist.kt`, `SetupCard` in `core/designsystem`, the model step's buttons in `feature/onboarding/.../OnboardingScreen.kt` and `OnboardingViewModel.quickStart`, and `HomeSetupCard` in `feature/chat/.../ConversationsScreen.kt`. Tests: `OnboardingViewModelTest` (Quick start section), `ConversationsViewModelTest` (setup cards section), `ComponentScreenshots.setupCard`, `HomeScreenshots.homeSetup*`, `OnboardingScreenshots.providerQuickStart`.

## The problem

Setup has nine steps. Only the model is needed to chat; identity, Linux, SSH machines and connectors are useful but optional, and each one asks for a decision the user may not be ready to make on minute one. Competing apps reach a first answer in one screen.

## What the guidance says (researched 2026-11-06)

- **Material's onboarding models.** Material describes a *Quickstart* model, where users land straight in the UI with no onboarding beyond sign-in and setup, next to *self-select* and *top user benefits* ([Material Design, onboarding](https://m2.material.io/design/communication/onboarding.html); [Material 1, onboarding](https://m1.material.io/growth-communications/onboarding.html)). Material 3 hasn't republished this page; the guidance is from M1 and M2.
- **NN/g: skip onboarding when possible.** Instructions users must digest before they can use a product reduce usability, many people skip tutorials, and contextual help in the moment works better than a front-loaded flow ([Mobile-app onboarding](https://www.nngroup.com/articles/mobile-app-onboarding/), [Onboarding: skip it when possible](https://www.nngroup.com/videos/onboarding-skip-it-when-possible/), [Mobile tutorials](https://www.nngroup.com/articles/mobile-tutorials/)).
- **Progressive disclosure** (Nielsen, 1995): defer secondary features to where they're needed, to keep the first screens simple ([summary](https://en.wikipedia.org/wiki/Progressive_disclosure)).
- **Android itself defers setup.** After a skipped part of Pixel setup, a "Finish setup" item sits at the top of Settings for a few days ([Pixel user guide](https://fcc.report/FCC-ID/A4RGGX8B/7308622.pdf)); Settings' suggestion cards work the same way ([9to5Google](https://9to5google.com/2018/10/11/google-pixel-settings-suggestions/)).
- **Comparable agent apps** sign in and open a chat; personalisation and connectors are found later in settings. ChatGPT's custom instructions live in Settings → Personalization ([OpenAI Academy](https://openai.com/academy/personalization)); Claude's connectors are added from Settings → Connectors ([Claude help](https://support.claude.com/en/articles/10168395-set-up-claude-integrations)). Neither brings the skipped setup back on its own. Locus does, because its optional steps (Linux, SSH) are what make it an agent rather than a chat app.
- **Cards and actions.** One primary action per card, in an explicit button; a card that holds buttons shouldn't also be tappable as a whole (third-party summaries of M3 card guidance, [example](https://cdn.jsdelivr.net/npm/@hegemonart/get-design-done@1.60.4/reference/components/card.md); M2 puts card actions at the bottom, [cards](https://m2.material.io/components/cards)).

## Design

**The model step.** It says one thing at a time: the providers to pick from; then the picked one's form, with what the person has to bring first (the key, or the address of a server that needs none) and one button, **Save and use**; then the saved model on a filled surface. It reads **Connected** only when the key was checked and accepted. Anything else says what is known: "Not checked yet" with the reason, or the form stays open under "turned the key down". Below, the bottom bar offers **Quick start** (filled, the primary action) and **Full setup**. A line under the title says what Quick start skips and where it goes. Without a model there is no bottom button, and the top bar's skip action says **Skip for now** (the other optional steps say Skip): the step can be left, and the Done step and Home's "Connect a model" card say where to add one later (#556).

**The privacy step** (changed 2026-12-30, chosen by the owner from pictures). What leaves the phone, in full. Under it one joined piece holds what the person agrees to: the profile in effect with what it does in a line, on the filled surface, and the consent that names it. **Change** opens every profile in full, with what Allow, Ask and Deny mean. The consent is a tick the person makes, never made for them. Both stand above Continue, so they are seen without scrolling and Continue's reason is beside it; in a short window or at a large font they end the page.

**Fewer things per step** (changed 2026-12-30). Your agent asks for a name, how it talks and works, what for and the person's name; the rest (time zone, language, place, rules, the files) is behind one row, and all of it shows in Settings → Agent identity. A machine and an MCP server are added in a sheet. Linux has two equally large buttons, install and continue without.

**The Done step.** With a model that works or hasn't been checked, "<name> is ready" under one mark that moves in once (setup's only such moment; with Remove animations it is simply there). Without a model, or with one that failed its check, it says "Almost ready" and the one thing left is the filled surface with the way to fix it. The model's row has a tick only after a check that passed; otherwise it leads to the check. The approvals row names the profile in effect. A row for something not set up opens the place that sets it up, and back returns to Done: Linux opens the Workspace, Machines Settings → SSH machines, and Integrations Settings → Integrations (#556).

**Quick start** stores the skipped steps that aren't already done in `AppSettings.setupLater` (identity unless persona files exist, Linux unless it's installed or can't run on this phone, SSH unless a machine is saved, connectors unless a key or connector is), then marks onboarding done and opens a first chat, whose starters are real tasks (the first one needs no Linux). The setup card waits on Home, one step back. *Until 2026-12-30 it landed on Home so that the card was in view; there a newcomer met tiles and cards before anything Locus can do. The look and this landing: chosen by the owner from pictures, 2026-12-30.*

**Home: one card at a time.** The first pending item is a `SetupCard` after the projects and before the chats, so it never pushes what needs the user, the tiles or the doors down. Its eyebrow reads "Finish setting up · 3 left". The action opens the screen where that step is done, and the close button dismisses it. While Home has a backup reminder to show, it has this place instead ([backup.md](backup.md), "The reminder on Home").

| Item | Card | Opens |
|---|---|---|
| Identity | Name your agent | Settings → Agent identity (`PersonaRoute`) |
| Linux | Install Linux | The Linux page (`ScreenMoves.toLinux`), which installs it; so do "Set up Linux" in Home's agent picker and "Open Linux" where Library adds a local MCP server (back returns to the form; a key typed there is asked for again) |
| SSH | Add a machine | Settings → SSH machines |
| Connectors | Connect your services | Settings → Integrations |

**Why one card rather than a "Finish setting up · 3 left" row that expands.** Both keep Home calm. The row needs an expand pattern on Home that nothing else uses, and once expanded it shows a four-row checklist: the same wizard, moved. One card asks one thing at a time, with its own reason and one button. It also matches the anatomy of Home's other cards (tinted tile, card title, body text), and its eyebrow still says how many are left. The cost is that the user can't pick which step comes next. The order (identity first, the cheapest and the one every chat reads) and dismissing make up for that.

**When a card goes.**
- **Set up anywhere**, including Settings, the Workspace, or the agent adding a connector: `SetupChecklist` sees it and the card drops at once. The item is also cleared from settings, so deleting that machine later doesn't bring the card back. Identity has no live signal, because the persona files aren't observed, so saving it (from onboarding or Settings → Agent identity) clears the item directly.
- **Dismissed:** cleared from settings, so it stays gone after a restart. The next item takes its place. With all dismissed or done, Home has no card.
- **Linux can't run** on this phone (no runtime for its ABI): counts as done, so its card is never shown.

**Upgrades.** `setupLater` defaults to empty, and an older version's settings decode without it, so existing users get no cards. So does anyone who went through the full setup. Re-running onboarding from Settings offers Quick start too; there it defers only what isn't set up.

**Storage.** One `Set<SetupItem>` in the existing settings DataStore; no Room change. It isn't sealed: it grants nothing, and editing it outside Locus only shows or hides a card.

- **The key is checked on save (#553).** Quick start can skip the Test step, so saving the provider on the model step already asks it for its model list, which costs nothing (OpenRouter: its key endpoint), with the same `ProviderAccess.checkKey` as Settings → Models. A key the provider turns down (401 or 403) is an error on the step, with the provider saved, so the user fixes the key and saves again; no connection says the key wasn't checked; any other answer is left to the Test step or the first chat, as before. A list that came but doesn't name the saved model proves the key only: the step says the key works and the model wasn't found, and stays "Not checked yet". Whatever a check answers counts only while the provider, address, key and model it asked with are still the default's (`OnboardingViewModel.testModel`). A model on the phone that is still downloading can be tested again, and the Check step does so itself once it's there.
- **Running setup again keeps permissions (#552).** The privacy step shows the profile the current per-tool permissions match (none yet: Balanced). When they match no profile (tuned in Settings, or set by an older version whose profiles meant something else), a "Keep my current permissions" row comes first and is selected, and leaving the step writes nothing. Picking a profile over them says it replaces them. The step always shows what is stored, or a pick that hasn't been written yet; a pick is written every time the step is left with Continue, and it survives a rotation and a restart.

## The component

`SetupCard(title, body, icon, action, onAction, onDismiss, eyebrow)` in `core/designsystem`, with a render in `ComponentScreenshots` ("setup-card").
- A plain `LocusCard`, with no glow or tone outline, because nothing is wrong. That separates it from a `Banner`, which is for problems.
- A primary-tinted `IconTile`, the eyebrow in `LocusType.chip`, and the title in `LocusType.cardTitle`.
- The dismiss button sits at the header's end, as on a `Banner`. TalkBack hears it as "Dismiss: <title>".
- Body text in `rowSupporting`, never cut.
- One `TextButton` in an `ActionRow`. The card itself isn't tappable, so there are two targets, and each says what it does.

## Not done

- No "Remind me later" (snooze). Dismissing is final for that card, and every item stays one tap away in Settings or the Workspace.
- The card doesn't show progress (for example, Linux installing). The Linux page does.

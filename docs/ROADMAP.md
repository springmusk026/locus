# Roadmap

Locus aims to give you what Meta's Muse and OpenAI's Dots offer (an agent that keeps working, acts for you and asks before sensitive actions) without a cloud account in the middle. Each phase ends with a usable app.

This page was updated on 2026-12-31, with release 0.7.0. Earlier plans, the full feature list by phase and the research notes are in [ROADMAP-HISTORY.md](ROADMAP-HISTORY.md). That file is a record, not a plan. What changed in each release is in [CHANGELOG.md](../CHANGELOG.md).

## What shipped

**0.7.0 (2026-12-31).** The whole app has a new look: Home, chats, approvals, Library, Tasks, Workspace, Settings, widgets and notifications. Approvals show everything you allow, in plain words. Settings and notes can be searched. Dictation goes on through pauses, and read aloud goes on in other chats. A reply that stops halfway is kept, pictures in replies are shown, and coding agents take files up to 100 MB. Costs follow the model that answered and what OpenRouter really charged. A restore asks before it brings back permissions. Locus opens sooner.

**0.6.1 (2026-12-26).** Moves, deletes, renames and restores in connected folders keep your files. Coding agents run on any of your SSH machines, with or without a project, reconnect by themselves, and can carry on on another device. Read aloud and voice mode can use a speech model of your own, voice mode lets you pause to think, and you choose the language it listens for. Locus speaks Arabic, from right to left. You can reply from a finished notification, add your own fields to a provider's requests, and keep backup models to one provider. Mail, posts, published pages and exports say what an AI wrote. Backups without keys are faster and clean chats too, and scheduled runs are never sent twice. Most of this hasn't been tried on a phone yet.

**0.6.0 (2026-12-23).** Voice mode works in coding-agent chats. You can quote part of a reply and comment on it, and replies that used the web list their sources. Pictures, files and links from MCP connectors show in the chat. Locus warns before a model you use is switched off and names its replacement. Backups, restores and SSH sync keep your data through a crash or a full disk, and Gemma 4 downloads work again. Messages to your channels show unknown web addresses as plain text. Known problem: Codex on the phone can't run commands (#880).

**0.5.0 (2026-12-19).** Tablets, foldables and Chromebooks show the chat list and a chat side by side, and Settings has an Appearance page. New ways in: a Needs you widget, chats on the home screen and a Talk to Locus tile. New providers: Azure OpenAI, Claude on Bedrock and Vertex, and Gemini through Google's own API. Backups can run on their own, scheduled tasks can stay quiet unless there is news, and failed deliveries to your channels are retried. Usage & limits shows spend, balances and limits on one page. Coding-agent chats gained a message queue, Send now, receipts and "Fix it with a coding agent". An unanswered approval parks its run instead of turning into a Deny.

## In progress

- Smaller modules: the largest ones are split by what they are responsible for, one per change, without changing what the app does.
- The rest of the new look: older cards and buttons that still differ in a few sheets.

## Next

Best value first.

1. **Developer verification** (#770). Google is reviewing the GitHub release key for `dev.locus`; the rollout starts in January 2027.
2. **Phone checks for what 0.6.0 to 0.7.0 shipped**, among them the new look, Codex commands on the phone (#880), model downloads in the background (#888) and timers without a tap (#840).
3. **On-device models under the new memory limits** (#772, #658). Test them under Android 18's background limits and Google Play's thresholds from 2027-02-15.
4. **What pictures in a reply cost** (#1015). They are priced like text today, except through OpenRouter.
5. **MCP: the newer Kotlin SDK, for old and new servers** (#978), then skills and events from servers (#775, #776).
6. **Tall formulas in a sentence** (#896). Compose 1.13, which they waited for, is in.
7. **Faster cold start** (#557). Home no longer waits for keys, notes and connectors; a baseline profile is the next step.
8. **Open security issues** (#376, #370, #687).
9. **Small wins** (#901, #984).

## Later

**Tests and quality**
- More tests for risky code (#721, #877). They cover background runs, approvals and random action sequences.
- Split the most complex functions, add per-module coverage floors and a baseline profile (#359, #331).
- Phone checks for what 0.2.0 to 0.7.0 shipped, most of which is unit-tested only. This includes the Android 17 checks: read aloud with the screen off, and custom CAs under the Certificate Transparency default.
- A full TalkBack walk-through.

**Models and providers**
- Newer llama.cpp, coding agents and on-device model files (#786, #789).
- More provider routes (#326) and Gemini Nano where the phone supports it.
- Server-side compaction for OpenAI Responses.

**Chats and voice**
- Cloud listening with your own provider and realtime voice (#897).
- Read aloud with the phone locked: lock-screen and headset controls (#839). The bar with pause and skip is built.
- On-device speech with sherpa-onnx and Kokoro.
- The render guard follow-ups (#734).

**Coding**
- From the agent over ACP: quota and limits, session options before the first message, and notices with a "Context compacted" divider.
- Each external agent's sign-in kept in its own home in Linux, so one agent can't read another's credentials.
- Edit a file by hand in the workspace viewer, and a ranked repo map.
- A dev-server preview that finds listening ports and reloads on file changes.
- Script access to Locus's read tools from Linux through a `locus` command, under the same policy and audit.

**Always on**
- A notebook per scheduled task, so a run knows what the last runs reported.
- Events that arrive while a task is busy wait for the next run instead of being dropped.
- A tool the agent uses to schedule its own follow-up in the same chat.
- A daily briefing starter task, and a bench suite for always-on behaviour.
- Tasks started by an MCP server's events (#776), and skills that MCP servers provide (#775).

**Agent quality and safety**
- "Done when" checks on plans, and an optional checker that sees only the request, the checks and the results.
- A proxy that logs the hosts Linux commands reach and asks about new ones in tainted runs.
- A local screen that flags injected instructions in tool results.
- Memory notes with a basis (you said, observed, inferred), and memory search with on-device embeddings.
- Tool examples on the heaviest tools, and per-tool lessons only if the bench still shows repeated errors.
- Approval presets per chat, off by default.
- "This went wrong" as a local eval case the user shares by hand.

**Platform and distribution**
- Google Play's April 2027 adaptive checks and foldable screenshots (#662).
- F-Droid resubmission on or after 2027-04-30, and the growth batch: ACP directory listing, Discussions and a Pages site.
- MCP: a Client ID Metadata Document (also for Home Assistant's own sign-in), elicitation through questions, and MCP Apps in a sandboxed view.
- Integrations: Places search (needs a decision), WebDAV and CalDAV for Nextcloud, office files, and Health Connect read-only (needs the owner's yes).
- Local document search, and a local OpenAI-compatible endpoint with a token from day one.
- Record and transcribe, image generation with your key, QR codes and OCR (each needs the owner's yes), and skills for receipts, flashcards and quizzes.
- Sign-in in a Custom Tab, a Termux bridge with bundled tools, and AppFunctions once it is stable.
- Smaller ideas from the research notes (#668, #778).
- Linux under its own uid stays deferred ([design](design/linux-isolation.md#linux-under-its-own-uid-the-options-researched-2026-11-03)).

## Not planned

These go against what Locus is for. The reasons are in [ROADMAP-HISTORY.md](ROADMAP-HISTORY.md#avoid) ("Avoid" and "Conflicts with our principles").

- Keyless third-party services that send your data to a service you never set up.
- Unattended approvals on by default, or answering a question card by itself after a timeout.
- Heavy multi-agent fan-out beyond the three-helper cap.
- The agent widening its own auto-approval.
- Memory changed in the background without your review.
- APK patching toolchains, rebrands and paid credit gates.
- Cloud sync of memory, keys or chats through a relay, hosted memory, a webhook inbox on a server, or server-side tool calling.
- Telemetry, vendor announcements and A/B tests on users.
- Credentials for external agents handled only through a proxy.
- Phone control through an AccessibilityService or a virtual display.
- Adding or removing tools during a chat.
- A raw `/sdcard` bind into Linux, and proprietary SDKs outside the Play build.

## Known limitations

- **Linux runs as Locus's own uid.** proot translates paths but is no sandbox. The non-dumpable flag, hidden `/proc` entries, no binder, and the sealed permissions make Locus hard to reach from Linux, but the kernel doesn't separate the two. A proot or kernel bug, or a route we missed, gives a Linux program Locus's privileges, and same-uid races against Locus's path checks stay possible (SECURITY.md, "Known limitation: one user for Locus and its Linux"). The real fix is a separate uid for Linux, which on Android means a separate (isolated or companion) process. That still needs research: proot's needs, file sharing for `/workspace`, and the phantom-process limits.

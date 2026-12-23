# Roadmap

Locus aims to give you what Meta's Muse and OpenAI's Dots offer (an agent that keeps working, acts for you and asks before sensitive actions) without a cloud account in the middle. Each phase ends with a usable app.

This page was updated on 2026-12-23, after release 0.6.0. Earlier plans, the full feature list by phase and the research notes are in [ROADMAP-HISTORY.md](ROADMAP-HISTORY.md). That file is a record, not a plan. What changed in each release is in [CHANGELOG.md](../CHANGELOG.md).

## What shipped

**0.6.0 (2026-12-23).** Voice mode works in coding-agent chats. You can quote part of a reply and comment on it, and replies that used the web list their sources. Pictures, files and links from MCP connectors show in the chat. Locus warns before a model you use is switched off and names its replacement. Backups, restores and SSH sync keep your data through a crash or a full disk, and Gemma 4 downloads work again. Messages to your channels show unknown web addresses as plain text. Known problem: Codex on the phone can't run commands (#880).

**0.5.0 (2026-12-19).** Tablets, foldables and Chromebooks show the chat list and a chat side by side, and Settings has an Appearance page. New ways in: a Needs you widget, chats on the home screen and a Talk to Locus tile. New providers: Azure OpenAI, Claude on Bedrock and Vertex, and Gemini through Google's own API. Backups can run on their own, scheduled tasks can stay quiet unless there is news, and failed deliveries to your channels are retried. Usage & limits shows spend, balances and limits on one page. Coding-agent chats gained a message queue, Send now, receipts and "Fix it with a coding agent". An unanswered approval parks its run instead of turning into a Deny.

## In progress

Open pull requests:

- #900: projects and chats can limit backup models or turn them off (#850).
- #899: messages keep their order at startup, and helper reports survive a restart (#857, #852).
- #891: one command runs every pre-release check and writes one report (#871).
- #889: budgets count failed replies that were billed, and show replies without usage as a labelled estimate (#858).
- #886: Rewind and Undo leave a file saved by another app alone (#857).
- #885: automatic backups count and delete only this phone's own, and a finished backup is never taken for an unfinished one (#861).
- #884: the newest Claude models on Bedrock, plain words when a cloud setup is refused, and tool-search chats on other hosts (#785, #804).
- #883: Locus Check, a separate app for tests on a phone (#871).
- #882: an update test from 0.5.0 to a new build with data (#862).
- #881: device tests run again, and a test job that ran nothing fails (#862).
- #868: weekly tasks keep their weekday, and task times and quiet hours stay right across clock changes (#854).
- #851: coding agents over SSH reconnect by themselves after a dropped connection (#841).

## Next

Best value first.

1. **Room in the APK** (#894). The arm64 APK is 0.15 MiB under its 28 MiB limit, so the next release needs savings first.
2. **Developer verification** (#770). The owner registers the GitHub release key for `dev.locus` before the rollout starts in January 2027.
3. **Scheduled tasks that end cleanly** (#853, #647). A crash as a run ends must not repeat the run or lose the next one, and a failed claim release must not rewrite a recorded run as failed.
4. **Codex commands on the phone** (#880). Codex's own sandbox doesn't start in Locus's Linux, so Codex can't run commands there.
5. **Backups without keys leave keys out** (#847, #866). A key typed in a chat or the Activity log still gets into such a backup, and a connector can lose ordinary parts and fail to start after a restore.
6. **Receipts that stay true** (#849). A test or build result should stop counting as passed once the code changes again.
7. **Faster cold start** (#557). Startup still reads every chat in full and builds most of the app on the main thread.
8. **On-device models under the new memory limits** (#772, #658). Test them under Android 18's background limits and Google Play's thresholds from 2027-02-15.
9. **Model downloads in the background** (#888). A download that restarts while Locus is in the background should carry on instead of failing.
10. **Quotes after a rewind** (#865). Rewinding can put a comment on the wrong passage, and a held spoken message can take the waiting quotes.
11. **SSH sync edge cases** (#870, #822). A new phone file can land in a folder whose name differs only in case, and a few narrow cases can still lose or hide an edit.
12. **Your own request fields and other small wins** (#898, #901). Extra fields in a provider's request body, a longest-reply setting, connector keys in a named header, and saved prompts in coding-agent chats.
13. **Open security issues** (#376, #370, #687).

## Later

**Tests and quality**
- More tests for risky code (#721, #872 to #878). They cover interrupted runs, backups and syncs, misbehaving servers, random action sequences, streamed replies and every screen route.
- A scheduled check that every pinned download address still answers (#801).
- Split the most complex functions, add per-module coverage floors and a baseline profile (#359, #331), and work through the code review findings (#335).
- Phone checks for what 0.2.0 to 0.6.0 shipped, most of which is unit-tested only. This includes the Android 17 checks: read aloud with the screen off, and custom CAs under the Certificate Transparency default.
- A full TalkBack walk-through.

**Models and providers**
- Claude's thinking on older models, on Bedrock and Vertex, and long thinks on 5.6 (#895).
- Newer llama.cpp, coding agents and on-device model files (#786, #789).
- More provider routes (#326) and Gemini Nano where the phone supports it.
- Server-side compaction for OpenAI Responses.

**Chats and voice**
- Your own voice model, later realtime voice (#897), and pauses in voice mode without being cut off (#838).
- Read aloud that keeps playing with the phone locked, with pause and skip (#839).
- On-device speech with sherpa-onnx and Kokoro.
- A tall formula inside a sentence no longer overlaps nearby lines (#896), and the render guard follow-ups (#734).
- Timers and alarms set without a confirming tap in the Clock app (#840).
- More ways in and per-chat polish (#325).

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
- Machine-readable AI-generated marks on published pages and exports (#663).
- F-Droid resubmission on or after 2027-04-30, and the growth batch: ACP directory listing, Discussions and a Pages site.
- Argon2id for backup passwords (#328).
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

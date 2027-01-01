# Needs you

Status: built 2026-11-21. Not yet tried on the phone. Idea #5 of the [November feature research](../research/feature-opportunities-2026-11.md) ("Needs you" feed with drafts to approve), and the roadmap line "Scheduled tasks: let a run propose a write as an approval card".

Code:
- Policy: `Proposals.kt` and `AgentLoop` (`AgentConfig.proposals`, `propose`, `runApproved`) in core/agent; `ApprovalDecision.PROPOSED` and `ModeNote.proposalApproved` in core/model.
- Storage: `ProposalEntity`, `ProposalDao`, `CLAIM_PROPOSAL`, `RETIRE_RESTORED_PROPOSALS`, `scheduled_tasks.lastSeenRunAt` and `NeedsYouMigration` (core/database, v20).
- Engine: `core/data/.../needsyou/` (`Proposal`, `ProposalRepository`, `NeedsYou`, `NeedsYouFeed`, `NeedsYouNotifier`), `AgentRunner.approveProposal`, `ScheduledRun` (the task's origin), `TaskWorker` (the notification), `RestoredProposals` (backup).
- UI: `NeedsYouUi.kt` and the home screen (`ConversationsScreen`, `ConversationsViewModel`) in feature/chat; `ApprovalCard` (core/ui) gained a title, a byline, its button labels and a read-only form.
- Widget (#325): `needsYouWidgetModel`, `needsYouWidgetStates` and `NeedsYouWidgetFeed` (core/data `widget/`); `LocusNeedsYouWidget`, `NeedsYouContent`, `NeedsYouWords`, `NeedsYouIntents` and `WidgetLayout.needsYou` (app `widget/`); `LaunchActions.NEEDS_YOU`.

## What the user gets

### On Home

Order and look chosen by the owner from pictures, 2026-12-30 (the joined look, [design system](design-system.md#look-c-parts)); before that the section stood under the launcher row and a status line under Locus's name counted it.

Home tells each job once, in the first of these places that fits it (`HomeNow.kt`): **what needs the user**, on amber; **what works and what finished**, as tiles; then the five doors, projects, pinned and recent chats, recent files. A chat told higher up isn't in the lists below; when it's done there, it's back in them. With nothing waiting, the page starts with the tiles or the doors. The status line is gone: a connect card says that no model is set up, the card or the tile says the rest, and the message box shows the model.

1. **Waiting now.** Approvals, `ask_user` questions and budget pauses from every chat, including a helper's (they land in the parent chat). All of them, and the proposals below, are one amber surface; with more than one, a heading counts them ("3 things need you"). The oldest comes first. While Home is open each keeps its place, and what comes in later goes under them all, so nothing moves above a card being read; the heading stays as it was too (`AskPlaces`). An approval is the same card the chat shows and is answered in place, how long to allow it included; answering it on home is answering it in the chat. A [parked](approvals-waiting.md#parked-approvals) one (its run stopped waiting and goes on when it's answered) says "Waiting for your approval" over the action; it stays here up to 7 days, and its notification doesn't sound again. A question or a budget pause is a row that opens its chat, where its own card is. A browser handed to the user is the chat's own card, with the field for a sign-in code when there is one ([browser](browser.md), "A sign-in code, typed in the chat"); its other button opens the chat.
2. **Proposals.** What scheduled and event-triggered runs wanted to send or write (below). Each is an approval card titled "Morning inbox proposes", with the tool's line, why it asks, its field rows (an event's guests in caution) and Details; the byline says when it was proposed and when it expires. **Approve** and **Decline**. Three show, then "Show N more". Once it needs no answer (running, expired, failed, interrupted, from a backup) a proposal is a quiet row under the doors, with a cross that dismisses it.
3. **Working.** A chat at work is a quiet tile with its title and what it does right now; a locked chat's says only that it works.
4. **Results to read.** The latest result of each scheduled or triggered task that the user hasn't opened since it arrived is a tile in its outcome's colour: the task's title, how it ended in words and when; one that has the width to itself also shows the first line of its answer (the receipt is in the chat). Tapping opens the run's chat and marks it read, and so does opening that chat any other way (Tasks, the result's notification, the chat list: `TaskRepository.markSeenForChat` when the chat screen opens); the cross marks it read without opening it, and "Mark all read" stands under the tiles when there are several. When none is unread, the last result of the past day stays as a quiet tile that opens its chat (Tasks, if the chat was deleted); a locked chat's isn't shown.

Tasks whose last run failed because the provider no longer has their model (#668) aren't tiles: one amber row after the proposals asks to choose another and opens Tasks ([model retirements](model-retirements.md#a-task-whose-model-is-gone)).

Two tiles stand side by side, one under the other at a large font, and four show before "Show N more".

Approving shows one line in Locus's feedback channel: done, ran but failed, stopped by Locus's checks, expired, already answered, or "its chat is working, try again when it's done".

## Proposals

### The policy change

Scheduled and triggered runs are read-only: anything that isn't an observation is refused, and so is anything that would ask (docs/design/scheduled-runs.md). Now, in such a run (`AgentConfig.readOnly` and `unattended`, the run's own agent at depth 0, with a `ProposalSink`), a call to a **proposable tool** that would otherwise be refused goes through the checks a chat would apply instead, and where those would run it or ask, it's recorded:

- the chat's and project's limits (`restrict`) still refuse first;
- the user's Deny still refuses ("turned off" is never proposed);
- taint, private-data disclosure, a loaded skill's manifest and a workflow's escalation no longer refuse: they become the card's reason and flags (`ApprovalFlag`), exactly as they would on a live card, and the taint sources are stored;
- the tool's own precheck still refuses (a write over a file the run never read);
- the run may propose at most 5 calls (`Proposals.MAX_PER_RUN`); at most 50 wait at once (`MAX_PENDING`); the same call proposed again while one waits isn't recorded twice: not by the same chat, and not by another run of the same task (each run has a chat of its own, so an hourly task would otherwise add an identical card every hour, each approvable on its own, and fill the cap for every task; #536). The run is told it's already waiting.

The model reads a normal, non-error result: "Not run yet: this is an unattended run, so Locus recorded the call as a proposal for the user (…). Don't call it again. In your final answer, say what you proposed." The audit log records `PROPOSED`, which Activity shows as "Proposed".

**Prompt caches.** Nothing in any chat's system prompt or tool list changes, and no tool was added: the run learns about proposals from the call's result. The scheduled run's own first message (written fresh for each run) now says sending an email, adding an event, writing a file, setting a timer or alarm, playing music or opening directions is recorded as a proposal, where it used to say the run can't write or send anything. Interactive chats, the Read-only chat mode and the Telegram remote chat are unchanged: they aren't unattended, so they never propose.

Helpers that a scheduled run starts still refuse: only the run's own agent proposes, so a helper can't add to the user's list on its own.

### Which tools may be proposed

`Proposals.TOOLS`, deliberately short. Each writes or sends one thing the user can read in full on the card, and none spends money or drives a screen.

| Tool | Why it's on the list |
|---|---|
| `email_send` | A mail from the agent's own mailbox. It always asks in a chat too; the card shows the recipients, subject and body. |
| `calendar_create` | A new event in the one calendar the user lets Locus change; guests show in caution. Repeating events are created as a whole series, as in a chat. |
| `write_file` | A file in the workspace, a draft the user can open. Never a connected folder (the user's own files outside Locus, `Tool.asksFirst`): those are refused as before. |
| `device_timer`, `device_alarm` | Clock starts them without its own screen (#840), so the card is the question. The timer runs from the approval; the alarm is for the next time the clock shows that hour ([timers and alarms](phone-integrations.md#timers-and-alarms)). |
| `device_play_media`, `device_directions` | The music or maps app may start at once (#984), so the card is the question, as for a timer ([music and navigation](phone-integrations.md#music-and-navigation)). They need Locus on screen, so approve them in Locus. |

Not on it, and why:

- **Payments, the browser and anything that drives a page**: a proposal is approved later, against a page that has changed or gone; payment-like clicks always confirm on the spot.
- **Shell commands, SSH, deploys, deletes**: their effects can't be shown field by field on a card, and they run against a machine whose state has moved on.
- **Edits to existing files** (`edit_file`, `multi_edit`): Locus forgets after a restart which files a chat has read, so an edit approved the next day would be refused. A run can propose a new file instead.
- **Memory and skills**: they have their own approval flows (docs/design/memory-approval.md).
- **Other phone hand-offs** (SMS, dial, share sheets): they need the user's screen anyway.
- **`notify_me`**: not needed. It only reaches the user's own channels, so background runs may already use it.

### Approving

`AgentRunner.approveProposal`:

1. **Once, whatever happens.** The proposal is claimed with one statement, `UPDATE … SET status = 'RUNNING' WHERE id = ? AND status = 'PENDING' AND expiresAt > now` (`CLAIM_PROPOSAL`). Of two taps, a tap and a retry, or a tap racing the expiry, exactly one gets past it; the others are told it was already answered or expired. A proposal a process was running when it died stays RUNNING; at the next start it becomes INTERRUPTED ("Locus closed while it ran: check if it happened") and is never run again. At most once, never twice.
2. **Not in the middle of a turn.** It holds the chat's slot like a rewind does; if the chat is working, the user is asked to try again when it's done.
3. **Through the normal path, with today's settings.** A one-call `AgentLoop` (`runApproved`) with the chat's tools, the user's policy now, the chat's and project's limits now, the chat's workflow, trusted hosts and skill manifests, and taint from the chat's history plus the stored sources. The call always asks (so the result says "the user approved this call", never "allowed by a rule"), and the user's tap stands in for the gate only for **that** call: if the checks now ask for something the card didn't show (a new flag such as "the task read your private data"), it isn't run and the chat is told to ask again in a chat. A tool the user turned off since, plan mode switched on, or a precheck that now fails stops it too.
4. **Nothing is remembered.** The loop has no `ApprovalMemory`, so no "Allow for this chat" or "Always" can come out of a proposal, and the card offers none.
5. **Secrets never reach the model**: the tool resolves them itself, as in a chat, and the result is what the tool returns.
6. **The agent is told.** The outcome is appended to the run's chat as a Locus note (`ModeNote.proposalApproved` plus a result part): "The user approved your proposed email_send call (call-1) in Needs you, and Locus ran it … Its result: …", or why it didn't run. It doesn't start a turn; the agent reads it the next time the chat continues, and the chat shows "Approved in Needs you: …" as a line of the run's turn. The audit log records the call as the user's approval.

**Decline** marks it declined; it never runs and the chat isn't changed. **Expired** proposals (7 days, `Proposals.EXPIRY_MS`) stay on the list as read-only cards ("Expired 2 days ago · it never ran") with Dismiss; the claim refuses them, so even a tap in flight can't run one. Failed, interrupted and restored ones are rows with Dismiss; tapping opens the chat. Done and declined ones leave the list: the query leaves them out (`ProposalDao.observeOpen`), and at startup proposals made more than 30 days ago (all expired by then, so none can run) are deleted (`ProposalRepository.KEEP_SETTLED_MS`), so the table doesn't grow with every run.

### Storage

**Room schema change: v19 → v20** (`AutoMigration` with `NeedsYouMigration`):

- a new table `proposals` (id, chat, task, the task's title, call id, tool, arguments, summary, reason, flags, taint sources, preview rows as JSON (a file change's arguments in place of its diff), created, expires, status, decided, outcome, dismissed), indexed by chat and status, deleted with its chat (`ON DELETE CASCADE`); deleting the task keeps what it proposed;
- `scheduled_tasks.lastSeenRunAt`, the unread mark for results. The migration sets it to each task's `lastRunAt`, so updating doesn't present every old result as new.

`NeedsYouMigrationTest` runs the generated SQL on the v19 schema with the system sqlite3 (as the other migration tests do): existing tasks keep everything and count as read, the shape matches a fresh v20 database, proposals go with their chat, the claim runs once and never after expiry, and the restore statement; the path from v18 is covered too.

Unread results reuse what the task already records (`lastRunAt`, `lastConversationId`, `lastSummary`, `lastOutcome`) and the run's receipt; only the "seen" mark is new.

### Backups

The database is in every Locus backup, so proposals are too. A backup is a snapshot: a proposal waiting in it may have been approved and run after the backup was made, and restoring it as waiting would let the same email go out twice. So when a restore is confirmed, before the swap, `RestoredProposals` sets every PENDING or RUNNING proposal in the **staged** database to STALE (`RETIRE_RESTORED_PROPOSALS`, with the same bundled SQLite Room uses). After the restore they show as "From a restored backup: it won't run", with Dismiss. A backup from before v20 has no such table and is left byte for byte. Expiry is an absolute time, so an old backup's proposals would be expired anyway; STALE covers the recent ones. (`RestoredProposalsTest`.)

## App lock

Exactly as the chat list ([app lock](app-lock.md)):

- With Lock Locus on, home (and so Needs you) shows only after the unlock.
- An item from a locked chat this session hasn't unlocked keeps its place but shows only "Locked chat" with a padlock and its state ("Waiting for you", "Proposed an action", "New result"): no title, no summary, no card, no arguments. Tapping opens the chat, whose gate asks. The task's title of a locked run's result is hidden too.
- The feed waits until the lock's settings are read, so nothing shows before it can be hidden.

## The notification

One notification for all waiting proposals, never one per item (`NeedsYouNotifier`): "2 things need you", and up to three lines "Morning inbox: Send email to …", then "and N more".

- It alerts when a scheduled or triggered run has just proposed something (`TaskWorker` calls it after each run). Approving, declining or dismissing only updates it if it's still showing (or removes it when nothing waits), so a notification the user swiped away doesn't come back for a decline.
- **A locked chat's proposal is counted but never described**, lock on or off; if every waiting proposal is from a locked chat, the text is "Open Locus to see what's waiting".
- With Lock Locus on it is `VISIBILITY_PRIVATE` with the public version "Locus · Unlock your phone to see details" (`LockedNotifications.privateWhenLocked`).
- It has **no actions**: a tap opens Locus, which shows its own lock first. Approving happens on the card in Locus, never from the shade, Telegram or voice, so there is no action to guard with `setAuthenticationRequired` on Android 12+.
- Its channel is "Needs you". **A run that proposed something posts only this one**: `TaskWorker` holds the run's own result notification until the run ends and drops it when `ProposalRepository.proposedIn(chat, start)` is true for the run's own chat (another task proposing at the same time doesn't hide this one's result, #536), since the summary announces the run and its result waits in Needs you as an unread result. A run that proposed nothing posts its result notification as before, and a run stopped or failed part-way posts what it held at once.

Live approvals, questions, budget pauses and coding agents' asks have their own notifications, one each (below).

## The widget

Built 2026-12-18 (#325). Not yet tried on the phone. A third home-screen widget, **Needs you** (`LocusNeedsYouWidget`, 3×2, resizable down to 2 cells by 1), for "what needs me?" without opening Locus:

- **The header** counts what needs an answer, as home does: everything waiting in a chat and proposals that can still be approved. "3 things need you", and the whole widget is amber ([the look](android-bridge.md#the-look)). Results to read aren't among them since 2026-12-30 (look C, chosen by the owner from pictures, 2026-12-30): they don't need the user, so on their own they are "2 new results" on the neutral widget. With neither, "Nothing needs you". A tap opens home, where Needs you is (`LaunchActions.NEEDS_YOU`, which goes back to home from any screen, without the ask bar's keyboard).
- **Rows**: the first three in Needs you's order (waiting, then proposals, then results), as many as fit (`WidgetLayout.needsYou`: one at two cells tall, three at the phone's 4×2; fewer with larger text, never cut). Each is the chat's or task's title over Locus's own phrase for its state: "Needs your approval", "Asks you a question", "Paused at its budget", "Needs you to sign in", "Needs you in the browser", "Proposed an action", "New result". Never what an approval, question, proposal or result says: no tool, summary, arguments or answer. Titles go through `WidgetText.clean` with the vault's values scrubbed, as the status widget's task titles; when the vault can't be read, rows show their state only.
- **Taps**: a waiting item or a result opens its chat (`OpenChatLink`, as notifications), where its card is and where opening marks a result read; a proposal opens Needs you, where Approve is, as its notification does. Nothing is approved or answered from the widget. Every tap opens MainActivity, so the app lock asks first, and a locked chat's own gate asks again.
- **Locked chats**: outside Locus a locked chat is never named, unlocked session or not (`AppLockSettings.lockedChats`, as the notifications and shortcuts): its row is "Locked chat" with "Waiting for you", "Proposed an action" or "New result", and still opens its chat, whose gate asks. **Lock Locus on**: only the count (of what needs an answer, or of results) and "Open Locus to see what's waiting."; no rows.
- **States**: "Loading…" until both the feed and the lock's settings are read (the widget waits up to 5 s for them before showing it), so nothing shows before it could be hidden; "Couldn't check what's waiting. Tap to open Locus." when reading fails, read again after 30 s (`needsYouWidgetStates`); the empty state above.
- **Updates**: no periodic updates (`updatePeriodMillis` 0). `LocusWidgetUpdater` collects `NeedsYouWidgetFeed.state` only while a Needs you widget is placed (a check at start, then the receiver's `onEnabled`/`onDisabled`), and pushes only when the visible model changes (`distinctUntilChanged` on it: an item's age or a proposal's arguments change nothing), at most once a second. Needs you's own minute tick, for proposals expiring, runs while the widget is placed and Locus's process is alive.
- Home screen only (`widgetCategory="home_screen"`), not the lock screen. Text and vectors, no bitmaps.

## One list

Before 2026-12-16 a coding agent (Claude, Codex… through ACP) asking for permission, a plan approval or a sign-in notified nobody: AgentService only looked at Locus's own runner, the waiting banner and Needs you only at `RunState`, and an agent's turn that ended in the background said nothing. Now everything that waits on the user is one list, `AttentionList` (core/data `attention/`), and every surface reads it:

| Item (`Attention`) | Key | From |
|---|---|---|
| `Approval` | `chat:approval:<callId>` | Locus's approvals, helpers' included |
| `Question` | `chat:question:<callId>` | `ask_user` |
| `Budget` | `chat:budget` | a task paused at its budget |
| `AgentPermission` | `chat:permission:<id>` | an agent's `session/request_permission`; Claude's plan approval (`switch_mode`) is one, said "has a plan ready" |
| `AgentQuestion` | `chat:elicitation:<id>` | an agent's `elicitation/create` ([external agents](external-agents.md), "Questions") |
| `AgentSignIn` | `chat:sign-in` | an agent that needs a sign-in while a message waits for it |
| `HandOver` | `chat:browser` | Locus's agent handed its browser over (`browser_ask_user`), since 2026-12-28 (#778) |

Keys are `chatId:id` because an agent's request ids are only unique in its session. Scheduled runs never wait (they're read-only). Each item keeps the time the list first saw it, oldest first (`trackAttention`).

- **Notifications** (`AttentionNotifier`, started by the Application for the process's life, not tied to AgentService, so a sign-in after the turn ended still notifies): one per item, id from its key, on the high-importance approvals or questions channel, in one group with an Inbox summary from two on. The summary stays until the last one goes: Android takes a group's notifications down with its summary. An item that leaves the list (answered in the chat, in Telegram, by another notification; withdrawn; the turn ended) is cancelled at once. The planning is pure (`AttentionPoster`, tested with a fake sink): each item alerts once; with Locus on screen nothing is posted and the posted ones go (the banner says it); back in the background they return silently. Notifications off: nothing is posted.
  - Locus's approval: Deny, and Allow when the notification says all of it ([below](#what-a-notification-may-answer); needs the phone unlocked, so Android 12+ only, as before). Question: its options and Reply. Budget pause: Stop and Continue, now on the high channel too (it used to be on the low status notification only).
  - Agent permission: Deny (reject once) and Allow (allow once, needs the unlock). "Always" options (allow always, reject always) are never offered or sent outside the chat: they change what the agent may do from now on. A request with no allow-once option has no Allow; one with no reject-once option has no Deny.
  - Agent question: when its form is a single choice and/or one short text field, the choices as buttons (up to three; two with Reply) and Reply (`QuestionReplies`); the answer is the form's defaults plus that value, checked against the schema, and a reply the form refuses isn't sent. Every one of these needs the phone unlocked (`AskButton.AGENT_ANSWER`): the agent acts on the answer at once, so below Android 12, where that can't be enforced, there are none. Anything else, and a link to open, has no actions: the tap opens the chat.
  - Agent sign-in: "Claude needs you to sign in · Your message is waiting", the tap opens the chat.
  - Browser handed over: "Locus needs you in the browser · Open Locus to go on". No actions, no Reply, and nothing of what the agent wrote: the page may wait for a sign-in code, which is typed in Locus only ([browser](browser.md), "A sign-in code, typed in the chat").
  - **The unlock is checked again when an answer arrives** (#686). A button can be pressed by an app with notification access or from a bridged device (a watch, a car), also while the phone is locked, so `ApprovalReceiver`, `BudgetReceiver` and `AgentAskReceiver` let Allow, Continue and a coding agent's Allow, choices and Reply act only with the phone unlocked (checked again for about 1.5 s if it still reads locked), the chat not a locked chat and, with Lock Locus on, its session open (`NotificationAnswerGate`, the same `AskButton` rule the buttons use). Otherwise nothing is answered, the request keeps waiting, and its notification is posted again with "Open Locus to answer" (`AttentionNotifier.remind`, `AttentionPoster.remind`); the first refusal for a request alerts (covered by the Live Update, the brief alert), later ones repost it quietly. Its tap opens the chat. Deny, Stop, a coding agent's Reject and Locus's own question answers act in every state. So Allow on a watch while the phone is locked now buzzes the watch and the phone again instead of approving; Deny still works from there. See [app lock](app-lock.md#notifications).
  - The receiver (`AgentAskReceiver`) reads only the intent's data (chat, request, option), checks the unlock (above), answers through `ExternalAgents`, and when nothing was answered (the session is gone, already answered) takes the notification down; one still waiting comes back from the list.
  - With Lock Locus on, Allow, Continue and a coding agent's answers aren't offered (on the notifications or the Live Update): the approval keeps Deny, a budget pause Stop, an agent's permission Deny, and an agent's question none (its text lists the choices and says to open the chat). The tap opens Locus to answer.
  - A locked chat's item is the locked notification without actions, as before; with Lock Locus on, `VISIBILITY_PRIVATE`. Until `AppLock` has read its settings (its status is null at start) every chat counts as locked and the lock as on (`AskLock`), so nothing is named or answered early.
  - Request ids come from `ExternalRequestIds`, which follows the clock: a reconnected or restarted session never reuses an earlier one's number, so an old notification's or Telegram's button finds nothing instead of answering a new request.
  - **Live Update** (Android 16): when the status notification already carries the first item's buttons, AgentService says so (`AttentionNotifier.cover`) and that item isn't kept twice. The Live Update is on the low-importance status channel and never alerts, so an item it covers before it ever alerted is posted once on the high channel to sound and peek, and times out after 10 s (`setTimeoutAfter`), leaving the Live Update's buttons. When the Live Update moves on, the item gets its lasting notification without alerting again.
- **Waiting banner** (`WaitingChats`, from the same list; a sign-in is its own kind, "Needs you to sign in", and so is a browser handed over, "Needs you in the browser"): on home, in a Locus chat, under an agent chat's header as in a Locus chat (`ExternalChrome.waiting`, the frame both chats share), and app-wide under Settings, Library, Tasks, Workspace, Agents, Activity, Analytics and Projects (`AppWaitingBanner` below `MainActivity`'s navigation; not with the terminal or browser, which have their own bottom controls). It takes its own room: the screen above ends where it starts (it takes the navigation bar, consumed for the screen), so it never covers a list's last rows; it steps aside while the keyboard is open, so it never sits over a field; TalkBack announces it (a polite live region).
- **Needs you**: an agent's ask is a row (`Waiting.Agent`): what it asks, who, the chat; the tap opens the chat. A locked chat's row is redacted as the others.
- **Telegram** approvals by button: an agent's permission is offered like Locus's (`AgentTelegram`: call id `agent:<id>:<chat>`), Allow sends allow once, Deny reject once; without an allow-once option it's sent without buttons, to be answered in Locus.
- **Telegram** remote mode: when the Telegram chat's own task hands its browser over, the bot says to open Locus ([Telegram remote](telegram-remote.md), "When the browser needs you").
- **Notifications off**: Needs you, Locus's approval card and an agent's permission card say "Notifications are off: you won't hear about approvals." with Turn on (Android's notification settings for Locus), read again on every resume (`NotificationsOffLine`, core/ui).

### What a notification may answer

A pop-up shows its buttons beside one line of text, and people press them there. So Allow is on an approval's notification and on the Live Update only when that line holds the whole request (`AttentionActions.mayAllow`, `NotificationLine`):

- Locus's approval: it may be answered outside the card at all ([approvals](approvals-waiting.md#where-an-approval-can-be-answered)).
- A coding agent's: its title and command are all of its input, with no file change, file or place they don't name (`AcpToolCall.saidInWords`). A title is the agent's own and can name a file and say the opposite of what is done with it, so it says a value only where it is that value and nothing else. For a call that reads, searches or opens a page, its one text may stand in the title as words of its own ("Read a.txt"). Any other value, a switch or an empty one is answered in Locus. The folder a command runs in is such a value too, `/workspace` included. The notification's title is the card's, by the kind of call: "Claude wants to delete a file" (`ExternalPermission.title`).
- The text is one line, with no character that can't be seen, and fits the pop-up at the phone's width and font size.

Otherwise the notification keeps Deny, says "Open Locus to answer", and its tap opens the card. Its opened text has the request, the reasons and the reviewer's note whole.

### How notifications look

Changed 2026-12-30 (look C, chosen by the owner from pictures, 2026-12-30). Android's own templates, as before: standard, BigText, Messaging and, for a plan's steps in a Live Update, ProgressStyle. No custom views, and never colorized, which a Live Update may not be. What Locus adds is the colour of the icon and buttons, which says a state as it does in the app (`NoticeLook`):

| Colour | Notifications |
|---|---|
| Amber | Everything that waits for the user: approvals, questions, budget pauses, sign-ins, proposals, "tap to continue", and the live status while it waits |
| Green | A run, a scheduled task or a job that finished |
| Red | One that failed, a reply that wasn't sent, a failed backup |
| Locus's own | The live status while it works, a stopped task, research that reached its budget, reminders, updates, downloads, remote mode |

The title says the same in words. A locked chat's notice has Locus's own colour whichever way it ended, and so has what a lock screen shows where the phone hides sensitive content: every notice in another colour has a public version (`publicNotice`), with Lock Locus on or off. The colours are resources in core/data and core/ondevice (`colors.xml`, light and dark), since neither sees the design system; `NoticeColorsTest` (app) holds them together.

## Finished

"Finished" or "failed" when something the user started ends while they aren't looking (`FinishedNotices`, one per chat or job, the "Finished" channel; `notifyRunEnd`: user-started, not stopped, its chat not on screen). A locked chat's notice (or any while the lock isn't read yet) says only "Locus · A locked chat has news", never its title, agent or reply (`FinishedNotices.shown`); with Lock Locus on every one is `VISIBILITY_PRIVATE` with the public "Unlock your phone to see details".

**As a message** (#975). A reply that finished comes as a `MessagingStyle` message from who wrote it (Locus or the coding agent), its Markdown turned into plain text (`PlainMarkdown` in core/model, shared with read aloud) and cut at 600 characters. A watch or glasses can show it or read it out ([Google's glasses](https://developer.android.com/develop/xr/jetpack-xr-sdk/glasses/notifications/behavior), read 2026-12-25: sender and body go to Gemini Live). What Locus says about a run (it couldn't finish, a research run's goal, "Tap to see the result", a job) is no message and keeps its title and text. Thinking is left out before anything is counted, text is read until there is enough of it, so a few long addresses don't use it up; one line is read up to about 4,000 characters, and a picture written into the reply itself (a link to `data:`, not one in code) counts as its description. Whatever is left out ends in "…". Only real HTML tags go, in lower or upper case, so `List<Foo>` and `Box<A>` stay. A reply without words (only a picture) says "Tap to see the result". Task results keep the task's title and get the same plain text.

**Reply** on such a message sends the text as the user's next message in that chat (`FinishedReplyReceiver`, `ChatReplies`):
- Offered as a coding agent's answers are (`AskButton.CHAT_REPLY`): only on Android 12+ behind the phone's unlock, never for a locked chat, with Lock Locus on, or while the lock isn't read. Checked again when it arrives (`answerAllowed`). A process started just for the reply waits for the lock's settings first.
- Only the intent's data names the chat. The PendingIntent works once (`FLAG_ONE_SHOT`, kept by Android, so also after Locus was closed), and a newer notice of the chat replaces it.
- A coding agent that was closed is started for it (`ExternalAgents.reply`), with the foreground service held from before the start, and closes after the turn when no screen shows the chat. A turn already running gets it as a queued message.
- Sent: the notice shows it under the message, silently, until the run's own notice or opening the chat replaces it. Not sent (locked, or the send failed): the message stays, and under it Locus says "Your reply wasn't sent. Open the chat to send it." The words wait in the chat's draft, after what was typed there and never over it (`ChatReplies.keep`, `ChatDrafts.add`), also when the chat is open: its box gets them at once, without the Undo a [moved draft](move-draft.md) has. A temporary chat's draft stays in memory. A locked chat's draft gets them too, while its notice says only that the reply wasn't sent. If the chat was deleted, the notice says so and its tap only opens Locus.
- What the user undid goes along with the reply, as with any message to a coding agent ([change tracking](change-tracking.md)).

**The chat's title** stands beside the app's name (`setSubText`), so two chats' notices can be told apart: only when the chat isn't locked and Lock Locus is off, and not for a title that says nothing ("New chat", or just the agent's name). Locking a chat takes its finished notice down (`ChatNotices.clearFinished`), since it may show the chat's words.

- **Locus runs**: any run the user started (before: research only), not a scheduled run (TaskWorker has its own), not a summary, not after Stop, not when a queued message starts the next turn. It shows the reply as Locus's message, or "Locus couldn't finish".
- **Agent turns** (`RunFinishedWatch`, from each open agent chat's state): done with the reply as the agent's message, an error with its message, the agent ending or dropping, and "Your message to Claude wasn't sent" when it couldn't start. Not after Stop, and not for a sign-in (that's on the list).
- **Agent installs** (now kept alive by the foreground service, `ExternalRuns.busy("install:<id>")`, as sign-ins are), **Linux** installs and **model downloads** (LiteRT and GGUF): done or failed, while Locus isn't on screen.
- Opening a chat, however it's opened, takes its finished and tap-to-continue notifications down (`ChatPresence`, from the chat routes); a task's result seen (opened, marked read, Mark all read) takes its result notification down (`TaskWork.resultsSeen`).
- Two downloads at once each keep their own progress notification (`DownloadNotificationIds`; the LiteRT one had one fixed id, GGUF's low 12 bits collided).

## A muted chat

"Mute this chat" in a chat's menu (on Home, All chats and in the chat, a coding agent's chat too) makes that chat's notifications quiet (#984): what it waits for, its finished notice and "Tap to continue" still come, without sound, vibration or a pop-up. Nothing is hidden, so an approval is never missed by muting: it stands in Needs you, in the shade and on the chat's row as before. The row says "Muted".

- Stored as `AppSettings.mutedChats`, chat ids only, so no database change. It goes when the chat is deleted for good (`SettingsRepository.forgetChats`) and is in a backup with the other settings. A fork starts unmuted.
- `AttentionItem.quiet` is the one place that says whether an item may alert; the poster asks nothing else. `EndNotice.quiet` does the same for a finished notice, and a locked chat's notice keeps it.
- Not muted with it: a scheduled task's result (every run has its own chat, and the task has its own notification choice), the count of proposals, and remote mode's Telegram messages.

## Tests

- `ProposalsTest` (core/agent): a scheduled run's email becomes a proposal with its exact arguments, call id and flags, nothing is sent and nobody is asked; a tool set to Allow is proposed too; a tainted run's proposal carries its sources and reason; non-proposable tools, a tool turned off, a connected folder, no sink, a Read-only chat (not unattended) and a helper are refused as before; an interactive chat asks and runs; at most five per run, a repeat not counted; a sink's refusal; approving runs exactly the call once as the user's approval with nothing appended, re-checks the policy and the chat's limits, a refusing gate runs nothing, and taint is still shown.
- `ProposalApprovalTest` (core/data, the full app graph): a scheduled run's `write_file` is recorded and not written; Approve writes it once, marks it done, audits it as the user's approval and adds the note to the chat; a second tap and two taps at once run it once; declined and expired ones never run; a tool turned off since is blocked and the chat says why; nothing is remembered; an interrupted one never runs again; duplicates and the 50-waiting cap; a proposal goes with its chat; rows read back with flags, taint and preview.
- `NeedsYouFeedTest` (core/data): waiting items from every chat oldest first with their titles; locked chats redacted until the session is unlocked; proposals oldest first, expired shown as expired, settled ones gone, only waiting ones counted; unread results newest first; the notification never describes a locked chat's proposal and counts the rest.
- `HomeAsksTest` (feature/chat): a request that comes in goes under the others and none moves, each is answered only for itself, Home beside a chat, and back after the process ended.
- `RestoredProposalsTest` (core/backup) and `NeedsYouMigrationTest` (core/database), above.
- `NeedsYouHomeTest` (feature/chat, through the home view model): a scheduled run's proposal and result reach home, Approve runs it and says so, Decline says so, a result opened is marked read, a locked chat's items are redacted until the unlock.
- `NeedsYouWidgetTest` and `NeedsYouWidgetStatesTest` (core/data): the count and the first three in order, what a row opens, nothing an item says, locked chats never named even with the session unlocked, Lock Locus on, empty, cleaning and scrubbing; loading until the lock is read, no repeat for an unseen change, a failed read and its retry, the vault read only when a title could show. `LocusNeedsYouWidgetTest` (app, Robolectric): the content composed into RemoteViews and applied, each state's text, rows by size, a tap on each row. `NeedsYouWordsTest`, `WidgetLayoutTest`, `AppNavigationTest` and `AppIntentsTest` (the header and rows' intents), `WaysInTest` (every widget receiver and its provider info). Glance can't be drawn by the screenshot tests, so the widget isn't in the screenshot set.
- `HomeNowTest` and `HomePagesTest` (feature/chat): each job in one place, what needs the user above the doors, a provider's name only beside another's, Home staying where it is while a tile comes and goes.
- `HomeScreenshots`: home with the feed (waiting items, proposals, results, locked items), an empty feed, a proposal card, an expired proposal and a locked chat's items.

- `AskSafetyTest` (core/data): Allow and Deny send only the once options (the fixture's allow always never), no Deny or Telegram buttons without reject once, which buttons need the unlock, an unknown lock counted as locked, a locked chat's finished notice. `ElicitationSafetyTest`: a catastrophic pattern can't hang the check, only web links open, ids aren't reused across sessions, secret-looking fields.
- `AttentionListTest`, `AttentionPosterTest` (fake sink and clock), `QuestionRepliesTest`, `AgentAskReceiverTest` (the receiver's answers against a scripted ACP agent), `RunFinishedTest`, `RunFinishedWatchTest` (an agent's turn to its notification), `FinishedNoticesTest` (what Android gets, locked and not), `FinishedReplyTest` (a reply after a restart, a chat that is gone, a refusal) (core/data), `PlainMarkdownTest` (core/model); `NeedsYouFeedTest` has the agent rows; `TaskRepositoryTest` the result notifications taken down; `DownloadNotificationIdsTest` (core/ondevice).
- `ExternalQuestionScreenshots` (feature/chat): the notifications-off line on a permission card, the banner in an agent chat.

## Not covered

- Approving from the notification, Telegram or voice. A proposal is approved on its card in Locus only.
- Editing a proposal before approving it (change the email's wording). Decline and run the task again, or ask in the chat.
- Proposals from helpers of a scheduled run.
- `edit_file` and other tools beyond the three above; adding one means checking that its effects can be shown on a card and still make sense days later.
- A per-task history of results: Needs you shows each task's latest run, like Tasks.
- "Pause when the user takes over" and "unmetered-only" from the same roadmap line are separate items.
- An agent's question answered from a notification isn't added to the chat's transcript (it isn't when answered in the chat either); the agent's own reply says what it did with it.
- The notifications, the Live Update cover and the app-wide banner are not yet tried on the phone.

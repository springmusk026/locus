# Coding agents in the normal chat

Status: designed 2026-12-08; phase 1 (listed chats and routing) and phases 2 and 3 (the picker's Coding agents card, conversion, and slash commands) built 2026-12-08, none yet tried on a phone. Phase 4's frame (one header, dock and transcript list shared with the normal chat, section 5) built 2026-12-16, not yet tried on a phone; the composer's move to `LocusComposer`'s agent variant and phases 5 to 7 are planned. Builds on [external agents](external-agents.md) and the chat parity work (#477). Code for phase 1: `OBSERVE_LISTED` (`core/database/.../Daos.kt`), `EXTERNAL_EMPTY_IDS` and `EXTERNAL_SEARCH_TEXT` (`ExternalAgentChats.kt`), `ConversationRepository.listed`, `listedEmptyIds`, `agentOfChat` and `searchListed`, `ExternalAgents.activity`, `ChatGate.kt` (feature/chat), `ChatShortcutPlan`, and the guard in `AgentRunner`.

The owner's direction: Claude Code, Codex and the other coding agents should be part of the normal chat experience, not a separate screen. A coding agent becomes something a chat can be with, like a model: its chats sit in home's list, search and projects, open from the same route, and (later phases) are started from the model picker, a `/` command or the home composer, and can hand a conversation over to or from Locus's own agent.

## 1. Where it starts

Before this work an agent chat was a hidden `conversations` row (`agentType = "external-agent"`, empty system prompt) with its own row in `external_agent_chats`, reached only from the Agents screen, with its own route (`ExternalChatRoute`) that had no app-lock gate. Hidden kept it out of everything that lists `hidden = 0`, which was both the user's lists and everything the model reads.

## 2. Data model

**How a chat knows it's an agent chat:** `Conversation.external` (`agentType == "external-agent"`) plus its `external_agent_chats` row. No new column, no schema change: the database stays at version 22.

**Rejected:** a `kind` column, or clearing `hidden` for agent chats. Every `hidden = 0` reader would then need its own exclusion: `observeEmptyIds` would hide them (they have no `messages`), recovery would walk them, and their titles would go into the frozen "recent chats" of new chats' prompts. Too many places to forget.

**Two lists instead of one:**

| Reader | Query | Agent chats |
|---|---|---|
| What the model may see: a new chat's recent chats (`buildPrompt`), `chat_history_search` (listing and search), memory suggestions, recovery after a restart (`AgentRunner.recoverInterrupted`) | `ConversationRepository.all`, `allOnce`, `search` (`observeVisible`, `hidden = 0`) | never |
| The user's lists: home, All chats, search, project pages and counts, launcher shortcuts | `ConversationRepository.listed` (`observeListed`: `hidden = 0`, or an agent chat with its `external_agent_chats` row) | yes |

- **Empty chats:** home hides chats nobody wrote in. `listedEmptyIds` is Locus's empty chats plus agent chats whose transcript has no `user` item, found with SQLite's JSON1 (`json_each(transcript, '$.items')`, `json_extract(value, '$.type') = 'user'`; the app's bundled SQLite has JSON1). `type` is kotlinx's class discriminator for `ExternalItem`; a test pins it. A new chat's transcript is `{}` (defaults aren't written), so it counts as empty. A chat replayed from the agent's earlier sessions has user items and is listed.
- **Search:** `searchListed` runs the normal search (titles and Locus's full-text index) over `listed`, then adds agent chats whose transcript has every word: SQL narrows to transcripts containing the longest word (`instr(lower(transcript), …)`), then the user's and the agent's text is decoded and matched the way titles are (word prefixes, quoted phrases), so JSON keys don't match. Each hit has a snippet (`TranscriptSnippet`): the newest message, the user's or the agent's, with the most of the search's terms, a few words around its first match with the matches marked, and "You" or the agent's name with when; tapping it opens the chat at that message. Tool calls and thoughts aren't searched. Words shorter than two letters search titles only, as for Locus's chats. SQLite's `lower()` folds ASCII only, so a non-ASCII word in another case can be missed by the first cut.
- **Agent per chat:** `agentOfChat` (chat id to agent id) from `external_agent_chats`, for the logo and name.

**Defence in depth:** `AgentRunner` refuses an agent chat. `send`, `sendCompare`, `sendWorkflow` and `sendFromApp` store no message and start nothing in one, and `run` returns before building a request, so resume, regenerate and recovery can't either. An agent chat's messages go to the agent through `ExternalAgents` only.

## 3. Phase 1: listed chats and routing (built)

- **Home** rows come from `listed` minus `listedEmptyIds` (a chat with an agent working stays). An agent chat shows the agent's logo (`AgentLogo`, the registry mark, or the terminal icon for a custom agent) where a Locus chat shows its provider badge, and the agent's name where the provider's name goes ("2 hours ago · Codex"). Working and asking come from `ExternalAgents.activity` (each open session's state, plus `ExternalRuns.active`): a running turn shows Working and can be the featured card; a permission question, or a sign-in a waiting message needs, shows as waiting for the user. Pin, rename and lock act on the conversation row as for any chat. Delete goes through `ExternalAgents.delete`, which stops the agent first, then deletes the rows (the transcript cascades); the draft and lock entries go too.
- **Search** (All chats) uses `searchListed`. Transcript hits show the title, time and agent.
- **Project pages** list their agent chats with Locus's ("3 hours ago · Claude"), and project counts on home and in Projects include them.
- **Launcher shortcuts** come from `listed`: an agent chat can be a pinned or recent shortcut, opening `ChatRoute`. It isn't a Direct Share target (`ChatShortcut.shareable`): a share lands in Locus's composer as a draft, which an agent chat doesn't take, and `shareTarget` refuses an id that isn't a shareable target.
- **Opening an agent chat** shows its saved transcript at once and starts the agent in the background; a session picked from the agent's list loads its earlier messages on open ([external agents](external-agents.md), "Reopening a chat").
- **One route:** `ChatRoute(id)` renders `UnifiedChatRoute`, which reads the conversation before any chat view model exists: loading (the design system's spinner after 300 ms), "This chat is gone" with Back when no such chat exists (a stale shortcut or link), the agent's chat when `external`, else Locus's chat. A chat deleted while open keeps its screen, which says so itself. `ExternalChatRoute` stays `@Serializable` for saved back stacks and renders the same gate. Both sit inside `ChatLockGate`, so a locked agent chat asks to unlock like any other (before, agent chats had no lock gate). The Agents screen and "earlier sessions" open chats through `ChatRoute`.
- **Unchanged on purpose:** the model-facing readers in the table above, the Agents screen (its own recent list stays until phase 6), the agent chat screen itself.

Tests: `ListedChatsSqlTest` (the three queries on a real SQLite), `AgentChatsListedTest` (listed, empty, search; all/allOnce/search/recent chats/chat_history never see agent chats; the runner refuses one; activity), `AgentChatsHomeTest` (home rows, search, pin and rename, delete through ExternalAgents, project page, the gate's decision), `ChatShortcutPlanTest`, and the `home-agent-chats` and `home-search-agents` screenshots.

**Without a model provider (#551).** Home doesn't need one to list chats, Needs you or agent chats, so it shows them under a "Connect a model" card (no close button; it goes once a provider is saved). Search and All chats work as usual. The ask bar stays where coding agents are offered: its placeholder says "Ask a coding agent", and Send without an agent picked opens the model sheet on the Coding agents tab, keeping the text; `ConversationsViewModel.start` also refuses to start a Locus chat with no provider. `HomeNoProviderUiTest`, `ConversationsViewModelTest`.

## 4. Phases 2 and 3: picking an agent (built)

### Picking an agent

- **The tab.** Since the sheet's redesign (docs/design/model-picker.md, "The sheet") agents are the sheet's **Coding agents** tab (`agentTab`, `AgentsTab`) rather than a card between Recent and the providers. `/acp` (`agentsFirst`) opens on it. Search matches agents by name or id and the tab says how many matched. Ready agents come first, agents not on the phone yet fold under More agents, and ones that can't run here go last. Each row shows:
  - the agent's logo;
  - the place a pick uses ("This phone", "On mac-mini · ~/garden"), "Choose where it runs" when there's a choice and no answer yet, or why it can't ("Needs Linux on this phone", "Needs a computer over SSH");
  - its state chip (Ready, Needs sign-in, Not installed, Checking…, Runs over SSH);
  - an Install chip for a built-in agent missing on the phone (with machines set up it asks where first);
  - with machines set up, a server button that changes the place ([Where an agent runs](external-agents.md#where-an-agent-runs-920)).
- **Rows that can't run.** They can't be tapped, but keep full contrast under "Can't run here". Their reason is the subtitle, so they get no chip. One "Set up Linux" row at the end of the tab covers every agent waiting on Linux. With neither Linux nor any computer, the tab is a single "Use Claude Code, Codex and others here" row that opens the Agents screen.
- **Not offered** in Compare, Run with, and the places listed in phase 7.
- **Where it shows.** The card is in a chat's model sheet and in the home composer's. A temporary chat shows it disabled, with the reason above it.
- **Freshness.** Opening the sheet calls `ExternalAgents.refreshIfStale` (at most once a minute).
- **What a pick does next** (`agentStep`, run by `AgentPickFlow` in `LocusComposer`), in order:
  1. The first time, the `ExplainSheet`.
  2. The `PlaceSheet` when there are machines and neither the project's link nor an earlier chat says where.
  3. Start.

  Install (from the row or after a pick) runs the existing `InstallSheet`, then goes on with the pick. Needs sign-in and Checking start the chat; the agent chat handles the sign-in.
- **An empty chat converts in place.** `ChatViewModel.pickAgent` → `ExternalAgents.adopt` → `ConversationRepository.adoptForAgent`, under the repository's `writes` mutex:
  - Refused if the chat has a message (`HAS_MESSAGES`), or is temporary (hidden), a helper, imported, or already an agent's (`REFUSED`), or for an unknown agent, a computer that's gone, or a folder that isn't an absolute path.
  - Otherwise it upserts the `external_agent_chats` row and sets `agentType = external-agent` and `hidden`.
  - The chat's frozen prompt and model stay unsent, and its tool list never changes.
  - The gate (`ChatGateViewModel`) sees the new `agentType` and shows the agent chat. The box's text becomes the agent chat's draft through `ChatDrafts`.
  - Send waits while `adopting`.
- **A send racing the conversion.** `append` and `appendUserMessage` go through `appendLocus`, which checks `agentType` under the same mutex. Either the message lands first and the conversion returns `HAS_MESSAGES`, or it lands after and nothing is stored in Locus's thread. A chat whose run is going counts as having messages.
- **Back to Locus.** "Use Locus instead" (`ExternalChatViewModel.unadopt` → `ExternalAgents.unadopt` → `ConversationRepository.unadoptAgent`) is allowed only while:
  - the chat was adopted (a Locus `systemPrompt` is there);
  - the transcript has no user item (`ExternalTranscript.unwritten`; a transcript that can't be decoded counts as written);
  - the session has nothing queued or working.

  It stops the agent, deletes the row and clears `agentType` and `hidden`. The gate then shows Locus's chat again, keyed on a new agent turn if the user picks again.
- **A chat with history.** It stays as it is. A new agent chat opens in the same project (and on the same computer when one was picked), with the box's text as its draft, and the old box empties. The handoff digest is phase 5.
- **Settings → Models.** A "Coding agents" row under the providers says they're picked per chat, in the model sheet, and opens the Agents screen. They are never a default model.
- **Home.** `Draft.agentId`: the bar shows the agent's pill instead of the model's. Send calls `ExternalAgents.startWith`: a new agent chat in the picked place (the phone's whole workspace, or a machine's folder), whose first message is the text, with pictures as pictures and other files as links. On a machine with files attached, the chat opens first and uploads them itself, so a slow connection doesn't hold home and a file that can't go is said in the chat. Turning Temporary on clears the agent.

### Slash commands

`AgentShortcuts` (`AgentSlash.kt`):

- **Built-in words:** `/claude`, `/codex`, `/agy` and `/antigravity`, `/kiro`, `/copilot`, `/opencode`.
- **Custom agents** answer to their name's slug ("My Agent!" → `/my-agent`). It is dropped when it collides with a built-in agent's word, `/acp`, a Locus command or alias, `/btw`, a saved prompt's name (as typed or as a slug), or an earlier custom agent's word.
- **What the box matches:**
  - `/co` lists the agents whose word starts with it, after Locus's own commands. A bare `/` offers `/acp`.
  - `/codex fix the build` picks Codex and keeps "fix the build" as the draft.
  - `/acp cl…` matches words and names.
  - A pick does exactly what the same pick in the sheet does. `/acp` opens the sheet with the card first.
- **In an agent's chat:**
  - `/acp` lists the other agents under "Switch to", and their words do the same.
  - The agent's own commands win: a word it has is not Locus's, and `/acp` means nothing to Locus when the agent has it.
  - `/context` (Locus's, after the agent's matching commands) acts at once: it opens the usage sheet with what the agent last reported (context used and window, cost, plan) and a line that a split by part isn't available, since Locus doesn't build an agent's requests; before the agent has reported anything, a sheet that says so. An agent with its own `context` command keeps the word.
  - Switching opens a new agent chat in the same project (on the same computer when this one runs over SSH), with the rest of the line as its draft.

### Tests

- `AgentAdoptionTest` (core/data): conversion and its guards, a send racing the conversion both ways, unadopt rules, and the unreadable transcript. With the `appendLocus` guard removed, the two send-race tests fail.
- `AgentPickerTest`: the tab (shown, which tab opens, grouping and order), search, `/acp` first, the nowhere state, `agentAccess`, Install, `agentStep`, and `agentPickerData`.
- `AgentSlashTest`: words, slugs, collisions, and every match form, including in an agent chat.
- `AgentPickFlowTest`: conversion from `ChatViewModel`, a chat with history, a temporary chat, and home's agent pick and start.
- `AgentPickerScreenshots`: the card in each state, linked, Linux missing, nowhere, temporary, the home pill, the `/` lists in a Locus chat, `/acp` in an agent chat, the adopted chat's "Use Locus instead", and the sheet that asks where (`PlaceSheet`).

## 5. Phase 4: one frame (built 2026-12-16)

The agent chat drifted from the normal chat because it had its own copy of every piece around the transcript; an audit found 15 bugs the normal chat doesn't have. Both screens now draw the same frame (`ChatFrame.kt`, feature/chat), and the agent's own parts plug into its slots.

- **Shared:** `ChatFrame` (scaffold and the one snackbar host), `ChatHeader` (title, a status line that wraps, meters that move under the title at a large font, actions, a slot under it for chats waiting), `ChatDockFrame` (above the keyboard, jump to latest, the cards capped to 45% of the keyboard-free height, 60% while a question waits), `ChatTranscriptList` (stable keys and content types, a row renderer slot), `SearchFocusEffect` and `FlashEffect` (opening at a search result), `rememberChatLockButton`, `rememberWaitingChats`, `DraftKeeper` (the draft written 500 ms after the last keystroke and on leaving), `saveChatExport`, and `ShareChatButton` with the replier's name. The follower (`rememberTranscriptFollower`) and the Markdown renderers were already shared.
- **The agent's slots:** permission cards, the phase banners (starting, sign-in, install, a problem), the unsent message's banner, the steps card with narration, tool rows, diffs and terminals, the composer's mode, model and thought pills and the agent's `/` commands, and the sessions and usage sheets.
- **Streaming:** the session's state is cut for the screen (`ExternalStream.kt`, `ExternalScreenFlows`, which the view model serves): `forScreen()` (the reply and the thought being written blanked, running tool calls without their growing output and input, the terminals' output left out) changes only when a row is added or a step's status changes, and `streamingText`, `liveSteps` (the live thought, running tool calls) and `terminals` are read through lambdas by the live reply, the thought, the tool row and the terminal blocks alone, so a chunk recomposes those, not the screen or the list's rows. `AgentChatFrameTest` drives the real screen on those flows and counts each row's and live part's redraws. Local files in a reply are found once it's done, so the streamed text only ever grows and the Markdown parse stays incremental.
- **Messages:** a reply starts a new message when the agent's `messageId` changes or after a turn ends or a step comes between (`ExternalTranscript.ended`). Two chunks with no id and nothing between them still join: ACP gives nothing else to tell them apart.
- **Narration** keeps every character and renders as Markdown: notes (280 characters or fewer, one paragraph, no block Markdown) in the steps card in the quiet reasoning style, longer narration as a reply. Tool titles show two lines with their `code` as code and open to show the rest; paths are cut in the middle; a permission's title shows whole.
- **A message that didn't go** (the agent didn't start, Stop while it started, it went offline) stays in the transcript marked Not sent, with a banner: Send sends it again (with any later message after it), Discard drops it and adds the text to the box after what's there. `ExternalUnsent` keeps every bubble's key, the user's words apart from what goes on the wire, and Locus's note (sent once, never doubled); the flag is saved on the bubble (`ExternalItem.User.notSent`), so a restart still shows it, though the files that went with it aren't kept and Send resends the words. Sends go in order (`SendGate`): a second Send while the first's files upload waits for it and goes second. While the agent works a message still goes: it waits in the queue and goes when the turn ends, or joins the turn with Send now where the agent takes steering ([Queued messages](external-agents.md#queued-messages), 2026-12-17). The pending bubble is the normal chat's own `QueuedBubble`, shared by both chats.
- **Links:** a file link in a reply (`src/Foo.kt:12`, `./a.md#L3`, `/workspace/…`, `file://`) resolves against the session's folder (percent-escapes decoded) and opens in Locus's viewer; over SSH `~/…` stays the computer's home; one on a computer, or outside the workspace, says so instead of doing nothing (`AgentLink.kt`). Web links go through the normal chat's link guard, with the hosts the user named as theirs and replies after the agent ran a command or fetched a page counted as outside content.
- **Report and Hide** (docs/design/report-reply.md) reach an agent's replies through the same `ArchivedReplyText` menu: the route wraps the screen in `ReplyReportHost`, and each reply passes a `ReplyRef` with the agent's model (`externalModel`) and the user message it answered.
- **Shared look fixes found in this phase:** the floating surface (both composers) draws its shadow (`dropShadow`) instead of casting an elevation shadow, which is lit from the window's top and so fell well below a composer at the bottom of a tall window, reading as a second card. A reply's table wider than the reply scrolls in `ChatTable` (both chats): its columns are sized so the edge cuts through a column and that edge fades (`horizontalScrollEdges`, core/designsystem, also on code cards), so a cut table doesn't read as a narrower one.
- **Header:** the agent's name is never cut; the project's chip takes what's left and shortens first (in a project, where the chat runs is left to the chip and the empty chat), and where it runs shows after the name when there's no project, and at a large font the agent's line moves under the bar where it wraps. The chat's title while the agent starts, the project's chip, the lock, Share (Markdown, HTML, PDF, as a Locus chat, thoughts left out; during a turn the reply so far goes too) and the menu; one spinner while the chat opens (the gate's), and a new chat offers the agent's `/` commands as starters. A search result opens at its message and the Voice shortcut opens voice mode (`ChatGate` passes both; [voice mode in agent chats](voice-mode.md#coding-agent-chats-787)).
- **Attachments:** any file, from the normal chat's + sheet (Photos, Camera, Files), in its chips (`AgentAttachments.kt`, core/data). Each goes the way the agent's `promptCapabilities` allow (ACP, "Content"): a picture as an `image` block when it says `image`, a recording as `audio` when it says `audio`; anything else is copied into the session's folder, `attachments/<date>/` (a taken name gets ` (2)`), and sent as a `resource_link` with its path, name, type and size, which every agent must take, so it reads the file with its own tools. On the phone the copy lands in the workspace; over SSH it's uploaded by SFTP and the bubble's chip opens Locus's own copy. When the computer refuses the upload, a text file of at most 64 KB goes inline as a `resource` if the agent says `embeddedContext`; anything else stays back. Copies are written as every workspace write is (`Workspace.write`, no link followed, a name taken by a dangling link skipped), and on the phone the bubble's chip opens the copy in the session's folder (Locus's inbox copy is then removed). A credential's name (`.env`, `*.pem`, `id_ed25519`, as the remote sync's rules) is refused before the file is read, and a file the provider says is over 25 MB before it's opened; the copy stops at 25 MB whatever it said (`ImportLimit`). The vault's values are looked for once, when the file is attached, and only as written: a shortened, encoded or compressed value isn't caught, so this is a guard, not a guarantee. Every refusal is a note in the dock naming the files and why, until closed.
- **Left for later:** the composer is still `ExternalComposer`, built from `LocusComposer`'s pieces (`ComposerBar`, the mention and slash lists, the attachments row). Moving it into `LocusComposer` as an agent variant means teaching that composer the agent's config options, modes and `/` commands as its pills and list, a change to the normal chat's composer that deserves its own pass with its tests. Search hits in agent chats don't carry a message id yet, so the focus path is wired but not reached from search.

### Files in a reply (2026-12-17)

A reply that handed over or named several files used to show a full card per file (a large icon tile, the name, the size and a two-line path, then Open / Share / Save and a ⋮), so an Antigravity reply with six files filled more than a screen and pushed the reply itself away. Both chats now show a reply's files as one block (`ChatFilesGroup`, `ChatFileRow`, `ChatFiles.kt`, feature/chat), the pattern comparable apps use for a turn's files: VS Code's Copilot chat lists a turn's changed files with a count and opens a file from its row ([Review agent changes](https://code.visualstudio.com/docs/copilot/chat/review-code-edits)); Slack keeps a multi-file message as one message with its actions ("Download N files") in an overflow ([Add files to Slack](https://slack.com/help/articles/201330736-Add-files-to-Slack)); Locus's own changes card already folds a long list behind its header.

- **One block per reply:** a header with the count ("6 files", and "· 3 changed" when the agent changed some), then a row per file with hairlines between. In the normal chat a turn's send_file cards group into one row of the transcript (`TranscriptRow.Files`); in the agent chat a reply's sent files come first, then the files its text names, and a tool call's files are one block under its row.
- **The row:** the file type's icon (a picture's thumbnail), the name on one line cut in the middle so the extension shows, and one quiet line: "Changed" (the agent changed it in this turn: its workspace path is on the turn's changes), the size, and the last two folders ("…/data/backup") or the agent's note. Never the whole path. A tap opens the file (Locus's viewer first, as before); the ⋮ or a long press holds Open with another app, Share, Save to device, Show/Hide preview for a page, and Copy path (the path as the agent named it). At a large font the name and its line wrap to two lines.
- **Long lists:** more than four files show the first three and "Show all N files" (four show whole: a "Show all" row in place of the fourth saves nothing). Whether it's open is saved with the row's key, so it survives scrolling away and rotation.
- **Once each, in order:** the same key twice, the same file on the phone reached two ways, or a file the agent sent and also linked (same name and size) shows once, as it first came.
- **A lone file** is one row, not a card: a lone picture also shows large above its row (a tap opens it), a lone page (`.html`, `.svg`) its live preview below; in a longer list a page's preview is in its row's menu.
- **States:** not in the workspace any more, not found, on the SSH machine (named, not fetched), still being looked up: the row says so, its icon fades, and a tap opens the menu, where Copy path is.
- **TalkBack:** one stop per row, read as "name, size, in folder, changed"; a double tap opens, and the menu's actions are the row's custom actions. The header is a heading; "Show all" is a button.
- **The changes card** (2026-12-17) uses the same row (`FileListRow`), fold and "Show all" for the files a turn changed: a tag, the +/− counts and the short folder on the quiet line, the diff on a tap, Open file, Undo and Copy path in the menu ([change tracking](change-tracking.md), "The changes card").

## 6. Later phases (planned)

2. **Picker section and conversion** (built, section 4). A "Coding agents" card in the model sheet (after favourites and recent, before providers) with each agent's status (Ready, Needs sign-in, Not installed, Set up Linux, Runs over SSH, Checking…) and where it runs; disabled in temporary chats. Picking one in an empty Locus chat converts it in place (`ExternalAgents.adopt` under the repository's write lock: no messages, not a helper, temporary or imported chat; sets `agentType`, `hidden`), and undoes while the agent has no user message. The home composer gets `Draft.agentId`. Project defaults, Settings → Models, helper and reviewer, backups, onboarding, scheduled tasks, workflows, Telegram, process-text, compare, plan runs, voice, sub-agents and side questions don't offer agents (they serve Locus's own loop or unattended runs, or a default with a silent fallback).
3. **Slash commands** (built, section 4): `/claude`, `/codex`, `/agy`, `/kiro`, `/copilot`, `/opencode`, custom agents by slug, and `/acp`; the agent's own commands win on collisions inside its chat.
4. **One composer and header** (the frame built, section 5; the composer still to move): the agent chat uses `LocusComposer` in an agent variant (the ACP model and thought level as the model and effort pills; plan, tools, budget, compare, voice and aside hidden) and the normal top bar.
5. **Handoff:** picking an agent in a chat with history starts a new agent chat with a local digest of the chat's text (scrubbed of secrets, previewed and editable) as an `ExternalItem.Handoff`; the reverse attaches the agent transcript's digest to a new Locus chat as outside content. The source chat is never edited.
6. **Agents screen, setup only:** its chats list and home's top-bar button go; entry points from the picker, Settings and projects; "Start a chat" after install or sign-in.
7. **Leftovers:** hiding Locus-only actions in agent chats (open); Needs you entries for agent permission questions: **built 2026-12-16** ([needs you](needs-you.md), "One list"): an agent chat's permission requests, plan approval, questions and sign-in wait in Needs you, the waiting banner (also above the agent chat's dock and app-wide) and their own notifications, and Telegram offers its permissions.

## 7. Risks

- **`hidden` means three things** (helper, temporary, agent): kept apart by `Conversation.temporary` and `external`; `temporaryChats` already skips agent chats, so they're never deleted as temporary.
- **Prompt cache:** nothing in phases 1 to 3 changes what any chat sends. A converted chat's prompt and tool list are kept unsent, and a chat goes back to Locus only while it has no messages: agent chats stay out of recent chats and chat_history, and Locus's tool list and prompts are untouched.
- **JSON1 and the discriminator:** covered by tests on a real SQLite and on the encoder. A transcript from a newer version that fails to decode searches as empty text; the empty-chat query reads the raw JSON and still works.
- **Downgrade:** an older build reads the same rows (no schema change); its lists just don't show agent chats.

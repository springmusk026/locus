# Coding agents in the normal chat

Status: designed 2026-12-08; phase 1 (listed chats and routing) built 2026-12-08, not yet tried on a phone. Phases 2 to 7 are planned. Builds on [external agents](external-agents.md) and the chat parity work (#477). Code for phase 1: `OBSERVE_LISTED` (`core/database/.../Daos.kt`), `EXTERNAL_EMPTY_IDS` and `EXTERNAL_SEARCH_TEXT` (`ExternalAgentChats.kt`), `ConversationRepository.listed`, `listedEmptyIds`, `agentOfChat` and `searchListed`, `ExternalAgents.activity`, `ChatGate.kt` (feature/chat), `ChatShortcutPlan`, and the guard in `AgentRunner`.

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
- **Search:** `searchListed` runs the normal search (titles and Locus's full-text index) over `listed`, then adds agent chats whose transcript has every word: SQL narrows to transcripts containing the longest word (`instr(lower(transcript), …)`), then the user's and the agent's text is decoded and matched the way titles are (word prefixes, quoted phrases), so JSON keys don't match. These hits have no snippet (v1). Words shorter than two letters search titles only, as for Locus's chats. SQLite's `lower()` folds ASCII only, so a non-ASCII word in another case can be missed by the first cut.
- **Agent per chat:** `agentOfChat` (chat id to agent id) from `external_agent_chats`, for the logo and name.

**Defence in depth:** `AgentRunner` refuses an agent chat. `send`, `sendCompare`, `sendWorkflow` and `sendFromApp` store no message and start nothing in one, and `run` returns before building a request, so resume, regenerate and recovery can't either. An agent chat's messages go to the agent through `ExternalAgents` only.

## 3. Phase 1: listed chats and routing (built)

- **Home** rows come from `listed` minus `listedEmptyIds` (a chat with an agent working stays). An agent chat shows the agent's logo (`AgentLogo`, the registry mark, or the terminal icon for a custom agent) where a Locus chat shows its provider badge, and the agent's name where the provider's name goes ("2 hours ago · Codex"). Working and asking come from `ExternalAgents.activity` (each open session's state, plus `ExternalRuns.active`): a running turn shows Working and can be the featured card; a permission question, or a sign-in a waiting message needs, shows as waiting for the user. Pin, rename and lock act on the conversation row as for any chat. Delete goes through `ExternalAgents.delete`, which stops the agent first, then deletes the rows (the transcript cascades); the draft and lock entries go too.
- **Search** (All chats) uses `searchListed`. Transcript hits show the title, time and agent.
- **Project pages** list their agent chats with Locus's ("3 hours ago · Claude"), and project counts on home and in Projects include them.
- **Launcher shortcuts** come from `listed`: an agent chat can be a pinned or recent shortcut, opening `ChatRoute`. It isn't a Direct Share target (`ChatShortcut.shareable`): a share lands in Locus's composer as a draft, which an agent chat doesn't take, and `shareTarget` refuses an id that isn't a shareable target.
- **One route:** `ChatRoute(id)` renders `UnifiedChatRoute`, which reads the conversation before any chat view model exists: loading (the design system's spinner after 300 ms), "This chat is gone" with Back when no such chat exists (a stale shortcut or link), the agent's chat when `external`, else Locus's chat. A chat deleted while open keeps its screen, which says so itself. `ExternalChatRoute` stays `@Serializable` for saved back stacks and renders the same gate. Both sit inside `ChatLockGate`, so a locked agent chat asks to unlock like any other (before, agent chats had no lock gate). The Agents screen and "earlier sessions" open chats through `ChatRoute`.
- **Unchanged on purpose:** the model-facing readers in the table above, the Agents screen (its own recent list stays until phase 6), the agent chat screen itself.

Tests: `ListedChatsSqlTest` (the three queries on a real SQLite), `AgentChatsListedTest` (listed, empty, search; all/allOnce/search/recent chats/chat_history never see agent chats; the runner refuses one; activity), `AgentChatsHomeTest` (home rows, search, pin and rename, delete through ExternalAgents, project page, the gate's decision), `ChatShortcutPlanTest`, and the `home-agent-chats` and `home-search-agents` screenshots.

## 4. Later phases (planned)

2. **Picker section and conversion.** A "Coding agents" card in the model sheet (after favourites and recent, before providers) with each agent's status (Ready, Needs sign-in, Not installed, Set up Linux, Runs over SSH, Checking…) and where it runs; disabled in temporary chats. Picking one in an empty Locus chat converts it in place (`ExternalAgents.adopt` under the repository's write lock: no messages, not a helper, temporary or imported chat; sets `agentType`, `hidden`), and undoes while the agent has no user message. The home composer gets `Draft.agentId`. Project defaults, Settings → Models, helper and reviewer, backups, onboarding, scheduled tasks, workflows, Telegram, process-text, compare, plan runs, voice, sub-agents and side questions don't offer agents (they serve Locus's own loop or unattended runs, or a default with a silent fallback).
3. **Slash commands:** `/claude`, `/codex`, `/agy`, `/kiro`, `/copilot`, `/opencode`, custom agents by slug, and `/acp`; the agent's own commands win on collisions inside its chat.
4. **One composer and header:** the agent chat uses `LocusComposer` in an agent variant (the ACP model and thought level as the model and effort pills; plan, tools, budget, compare, voice and aside hidden) and the normal top bar.
5. **Handoff:** picking an agent in a chat with history starts a new agent chat with a local digest of the chat's text (scrubbed of secrets, previewed and editable) as an `ExternalItem.Handoff`; the reverse attaches the agent transcript's digest to a new Locus chat as outside content. The source chat is never edited.
6. **Agents screen, setup only:** its chats list and home's top-bar button go; entry points from the picker, Settings and projects; "Start a chat" after install or sign-in.
7. **Leftovers:** the Settings → Models note, hiding Locus-only actions in agent chats, Needs you entries for agent permission questions.

## 5. Risks

- **`hidden` means three things** (helper, temporary, agent): kept apart by `Conversation.temporary` and `external`; `temporaryChats` already skips agent chats, so they're never deleted as temporary.
- **Prompt cache:** nothing in phase 1 changes what any chat sends: agent chats stay out of recent chats and chat_history, and Locus's tool list and prompts are untouched.
- **JSON1 and the discriminator:** covered by tests on a real SQLite and on the encoder. A transcript from a newer version that fails to decode searches as empty text; the empty-chat query reads the raw JSON and still works.
- **Downgrade:** an older build reads the same rows (no schema change); its lists just don't show agent chats.

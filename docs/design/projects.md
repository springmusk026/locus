# Projects: chats with scoped context

Status: designed 2026-11-01; built in the PRs that follow this document. Roadmap: "Projects with scoped context" (P0) under "Recommended next (Nov 2026)", which also covers the older "Workspace AGENTS.md" and part of "Named personas". Research: [product C1](../research/product-platform-2026.md#c-competitor-features).

A project groups chats that share:

- a workspace folder,
- instructions (an AGENTS.md-style file),
- a memory scope,
- a default model and helper model,
- access permissions.

Projects don't replace the global settings. A chat outside any project behaves exactly as before.

## What other apps do (checked 2026-11-01)

| | Claude Projects | ChatGPT Projects | Manus Projects |
|---|---|---|---|
| Holds | Chats, knowledge files, project instructions used in every chat ([1]) | Chats, files, project instructions ([4]) | A "master instruction", knowledge files, skills, recommended connectors, tasks ([6], [7]) |
| Instructions | Per project. The model can't see the project's name or description ([2]) | Override global custom instructions, which aren't used in project chats ([4]) | Edits apply to existing tasks on their next message; file edits only to new tasks ([6], [8]) |
| Memory | The project's own memory plus account memory from chats outside projects; never another project's. A per-project "Use account memory" switch isolates it. Memory can be turned off for a chat only before its first message ([3]) | Default: the project's chats and files plus global memory. "Project-only" sees only the project. Shared projects are always project-only ([4], [5]) | Only the instructions and files; tasks don't draw on earlier tasks ([7]) |
| Cross-chat context | Chats don't see each other unless the content is added to the project's knowledge ([2]) | Project-only chats can reference other chats in the project ([5]) | None |
| Moving chats | "Add to project" moves a chat in, between projects or out; the effect on the chat's context isn't documented ([2]) | "Move to project"; reportedly picks up the project's instructions and files (unverified, search snippet only) | Tasks can be moved in, like into a folder ([6]) |
| Model per project | Not documented | Not documented | Not documented |
| Tools and connectors | Not documented | Not documented | Connectors are recommended per project; each member connects their own ([7]) |
| Execution | Cloud | Cloud | One sandbox VM per task, not per project ([9]) |

Sources:

- [1] https://support.claude.com/en/articles/9517075-what-are-projects
- [2] https://support.claude.com/en/articles/9519177
- [3] https://support.claude.com/en/articles/11817273
- [4] https://help.openai.com/en/articles/10169521-projects-in-chatgpt. help.openai.com refused automated fetches, so this was read through search-engine snippets of the article only (medium confidence).
- [5] https://openai.com/academy/projects (snippet). Whether the memory mode can be changed after creation is disputed. OpenAI's older guidance says no; one third-party guide from August 2026 says yes (unverified).
- [6] https://manus.im/docs/features/projects
- [7] https://manus.im/features/projects
- [8] https://manus.im/en/blog/manus-projects
- [9] https://manus.im/blog/manus-sandbox

What Locus takes from this:

1. **A project is instructions, files and a memory scope.** All three products agree on that core. Claude's and ChatGPT's two memory modes become Locus's two scopes.
2. **Settings are fixed when a chat starts.** Manus already keeps a task's file context as it was. Locus goes further: its system prompt is frozen per chat for prompt caching, so instruction edits apply to new chats only, and the UI says so. Manus applies instruction edits on the next message instead, which would break Locus's cached prefix.
3. **Moving a chat must not rewrite its prompt.** Neither Claude nor ChatGPT documents what a move does to a chat's context. Locus makes it explicit (see "Moving chats").
4. **Per-project model and permissions are Locus's own.** None of the three documents a per-project model. Manus's per-project connectors are the closest precedent. Locus has per-chat models and a policy system, so a project sets defaults and narrows permissions.

## Rules this design keeps

- **The prompt prefix never changes mid-chat.** `ConversationRepository.create` freezes the system prompt. The project block (instructions, the memory index for the chat's scope, the connector catalogue filtered to the project) is frozen with it. The chat also stores a frozen copy of its memory scope (`conversations.projectMemory`) next to `projectId`, the same way `mcpFirst` is stored.
- **The tool list is fixed per chat.** Projects add no tools and remove none. Connectors outside a project's allow-list, tool policies and folder rooting are all enforced at run time, the way `ChatPolicy` already refuses calls.
- **Local-first; secrets never reach the model.** A project stores names and folders only. Connectors still read their credentials from the vault at call time.
- **Taint and egress (#72) still apply.** The project overlay is evaluated before taint. Taint can only raise a decision to Ask, so a project can't switch it off. Writes to project memory are memory writes: in a tainted run they ask, like `memory_save` does today.

## Data

### Room v15

`projects` table (`ProjectEntity`):

| Column | Type | Notes |
|---|---|---|
| `id` | TEXT PK | UUID |
| `name` | TEXT | Shown in the UI; never sent to the model (as in Claude, [2]) |
| `folder` | TEXT | Workspace-relative folder, e.g. `projects/garden-app`. Fixed at creation |
| `providerId`, `model` | TEXT? | Default model for new chats in the project; null = the global default |
| `helperProviderId`, `helperModel` | TEXT? | Helper model for the project's chats; null = the global helper |
| `memoryScope` | TEXT | `PROJECT_AND_GLOBAL` (default) or `PROJECT_ONLY` |
| `createdAt`, `updatedAt` | INTEGER | |

`conversations` gets two columns:

- `projectId TEXT DEFAULT NULL`, not indexed: adding an index makes Room rebuild `conversations`, and dropping that table would cascade into `messages`; a project has few chats, so filtering in memory is fine. It's a plain column with no foreign key. Deleting a project moves its chats out of it (their frozen prompts stay as they are) rather than cascading.
- `projectMemory TEXT DEFAULT NULL`: the memory scope frozen at creation.

Instructions and memory aren't stored in Room. They're files in agent-home, next to the persona files they resemble:

```
agent-home/projects/<id>/AGENTS.md        the project's instructions
agent-home/projects/<id>/memory/          MEMORY.md index + <topic>.md, same layout as global memory
```

They sit outside the workspace on purpose. Like IDENTITY.md and the global AGENTS.md, the agent can't change its own instructions, and Linux can't name the files (docs/design/linux-isolation.md). A coding agent gets them only where the user turned that on for it in this project ([external agents](external-agents.md#what-an-agent-is-told)).

The migration is an AutoMigration 14 → 15 (v14 is task receipts, #83). `ProjectsMigrationTest` runs it on a database built from the exported v14 schema and compares the result with a fresh v15 database.

### Workspace folder

The project's folder is a subfolder of the workspace, `projects/<slug>` by default. In a project chat, every workspace path resolves inside that folder:

- **File tools.** `Workspace` resolves paths against the current call's root, which `AgentLoop` sets from the chat's `ChatScope` through a coroutine context element. `..` and symlinks that leave the project folder are refused, exactly as leaving the workspace was before. Browser downloads, `send_file`, the SSH and SFTP tools, site deploys and saved long output (`.locus/out/`) all go through the same `Workspace`, so they're rooted too.
- **Linux.** For a project chat, proot binds the project folder (not the whole workspace) at `/workspace`. The shell and the file tools then see the same paths. Services keep the binding they started with, and belong to the project: its chats see only its services, and another project's service of the same name is a different one ([Linux health](linux-health.md#services-and-restarts)).
- **Attachments.** A file or photo the user attaches in a project chat is copied into `inbox/` inside the project's folder (`WorkspaceRepository.importAttachment` with the chat's `ChatScopeSpec`), and its `workspacePath`, the path the model is told in "[Attached file: …]", is relative to that folder, so read_file, ls and `/workspace` in Linux all find it. Before this, attachments always went to the workspace's own `inbox/` and the model was told `inbox/<name>`, which a project chat can't reach. Every project folder is a plain workspace subfolder (`ProjectPolicy.cleanFolder`), so every project can take attachments; a folder that fails that check (never one made in Locus) makes the import fail like any unreadable file, and nothing is attached. A chat can only move into or out of a project before its first message; files waiting in its composer then are re-placed (`WorkspaceRepository.attachmentFor`): one already inside the new root only gets its path renamed relative to it, one outside is copied into the project's `inbox/`. The home composer always starts chats outside projects, so its attachments stay in the workspace's `inbox/`. Chats outside projects behave as before. What the UI uses doesn't change: thumbnails and the full-screen view read the absolute `path`, and Recent files lists the copy by its workspace path (`projects/<slug>/inbox/…`), within its four folder levels.

**The global workspace isn't reachable from a project chat.** Reasons:

1. **Scoping is the point of a project.** A project chat should see the project, like a Claude or ChatGPT project sees its own files. If everything stayed reachable, the folder would only be a starting directory.
2. **Paths must match between the file tools and Linux.** If the file tools allowed `../other`, the shell would need the whole workspace mounted. Then `/workspace/x` in the shell and `x` in `read_file` would name different files.
3. **Leaks between projects.** Instructions or untrusted content read in one project can't make the agent read or change another project's files.

To bring outside files in, the user copies them into the project folder from the Workspace screen or the Files app, or shares them to Locus. Chats outside projects still see the whole workspace, project folders included.

This is a scoping feature. It isn't a security boundary against code the agent runs. Linux is one trust zone (linux-isolation.md, "What is still shared"): the root filesystem and `/tmp` are shared between projects, and a program could leave files there for another project's shell.

### Memory scope

- **Project and global** (default). The prompt carries the project's memory index and then the global one, each held to its share of `PromptBudget.memory`. `memory_read` and `memory_search` look in the project first, then in global memory. `memory_save` and `memory_forget` change the project's memory only. A fact that belongs everywhere is moved to global memory by the user from Library → Memory.
- **Project only.** Only the project's memory, in the prompt and in the tools, as in ChatGPT's "project-only" mode ([5]). `<recent_chats>` lists only the project's chats.

Reflection after a task writes into the same scope as the chat. `AgentHome.memory(scope)` returns the store for a scope, and every memory tool asks the call's `ChatScope` which store to use.

The scope is frozen per chat (`conversations.projectMemory`). Changing a project's scope applies to new chats only, like instructions.

### Permissions overlay

A project can set:

- tool policies (Allow / Ask / Deny per tool), and
- an allow-list of connectors and MCP servers (null = every connector the user has).

It's an overlay on the global settings. `ProjectPolicy.effective(global, project, widened)` gives the policy for a tool:

1. With no project override, the global policy applies.
2. A project override can only narrow: the stricter of the two wins (Deny > Ask > Allow).
3. A tool the user explicitly widened for the project (a separate "widened" set, only written by an explicit choice in the project's permission screen behind a confirmation) takes the project's value even when it's looser.

Then the chat's own limits (plan mode, Read-only/Workspace mode, tools switched off), `Tool.mustConfirm`, taint and the reviewer apply as before. None of them can be loosened by a project.

The allow-list is enforced at run time on `mcp_list_tools`, `mcp_call` and `connector_call` (`ToolGroup.CONNECTOR_TOOLS`), with a refusal the model can act on. The `<available_connectors>` catalogue in a project chat's prompt lists only allowed connectors, frozen at creation.

**Sealing.** Since #78, tool policies live in the settings DataStore under an HMAC seal (`PolicySeal`, Keystore key). Project policies are stored there too, as `AppSettings.projectPolicies`, not in Room. Room is plaintext, and anything that could write `locus.db` could otherwise grant itself Allow in a project. With the policies in the sealed store:

- the seal covers `projectPolicies`. It's added to the sealed payload only when it isn't empty, so seals made before this change still match;
- a broken seal falls back to `PolicySeal.restricted`, which now also drops every project Allow override and every widening;
- a restore seals the restored settings with this phone's key, as before.

## Prompt

A project chat's system prompt adds one block before the user's custom instructions, frozen at creation:

```
<project>
This chat belongs to one of the user's projects. Your workspace is the project's folder: all file
paths, and /workspace in Linux, are inside it; files outside it are out of reach.
Memory: <project memory only | the project's memory first, then the user's general memory>.
<project_instructions file="AGENTS.md">
…
</project_instructions>
<repository_instructions file="AGENTS.md">
<untrusted_web_content>
… the folder's own AGENTS.md or CLAUDE.md …
</untrusted_web_content>
(Text above is the AGENTS.md file at the root of the project's folder. It came with the repository …)
</repository_instructions>
</project>
```

The project's name isn't sent. `PromptBudget` gets a `project` share. Instructions over budget are cut with a note, like persona files.

### The repository's AGENTS.md

Status: unreleased (#455). Code: `home/RepoInstructions.kt`, `ProjectPrompt.repoInstructions` and `appendProject` (`home/AgentHome.kt`), `ProjectRepository.promptFor`. Tests: `RepoInstructionsTest`.

`project_info` named a repository's AGENTS.md or CLAUDE.md and the prompt told the agent to follow it, but nothing loaded it: the agent had to think of reading it. Codex and Claude Code load these files into every session. A project chat now does the same when it starts:

- **Which file.** `AGENTS.md` at the root of the project's folder, or else `CLAUDE.md`; a blank, binary or unreadable one is skipped. Only the root: per-folder files (Codex's nested AGENTS.md) are left to the agent, which `project_info` still points at.
- **Frozen.** It's read once, in `ProjectRepository.promptFor`, when the chat is created (or moved into the project before its first message), and stored in the prompt like everything else. Editing the file changes new chats only; existing chats keep the prompt they started with, byte for byte.
- **Size.** At most 12,000 characters are read (`RepoInstructions.MAX_CHARS`, about 12 KB, never more than 48 KB from disk), then fitted to the model's `instructions` budget (2,000 tokens, 500 on a small on-device window). When anything is cut, a line after the block says so and tells the agent to read the rest with `read_file`.
- **Reading safely.** The file is resolved through `Workspace.resolve` in the project's scope, so a link out of the project's folder is refused, and the file is read, never written.
- **Marked as the repository's text.** Unlike the project's own instructions (`agent-home/projects/<id>/AGENTS.md`, outside the workspace, edited only by the user in the app), this file came with the repository and may be someone else's: a cloned project's AGENTS.md is written by its authors. It goes inside `<untrusted_web_content>` through `UntrustedContent.wrap`, which removes hidden characters and control characters (and says how many) and defuses a closing tag in the file. Locus's note after it says what it may steer (building, testing, layout and style) and what it can't: it doesn't override the user, the project instructions before it or the rules, and it never makes sending data, opening sites, installing from unknown sources or saving memory all right. It comes after the project instructions, so the user's own words come first.
- **Not a taint source.** The chat isn't tainted by the block alone, for the reasons the flagged memory index isn't ([taint](taint.md#memory-notes-from-outside-content)): it would make every chat in such a project ask before every outward step, and the text is marked in the prompt either way. Reading the same file with `read_file` taints the run when Locus knows the file came from outside ([taint](taint.md#files-from-outside)). The marking is what keeps it in its place; taint, the disclosure rule and approvals apply as before to whatever the agent does next.
- **No setting.** The file sits in the user's own project folder, and the agent read it anyway when it followed `project_info`; loading it only saves that step. The project editor says new chats read it, under the instructions field. To keep it out, rename or remove the file.

## UI

- **Home.** A Projects shelf under the launcher row (see "On home" below), and "All" to the Projects screen. With no projects yet, a single row explains what a project is and starts one. "All chats" gets a project filter (All · each project · No project) when any project exists.

### On home

Status: built 2026-11-06 (`Shelf`, `ShelfCard`, `ShelfAddCard` in core/designsystem; `homeProjects` in `ConversationsViewModel`; tests in `ConversationsViewModelTest`, renders in `HomeScreenshots`), not yet tried on the phone.

The strip of name-only chips said nothing about a project. It is now one row of small cards that scrolls sideways:

- **Order** (`homeProjects`): a project with a chat waiting for an approval first, then one with a chat working, then by last activity, newest first. Last activity is the project's newest chat, or the project itself when that's newer (just made or edited). Up to eight; All lists the rest.
- **Each card**: the name (one line, ellipsised) and one line under it: "12 chats · 2h ago", "No chats yet", or, while something happens in it, the state with its dot as a chat row shows it ("Working" in the live tone, "Needs approval" in the caution tone, which also outlines the card). TalkBack reads a card as one button: "garden-app, project, 12 chats, last active 2 hours ago, a chat is working".
- **New** is a narrow card at the start of the row, so it's in reach past any number of projects (ChatGPT puts "New project" at the head of its sidebar list, [help.openai.com](https://help.openai.com/en/articles/10169521-projects-in-chatgpt)).
- **One row's height** whatever the count, under the launcher, so the active chat card above it never moves. The row runs to the screen edges, so a card scrolls off the screen instead of being cut at the margin, and the third card peeks at 360 dp, which says the row scrolls. At 200% font the cards widen by up to 1.5× and the row grows to fit the larger text.
- **Data**: from the chats home already observes (`ConversationRepository.all`, `emptyIds`) and the runner's states, grouped by project id. No query and no schema change.

Why this shape: Claude, ChatGPT and Perplexity list projects by name (with an icon and colour in ChatGPT and Perplexity) in a sidebar and on a projects page ([Claude](https://support.claude.com/en/articles/9519177-how-can-i-create-and-manage-projects), [Perplexity](https://www.perplexity.ai/help-center/en/articles/10352961-what-are-spaces)); none shows what is going on inside one. Locus's home is about what is happening now, so each card carries the one fact that tells the user where to go. Material 3's uncontained carousel is the pattern for a row of same-size items that flow past the edge ([Compose carousel](https://developer.android.com/develop/ui/compose/components/carousel)); snapping is left out because the cards hold text, and a clickable card merges its content into one TalkBack item ([Compose merging and clearing](https://developer.android.com/develop/ui/compose/accessibility/merging-clearing)).
- **Projects screen.** A list of projects (name, folder, chat count, last activity). Opening one shows its chats and a "New chat" button that starts a chat inside it. A pencil opens the editor.
- **Project editor** (a full screen, built from design-system components):
  - name;
  - folder (pick an existing workspace folder or type a new one; fixed after creation);
  - instructions editor with the note "Changes apply to new chats. Existing chats keep the instructions they started with.";
  - default model and helper model (a provider, or "same as everywhere", plus an optional model id);
  - memory scope (segmented: Project and general / Project only), with the same "new chats" note;
  - permissions: per-tool Ask/Deny overrides (Allow only through the explicit "widen" confirmation) and the connector allow-list;
  - delete, which keeps the chats and files and moves the chats out of the project.
- **Chat header.** A project chip under the title, next to the model chip. Tapping it opens the project.

### Moving chats

A chat's prompt, memory scope and folder are fixed when it starts. Moving a chat with messages into a project would change future system prompts (lose the cache, contradict earlier turns) and its workspace paths, which would break mid-chat. So:

- **A chat with no messages yet** can be moved freely. Its prompt is rebuilt for the new project, which costs nothing because nothing has been cached.
- **A chat with messages** isn't moved. "Continue in a project…" starts a new chat in the chosen project with a draft pointing at the old one ("Continue from our chat “…” (id …)"). The agent reads it with `chat_history_read`. The menu explains why.

Leaving the project editor with edits Save hasn't stored (name, folder, instructions, memory, models) asks "Discard your changes?" first, and says permissions and where commands run were already saved, since those save as they change (#554, `ProjectEditorState.unsaved`).

## Backups

The database (with `projects` and the new columns), the sealed settings (with `projectPolicies`) and agent-home (with `projects/<id>/`) were already in every backup. The workspace, with project folders, stays optional.

- `BackupManifest` gets `contentVersion` (missing = 1; now 2) and a `projects` count for the restore preview.
- Older backups (content 1, database ≤ 14) restore as before: Room migrates them to v15 with no projects.
- An older app reading a new backup ignores the unknown manifest fields and refuses the v15 database with its existing "made by a newer version" message.
- The encryption header's `format` stays 1, because the encryption hasn't changed.

## Tests

- `ProjectsMigrationTest`: 14 → 15 keeps every chat and its data, adds no project, and matches a fresh v15 schema.
- Per-chat freezing: a project chat's prompt carries the instructions as they were at creation. Editing the instructions or the memory scope afterwards changes new chats only.
- Rooting: `Workspace` under a project scope refuses `..`, absolute paths and symlinks out of the folder, and lists only the folder's files. Without a scope it's unchanged.
- Memory scoping: saves land in the project. Project-and-global reads fall back to global; project-only reads don't. One project never sees another's memory.
- Policy overlay: narrowing wins over global Allow; Allow is ignored unless widened; global Deny can only be overridden by an explicit widen; connectors outside the allow-list are refused.
- Seal: project policies are sealed, a changed policy fails the check, `restricted` drops Allow and widenings, and an old seal without projects still matches.
- Backup round-trip: a backup with a project restores its row, instructions, memory and policies; a content-1 manifest still reads.

## Not done (later)

- Project knowledge beyond the folder (Claude's RAG over project files). Local document search on the roadmap would cover it.
- Per-project skills and helper types.
- Named personas as a separate idea. A project's instructions cover most of it.
- Sharing projects. There's no server, by design.

## Rules

A project can also have rules: commands Locus runs after an edit or before the agent finishes, and commands it blocks. They are sealed with the project's permissions, and only the user can change them, in the project's settings. See [rules](rules.md).

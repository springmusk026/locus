# Change tracking with undo

The agent changes files in the workspace, and until now the only record was the tool calls themselves and the workspace trash. You couldn't see at a glance what a turn changed, read the change as a diff, or take it back without digging through Workspace → Trash. This note looks at how other coding agents present per-turn changes and undo, picks what fits a phone, and describes what Locus does.

## What others do

Sources were read on 2026-11-01.

### Claude Code: checkpoints and `/rewind` ([checkpointing](https://code.claude.com/docs/en/checkpointing))

- A checkpoint is taken before each prompt that starts a turn. Only changes made by the file editing tools are tracked.
- File snapshots are kept for the 100 most recent checkpoints of a session, saved with the conversation, and swept about 30 days after the session last saved one (`cleanupPeriodDays`).
- `/rewind` (or Esc twice) lists your prompts. You can restore the code, the conversation, or both, or summarise from or up to a point. Code restore is offered only when that checkpoint has tracked file changes.
- Documented limits: a file changed only by Bash isn't tracked; subagent edits usually aren't captured; manual and concurrent edits aren't either, unless they touch files the session already tracks; a message queued mid-turn gets no checkpoint; links are skipped. Checkpoints don't replace git.

### Cursor: checkpoints and review ([checkpoints](https://cursor.com/docs/agent/chat/checkpoints), [agent overview](https://cursor.com/docs/agent/overview), [review](https://cursor.com/docs/agent/review))

- Checkpoints are made automatically before significant changes and capture the modified files. They're stored locally, apart from git.
- Hover a previous message and choose **Restore Checkpoint** to roll back everything the agent changed after it. Restoring reverts files only; the conversation stays.
- Edits are applied as the agent works, and shown in a diff view where you can reject what you don't want.
- Retention, and whether terminal commands' changes are tracked, aren't documented.

### OpenAI Codex ([slash commands](https://learn.chatgpt.com/docs/developer-commands?surface=cli), [review pane](https://learn.chatgpt.com/docs/code-review?surface=app), [PR #19481](https://github.com/openai/codex/pull/19481), [discussion #9618](https://github.com/openai/codex/discussions/9618))

- In the CLI, `/diff` shows the git working tree, untracked files included. It isn't per turn.
- The CLI's `/undo` used per-turn "ghost commits". It was removed in April 2026 (PR #19481): a maintainer said it "didn't get much use, and its design caused problems for many users". The suggested alternatives are git, or asking Codex to undo.
- The desktop app's review pane has a **Last turn** scope beside Unstaged, Staged, Commit and Branch. It can stage, unstage or revert the whole diff, one file or one hunk, and takes inline comments as feedback. It needs a git repository, and it shows every uncommitted change, without saying which came from Codex.

### Aider ([git integration](https://aider.chat/docs/git.html), [commands.py](https://raw.githubusercontent.com/Aider-AI/aider/main/aider/commands.py))

- Aider commits every edit it makes, after first committing any dirty changes of yours so they stay separate.
- `/diff` shows the changes since your last message. `/undo` undoes the last aider commit.
- The source shows `/undo` refusing when: the last commit isn't aider's from this session, it's a merge, a changed file has uncommitted changes ("Please stash them before undoing"), a file didn't exist in the parent commit, or the commit was pushed.

## What fits a phone

| Idea | Taken? | Why |
| --- | --- | --- |
| Per-turn grouping (Claude Code, Cursor, Codex "Last turn", Aider `/diff`) | Yes | A turn is what you asked for, so it's the natural unit to review and take back. |
| Files only, conversation kept (Cursor) | Yes | Locus's transcript is append-only, because providers bind cached and signed prefixes to it. Rewinding the conversation is what branches are for. |
| Per-file undo (Codex app) and undo all (Cursor, Claude Code) | Yes | A small screen wants one tap per file and one for the turn. |
| Per-hunk accept/reject (Codex app, Cursor) | No | Hunk controls are fiddly on a phone, and an undone hunk leaves a file the agent never wrote or tested. Per file is the honest unit. |
| Git as the store (Aider, Codex) | No | Most workspaces aren't git repositories, and commits in your repo are yours to make (`git_commit` asks first). |
| Refuse when the file changed since (Aider) | Warn instead | Refusing strands you. Locus warns, and moves what's there now to the trash, so nothing is lost either way. |
| Track only the file tools (Claude Code) | Yes | Changes made by `run_command` can't be attributed reliably without snapshotting the whole workspace before every command. |

## What Locus does

### The workspace trash, reused

The trash already keeps a copy every time a tool replaces or deletes something:

- `write_file`, `edit_file` and `multi_edit` copy the old file first (`Workspace.backup`, reason `OVERWRITTEN`);
- `delete_path` and the user's deletes move the path there (`DELETED`);
- `move_path --overwrite` moves the destination there (`MOVED_OVER`);
- `git_restore_file` copies the file first (`OVERWRITTEN`) before git puts it back to its last commit, and reports it like a file tool, so it shows on the card and Undo puts the file back ([coding harness](coding-harness.md#fourth-round-undoing-a-file-and-pull-requests)).

Each entry is a folder in the app's private storage holding the payload and a small JSON record. **Nothing expires**: an entry stays until you restore it or delete it from Workspace → Trash. There is no size or age limit.

Change tracking points at these entries instead of copying anything. A tracked change stores which trash entry holds the "before" version, a hash of the "after" version, and the diff text. One addition: `move_path` of a file now keeps a copy of the file in the trash (`MOVED_AWAY`, shown as "Before a move"), so the move can be undone. Folder moves aren't tracked; a folder can be huge.

### Recording

- **Who a change belongs to.** Every tool call runs with a `ToolCallContext`. It now carries a `ChangeOwner`: the chat, and the turn's id. The turn's id is the first message after the latest message that starts a turn, which is how the chat screen already keys turns. So a regenerated turn, which starts a new branch, has its own changes. A helper gets its parent's owner, so its edits show under the parent's turn.
- **What reports.** The workspace file tools add each path they change (with its trash entry, or none for a new path) to a list, and once the call is done, `WorkspaceTool.execute` hands them to a `ChangeRecorder`. It lives in core/data (`ChangeRepository`). Recording never fails a tool; an error there is dropped.
- **What the agent left.** Since #857 the "after" (whether the path exists, its SHA-256, the edit history's hash) comes from what the tool wrote, not from reading the file when the change is recorded: the file tools write under `FileReads.locked`, but another app doesn't take that lock, so a save in between used to be recorded as the agent's version, and Undo or a rewind then moved it to the trash without a warning. Each report carries a `LeftState` (`FileChange.left`): nothing there (`delete_path`, `move_path`'s source, a sync's delete, a command's delete), or a file with its SHA-256 and, where the tool wrote text, that text. `write_file`, `edit_file` and `multi_edit` (also in connected folders) and the external agent's writes hash the bytes they wrote; `move_path` and `copy_path` hash the kept trash copy or the source, never the destination; a sync from a remote machine hashes the downloaded file it copied in; a shell command's change takes the hash from the scan after it (a plain SHA-256 of the content); `git_restore_file` hashes the file right after git returns, which is as close as Locus can get. Folders, and a tool that can't tell, are still read when recorded. While the file is still as the agent left it, the row, its diff and its history are exactly what reading it gives. Once it isn't, the other version is never shown as the agent's: the diff is of the text the tool wrote, or there is none; the next Undo check, rewind and edit see it as changed since. "Created and removed within the turn" also goes by what the agent left, so a file another app made again isn't taken for the agent's. Two exceptions read the file as before: a record that arrives after a later edit of the same turn already recorded what's on disk now (a helper released the file's lock before recording, another run edited it and recorded first), so that version is the agents' own; and a deleted file whose path a folder now takes (a command's `rm cfg; mkdir cfg`, or a sync that pulled files into a folder of that name), which the after-scan and the sync see only as a delete. Nothing new is stored. Tests: `OtherEditorTest`, and the #857 cases in `RewindFilesTest` and `ChangeHistoryTest`.
- **One row per file per turn.** Room table `file_changes` (database v12). A second edit to the same file in the same turn updates the row: the "before" stays the trash copy from before the first edit, and the diff is recomputed from it to the file as it is now. A file created and deleted within one turn leaves no row.
- **Diffs.** `LineDiff` is Myers' O(ND) algorithm (the one `git diff` uses by default) on the lines between the common prefix and suffix, written out as a unified diff with three lines of context. Binary files, folders, files over 2 MB and diffs over 200,000 characters keep only their counts (or a "binary" mark).

### The changes card

Below a turn, after its reply, a card lists what the turn changed. Since 2026-12-17 it's a compact list in the design of a reply's files ([unified agent chats](unified-agent-chats.md), "Files in a reply"; `ChangesCard`, `ChangeFileRow` in `ChangeRows.kt`, both on the shared `FileListRow`), in both chats. Before, it was a row per file with the name, a mono line of counts, then the whole folder path over up to two lines, the time and each edit, and the card folded as a whole behind its header past three files.

**In the joined look** (chosen by the owner from pictures, 2026-12-30) it's a joined list: how the run went, then a piece per file, then the buttons.

- **Head:** the run's result ([task receipt](task-receipt.md#what-it-shows)). While the run goes on, "Changed 3 files" over "+129 −12 · 2 new files · 1 deleted". One heading for TalkBack.
- **A row per file:** the name on one line cut in the middle so the extension shows (struck through once undone), its folder under it (whole where it fits on the line, else the last two folders: `RoomyOrShort`, chosen while measuring), and the lines at the end in the diff colours. A changed file is the usual case, so only another tag is said (New, Deleted, Moved here, Moved away, Copied here, Undone), in the folder's grey: colour belongs to the counts and to the result above. A move is recorded as a new path and a deleted one, so the tool of the turn's first edit (`move_path`, `copy_path`) tells a move or copy from a new file (`changeTag`); a moved or copied file shows no counts (they'd be the whole file) unless the turn also edited it. Binary files and folders say "Binary" or "Folder"; a change with no line counts says "No line changes"; a diff too large to keep still shows its counts. The whole path is under Copy path. At a large font the lines join the folder, so the name keeps the width.
- **Buttons:** **Review changes** opens the first file's diff; from there Previous and Next go through the rest, with "File 1 of 3" and what all of them add up to. **Undo all** is beside it, quieter, and asks first (one file: **Undo**). Under an earlier result, or while the run goes on, both are plain text buttons in the same height.
- **Long lists:** more than four files show the first three and "Show all N files" (four show whole), saved with the card's key, so it survives scrolling away and rotation.
- **Actions:** a tap opens the diff and history sheet (below). A long press on the row, or the ⋮ in that sheet beside the type's icon, holds Open file (Locus's viewer, while the file is there), Undo (while it can be undone; it asks first, as from the sheet) and Copy path (the whole workspace path). How often it was edited, by a command, and each edit's counts moved to the sheet (its subtitle and history) and to TalkBack.
- **TalkBack:** one stop per row, read as "payment.ts, Modified, 2 lines added, 2 removed, in …/src/checkout, Edited 2 times, Edit 1 · +1 −1, …, last changed 6 minutes ago"; a double tap opens the diff, and the menu's items are the row's custom actions. "Show all" is a button.
- Tests: `ChangeRowsTest`, `ChangesCardUiTest`, `RunResultTest`, `RunResultUiTest`; renders `changes-compact-*` in `ChangesCardScreenshots` and `changes-card-*` in `TranscriptScreenshots`.

- **Diff and history.** Tap a file for a sheet with the turn's net unified diff, in monospace, then its edit history (below). Added lines get a soft tint of the design system's live green with a green `+`, removed lines a soft tint of the critical red with a red `−`, and hunk headers stay quiet. The tokens are `Locus.diff` (core/designsystem/Diff.kt), built from the status colours, so they follow light and dark. Only the file header (`--- a/…`, `+++ b/…`) is left out, since the title names the file: `diffLineKinds` counts each hunk's lines from its `@@ -a,b +c,d @@` header, so a body line that starts with `--- ` or `+++ ` (a removed SQL or Lua `-- comment`) stays, tinted as the removed or added line it is (#454). Before, every such line was dropped.
- **Line numbers and syntax colours.** Each line has a quiet gutter with its number in the file before and after the change, counted from the hunk headers (`diffLineNumbers`): a context line shows both, a removed line the old one, an added line the new one; the columns keep the width of the diff's largest number, and TalkBack skips them. The code is in the chat's code colours for the languages Locus knows (`CodeLanguage.forFile`: by the file's extension, or its name, like `Dockerfile`), light or dark (`ChatDiffHighlighter` over core/markdown's `highlightCode`). Each side is coloured as one text (the old side from its context and removed lines, the new side from its context and added lines) and split back into lines (`highlightDiff`), so a comment or string that spans lines keeps its colour. The tints, signs and gutter stay `Locus.diff`; colouring runs off the main thread, the diff shows plain until it's done, and diffs over 200,000 characters stay plain. Long lines still wrap with a hanging indent. The approval card's diff gets the same numbers, and the colours where the screen passes its highlighter (`ApprovalCard(diffHighlighter = …)`: the chat, Needs you and voice mode; the browser's card stays plain). Tests: `DiffNumbersTest`; renders `sheet-diff-*` in `TranscriptScreenshots`, `chat-approval-edit-diff` in `ChatScreenshots`.
- **Undo.** The diff sheet's Undo opens a confirmation sheet, as all confirmations in Locus are sheets. It says the file goes back to how it was before the turn, and that what's there now moves to the trash. If the file changed since the agent left it (by you, a command, another app or a later turn), a caution banner says so. The check compares the file's SHA-256 with the one recorded for the agent's change, which is the hash of what the tool wrote ("What the agent left", above).
- **Undo all.** Undoes every change of the turn still standing, latest first, so a move is undone before the delete that preceded it.
- **When it can't.** If the trash copy is gone (you restored or emptied it), the row can't be undone and the sheet says why. The same goes for a file that can't be read now, and for a path that goes through a link now (`Workspace.leadsElsewhere`): records name real files, so what the link leads to isn't the agent's file, and it's left alone. A connected folder that doesn't answer, or isn't connected (under that name) now, blocks its files too: "couldn't look" is never taken for "nothing there" (`Workspace.itemToUndo`). For a folder that isn't connected the sheet names it and says to connect it again under the same name (`UndoBlock.FOLDER_GONE`); when another folder has that name now, it says so (`FOLDER_TAKEN`). When nothing in a turn can be undone, a folder to connect again is the reason shown before any other. A rewind lists such files as "Its folder isn't connected now" (`RewindFile.State.FOLDER_GONE`). `ChangeRepository.check` never throws; it answers with an `UndoBlock`, which the screens word in the app's language.
- **When some of it can't.** Each file is undone on its own (`UndoOutcome`): one that can't be put back stays as it is, its change still stands on the card, and the others go back. A folder the turn made or replaced stays as well when something in it stays, so nothing left alone moves to the trash with it. The chat says so ("2 files put back. 1 change couldn't be undone and still stands."), and the agent is told only about the files that did go back. A restore that fails on the way brings back what it had moved to the trash, in the workspace (`Workspace.replacing`) and in a connected folder (`ConnectedFiles.restore`). If that fails too (the storage is full, access is lost), the file is reported apart (`UndoOutcome.incomplete`, from `RestoreIncompleteException`): the chat says it may be missing or cut short and that its versions are in the workspace trash, the agent is told to look at it again (`ModeNote.incompleteUndo`), and the change can still be undone. Leaving the chat doesn't stop an undo halfway: the note for the agent (`UndoNotes`) and what's left to say (`UndoReports`) wait in memory for the chat to be opened again. `ChangeUndo` does this for Locus chats and coding agents' chats alike. A coding agent's note goes with whatever reaches it next, from the box, voice, a queued or steered message or a notification's Reply: `ExternalAgentSession` adds it as the prompt goes out (`UndoNotes.telling`), once, and it waits for the next one when the agent didn't take it.

What undo does on disk: a changed or deleted path is put back with `Workspace.restore`, which first moves whatever is there now into the trash. A created path is moved to the trash. Every undo can itself be undone from Workspace → Trash.

### Edit history

The row holds the net change; the sheet also lists each change to the file in the turn, in order.

- **What's recorded.** Each time a file tool reports a path, `ChangeRepository` also adds an entry to the turn's history: the time, the tool and call, its own +/− counts and unified diff (that call's trash copy against the file now), and a SHA-256 of the result. The file tools already keep a trash copy before every write, so no extra snapshot is taken.
- **Changes in between.** If the trash copy taken before an edit doesn't match the hash the previous edit left, something else changed the file in between (most often a command, or you). That shows as "Changed outside the file tools (a command, or you)", with no diff of its own: the net diff covers it. A change after the agent's last edit shows the same way at the end of the sheet ("Changed again since…"), from the same check Undo uses. A file only ever changed by a command isn't tracked, unless its project has "Snapshot before shell commands" on (below).
- **Where it's kept.** `ChangeHistory`: one small JSON file per turn in the app's no-backup storage (`change-history/`), beside the `file_changes` table rather than in it, so the database schema didn't change. Files are written through `FileTrees.writeReplacing` and never read through a link. After a restore the cards come back with their net diffs and the sheet says there's no per-edit history.
- **Limits.** 50,000 characters of diff per edit and 1,000,000 per turn (later edits keep only their counts), 500 edits per turn, 16 MB for all turns (oldest first). A turn's history goes when its records are pruned; a deleted chat's go at the next full prune (the first change recorded after the app starts, or when a cap is passed), so recording a change doesn't list the folder or sum the table each time (#718).
- **Undo is unchanged.** It still puts the file back to how it was before the turn. Undoing one edit isn't offered: later edits in the turn were made on top of it, so taking it back alone would need a merge, and could leave a file the agent never wrote or tested (the same reason per-hunk undo was left out above).

### Before the change: the diff on the approval card

Status: unreleased (#455). Code: `FileDiff` and `ApprovalPreview.diff` (core/agent `Tool.kt`), `ChangingTool.preview` and `EditingTool.diffOf` (`tools/WorkspaceTools.kt`), `tools/EditPreview.kt`, `FileDiffRows` (core/ui `ApprovalCard.kt`). Tests: `EditPreviewTest`; renders `chat-approval-edit-diff` and `chat-approval-edit-no-match` in `ChatScreenshots`.

With `write_file`, `edit_file` or `multi_edit` on Ask, the card used to show one line ("Edit src/app.py") and the raw arguments under Details, so a change was approved without seeing it. The card now shows the unified diff the call would make, in the changes sheet's colours (`DiffLine`, `Locus.diff`).

- **Worked out the way the tool applies it.** The edit tools run their replacements through the same code as the change itself (`ChangingTool.edited` over `TextEdits.apply`): edits in order, the lenient tiers, and only exact matches when the file changed since the chat read it. `write_file` compares the file as it is with the new content. Both sides go through `LineDiff`, as the changes card does.
- **Reads only.** The preview never writes, keeps nothing in the trash and records no read. It runs after `precheck`, so an edit to a file the chat hasn't read is still refused before anyone is asked.
- **The card.** Line counts ("+14 −3"; "New file · 121 lines" for a new file), then the diff without its `---`/`+++` header, wrapped, at most 240 dp tall (`Sizes.inlineScroll`), scrolling in place. The card draws at most 200 lines (`FileDiff.MAX_LINES`, hunk headers included) and 400 characters a line; past either, "12 more changed lines not shown" counts the added and removed lines left, and Show all opens the whole change. A match that needed a lenient tier says so in caution ("Matched only after ignoring differences in spaces, quotes or indentation").
- **Hidden characters.** Shown lines are cleaned with `HiddenText` (a right-to-left override could make the card read differently from the file), and a caution line says how many were left out.
- **No diff, and why.** An edit that wouldn't match the file once says so in caution, naming the edit in a `multi_edit` ("Edit 2 of 3 doesn't match the file as it is now, so the whole call would fail and change nothing"). A rewrite that changes no line, a binary file (either side), a file over 2,000,000 characters, and one that can't be read (missing, a folder, outside the folder) each get one line instead.
- **Where it shows.** The chat's approval card, the browser's Details sheet and the voice card (`FileDiffRows`). Notifications, Telegram and the audit log keep the one-line summary. A `write_file` proposal from an unattended run keeps its summary only: proposals store field rows, and a diff taken then could be days old when it's approved.

### Keeping the agent's view current

An undo changes files under the agent. Two things keep it from working from a stale view.

1. **Read before edit.** `FileReads.invalidate(file)` drops the file from every chat that read it and marks it `REVERTED`. The next `edit_file`, `multi_edit` or `write_file` on it is refused, before you're asked to approve it, with "The user undid changes to X since this chat read it… Read it again." The agent reads it and carries on.
2. **A note.** The agent is told which files you undid, in a `<locus_mode>` note:
   - while it works, the note joins at the next step boundary, through the same path as messages you send mid-task (#55). It rides on your queued message if there is one, or comes as a message of its own that holds only the note;
   - otherwise it rides on your next message.

   The chat hides the note. A note-only message doesn't start a turn (`Message.startsTurn()`), so the turn and its card carry on past it.

The transcript stays append-only. The note is added at the end, never inserted, and the system prompt and tool list don't change, so the provider's cached prefix holds. The test `ChangesFlowTest` checks that each request starts with exactly the messages of the one before.

### Shell commands (opt-in, per project)

With **Snapshot before shell commands** on in a project's editor, `run_command` in that project's chats is wrapped by a
snapshot of the project's folder before and a scan after ([shell-snapshots.md](shell-snapshots.md)). Each file the
command added, changed or deleted is recorded through the same `ChangeRepository.record`, with tool name `run_command`,
so it shows on the card ("By a command"), in the diff sheet's history ("Changed by a command") and goes back with Undo,
Undo all and Rewind here. Its "before" isn't a trash entry: the change row's `beforeTrashId` holds
`shell:<sha256>:<mode>`, a blob in the snapshot store, and undo copies the blob back (what's there now still goes to
the trash first). The changed-since check is the same. A command that couldn't be snapshotted says why on the card. Off
by default: without it nothing here changes.

### Storage cap

- Each chat keeps the change records of its latest **30 turns** that changed files.
- All chats together keep at most **8,000,000 characters** of diff text, about 8 MB. Past that, the oldest turns go first, and the newest turn always stays.
- Records go with their chat (`ON DELETE CASCADE`).
- Pruning drops records only. The trash copies are yours, and stay in Workspace → Trash until you clear them.

## Verification cards

The coding harness tells the agent to verify its work with the project's tests or build (docs/design/coding-harness.md), and the result came back as a raw `run_command` output in the steps card. Now a build or test run shows as its own compact card in the turn.

**Recognising a run.** `Verification.detect` (core/model) looks at each `&&`, `;` or `||` step of the command and takes the last one it knows. It drops the wrappers first: `cd`, environment assignments, `timeout N`, `uv run`, `poetry run`, `npx`, `bundle exec`, pipes and redirects (spaced or not: `npm test>out.txt`; a `>` inside quotes isn't one). The program is read without its path, `/` or `\` (`C:\tools\gradlew`), and without a Windows `.bat`, `.cmd` or `.exe`. Flags are skipped, and so is the value of a flag the program is known to take one with (`--flag value` or `--flag=value`, from each tool's own reference): npm `--prefix`/`-C`/`--workspace`/`-w`, pnpm `-C`/`--dir`/`--filter`, Yarn and Bun `--cwd` (Bun also `--filter`), `go -C` and `go test`'s `-run`, `-tags` and the like, `make -C`/`-f`, cargo's `--manifest-path`, `-p`, `--test` and the like and a leading `+toolchain`, Gradle's `-p`, `-x`, `--tests`, `--console`, Maven's `-f`, `-pl`, `-P`, `-s`, and pytest's `-k`, `-m`, `-c`, `--rootdir`, `-o`, `-p` and the like. So `npm --prefix web run build` is a build, `make -C sub` is a build, `cargo +nightly test` is a test, and `./gradlew -x test` runs no test. A flag the table doesn't know is dropped and its value kept, as before. `python -m` is found after the interpreter's own options (`python -u -m pytest`, `-mpytest`, `-W x`); `-c` or a script before it means no module. `rake db:test` and `mvn org.apache:plugin:test` still count as tests: an argument is matched after its last `:`. That covers every command `project_info` suggests. It knows:

| Kind | Commands |
| --- | --- |
| Test | `gradle`/`./gradlew` `test`, `check`, `*Test` tasks; `npm`/`pnpm`/`yarn`/`bun` `test`; `jest`, `vitest`, `mocha`; `pytest`, `python -m pytest`, `python -m unittest`; `cargo test`; `go test`; `mvn test`/`verify`/`install`; `make test`/`check`; `ctest`; `dotnet test`; `rspec`, `rake test`; `phpunit` |
| Build | `gradle build`, `assemble*`, `compile*`; `npm run build`; `cargo build`; `go build`; `mvn package`/`compile`; `make`; `cmake --build`; `dotnet build` |
| Check | `gradle lint*`; `npm run lint`/`typecheck`; `tsc`; `eslint`; `cargo check`/`clippy`; `go vet` |

**What a run covers.** The agent's completion check (`CompletionCheck`, core/agent) lets a later passing run clear an earlier failed one only when it re-checks as much (`Verification.scope` and `covers`): the same runner and kind, and every selector kept or widened. The selectors are the words that aren't flags, plus each known value flag with its value as one (`-k x`, `--prefix web`, `+nightly`), which only ever matches itself: so `pytest x` doesn't stand in for `pytest -k x`, and `npm --prefix api test` doesn't clear `npm --prefix web test`.

**Reading the result.**
- Pass or fail comes from the exit code; a run that hit its timeout reads "timed out".
- `run_command`'s status line now also says how long the command took ("Exit code 1 (61.0 s)."), so the card can show it. The agent sees it too, which helps it judge slow builds. Older results have no duration, and the card leaves it out.
- **Failing tests** are found by name in each runner's own format:
  - Gradle: `Class > test FAILED`
  - pytest: `FAILED path::test`
  - Jest: `● Suite › test`
  - Vitest: `×`
  - cargo: `test x ... FAILED`
  - go: `--- FAIL: TestX`
  - .NET: `Failed X [`
  - unittest: `FAIL: test (Class)`
- **The tally** is the runner's own summary line ("2 failed, 3 passed", "12 tests completed, 1 failed", "test result: …").
- **When no test names were found**, the card shows the first error lines instead: Gradle's "What went wrong", compiler `e:`/`error:` lines and `file:line:` errors, or else the last lines of output.
- Colour codes are stripped. The card shows at most 8 names and says how many more there are.

**Commands over SSH.** `ssh_exec` answers with the same status line, so a build or test there is a card too, with its machine.

**When the exit status can't be trusted.** `run_command` doesn't set `pipefail`, so a pipeline exits with its last program's status: `npm test 2>&1 | tail -30` exits 0 when tests fail. `Verification.exitTrusted` reads the command: a check step piped into something (without `set -o pipefail`), a check followed by another step joined with `;` or a newline, and any `||` make the status untrustworthy; steps joined by `&&` keep it, and quoted text is ignored. Every recognised step counts, so `npm run build | tail; npm run lint` is untrustworthy even though lint ran last. `Outcome.verdict` is then:

| Exit | Trusted, no failing tests listed | Untrusted, or failing tests listed |
| --- | --- | --- |
| 0 | Passed | **Finished** (caution): the card shows the tally and error lines instead of claiming a pass |
| non-zero | Failed | Failed |
| timed out | Timed out | Timed out |

Receipts count a finished run as "unclear", workflow checks as not checked, and a drafted workflow doesn't take it as a success criterion. The agent's own completion check reads the exit code as before. A run that passed and then had files change after it is "out of date" on the receipt, in workflow checks and for the completion check, by one rule ([task receipt](task-receipt.md#when-a-result-is-out-of-date)); the work section's row below still shows each run's own result. The parser also drops the safety envelope (`Envelopes`, core/model) before reading output, and a bundler's "✗ Build failed in 812ms" is an error line, not a failing test.

**In the transcript.** Runs are part of the turn's work section, not cards of their own. All runs of one kind (tests, build, check) in a turn are one row, grouped by kind rather than by exact command, so a build-fix-rerun loop with `npm test`, `npm test -- --run` and `npx vitest run` stays one row; a chained command counts as the check it ends with. The row shows the latest result ("Tests · passed on run 5 of 5", or "Tests passed" for one run), a dot per run (`RunDots`) and the latest duration. Since 2026-12-30 a longer turn folds to its [work line](chat-steps.md) and only a kind whose last run didn't pass keeps its row in view; a pass is the run's result. A run still going (its call saved, no result yet) is already in the row ("Tests · running (run 5)"), so it updates in place. Only a run that didn't pass says more: its tally and its first three failing tests or error lines on a soft critical tint, then **Output**. A tap opens every run, newest first, each with its result, command, tally and selectable output (the latest open). The run stays in the terminal panel and in exports.


- Changes made by `run_command` aren't tracked, as in Claude Code, unless the chat is in a project with "Snapshot before shell commands" on ([shell snapshots](shell-snapshots.md)). Services, browser downloads, `sftp_download` and other non-file tools aren't tracked. The trash still keeps what those tools overwrite.
- Folder moves aren't tracked. Folder deletes and copies are tracked, without a diff.
- Rewind here (docs/design/rewind.md) undoes every later turn's changes at once through the same undo, newest first, but leaves a file that changed since as it is instead of warning.
- A pending note lives in memory. If Locus restarts first, the agent isn't told, but it also has to read every file again before changing it, since `FileReads` is in memory too.
- Backups don't include the trash. After a restore, the changes cards come back, but their files can't be undone (the sheet says the earlier version is gone).

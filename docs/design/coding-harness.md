# Coding harness

Locus could already write code. It had file tools, a Linux shell and background services. On real projects it still stumbled: an edit failed with nothing more than "not found", it had no way to find files by name, search skipped nothing and gave no context, and nothing told it how a project builds or tests. This note sets out what good coding harnesses give their agents, what Locus was missing, and what we added.

## What the leading harnesses do

Sources were read in November 2026.

### Claude Code ([tools reference](https://code.claude.com/docs/en/tools-reference), [best practices](https://code.claude.com/docs/en/best-practices))

- **Read** returns numbered lines and pages through big files with `offset`/`limit`. It caps output and says so when it shows only part of a file. An offset past the end of the file returns the line count.
- **Edit** replaces an exact string, with no regex or fuzzy matching. The string must be unique unless `replace_all` is set, and the file must have been read first.
- **Grep** runs on ripgrep. It has three output modes (`files_with_matches`, `content`, `count`), takes `glob`/`type` filters and context lines, and respects `.gitignore`.
- **Glob** matches file names.
- **Bash** can run in the background, and its long output is saved to a file.
- The best-practices page puts it this way: *give Claude a check to run* (tests, a type checker, a linter), and keep the exact commands in CLAUDE.md.

### Anthropic's other guidance

- **[Text editor tool](https://platform.claude.com/docs/en/agents-and-tools/tool-use/text-editor-tool)** offers `view` with `view_range`, `str_replace`, `create` and `insert`. It returns errors you can act on, such as "Found 3 matches… provide more context" and "No match found".
- **[Building effective agents](https://www.anthropic.com/research/building-effective-agents)** makes three points:
  - Its SWE-bench agent spent more effort on the tools than on the prompt.
  - Design arguments so they are hard to get wrong ("poka-yoke").
  - Avoid formats that need line counts written in advance.
- **[Writing tools for agents](https://www.anthropic.com/engineering/writing-tools-for-agents)** recommends pagination, filtering and truncation with sensible defaults, and error messages that say what to fix.

### OpenAI Codex CLI ([github.com/openai/codex](https://github.com/openai/codex))

- **`apply_patch`** uses a freeform envelope (`*** Begin Patch` / `*** Update File:` / `@@` hunks). Its matcher tries an exact match first, then ignores trailing whitespace, then ignores all surrounding whitespace (`codex-rs/apply-patch/src/seek_sequence.rs`).
- **The prompts** (`gpt_5_1_prompt.md`, `gpt_5_codex_prompt.md`) say to prefer `rg`, fix the root cause, keep changes minimal and in the codebase's style, and leave unrelated bugs alone. They say to test the narrowest thing first and then widen. The agent must never revert the user's changes or run `git reset --hard`.
- **`AGENTS.md`** holds per-directory instructions, and deeper files take precedence.

### opencode ([tools](https://opencode.ai/docs/tools/), `packages/opencode/src/tool/edit.ts`)

- The tools are read, edit, write, grep, glob (both grep and glob use ripgrep), apply_patch, bash, todowrite, and an experimental lsp.
- The edit tool falls back through a series of more lenient matchers. One handles indentation, one whitespace and one escapes. (The rewrite in `packages/core/src/tool/plugin/edit.ts`, checked again in November 2026, keeps fewer: exact, then typographic look-alikes such as curly quotes and dashes, then lines compared without trailing whitespace. More than one match fails unless `replaceAll` is set. A miss shows the closest lines.)
- When an edit misses, it shows the nearest numbered lines.
- It used to append LSP diagnostics to every edit result.

### Aider ([repo map](https://aider.chat/2023/10/22/repomap.html), [unified diffs](https://aider.chat/docs/unified-diffs.html), [lint and test](https://aider.chat/docs/usage/lint-test.html))

- **Repo map.** tree-sitter extracts definitions and references, and PageRank ranks them. The map has a budget of about 1k tokens and goes with every request.
- **Flexible patching.** Turning it off produced 9× more edit errors. GPT handles line numbers badly.
- **Lint and test loop.** Aider lints automatically after every edit. With `--test-cmd`/`--auto-test`, any non-zero exit goes back to the model to fix.

### OpenHands and SWE-agent ([SWE-agent ACI paper, arXiv 2405.15793](https://arxiv.org/html/2405.15793))

- **OpenHands `str_replace_editor`.** `view` works like `cat -n`, and `str_replace` must match exactly and uniquely, with 3–5 lines of context recommended. The terminal tool has a soft timeout, and servers are expected to run in the background with a log file.
- **SWE-agent ablations** (SWE-bench Lite, GPT-4 Turbo) all improve on the configurations they replace:

  | Setting | Score | Compared with |
  | --- | --- | --- |
  | Linter guard on edits | 18.0% | 15.0% without it |
  | 100-line viewer window | 18.0% | 12.7% for whole files |
  | Search capped at 50 summarised results | 18.0% | 12.0% for iterative search |

- After a single failed edit, the chance that editing eventually succeeds falls from 90.5% to 57.2%.

## What matters most, ranked

1. **A verification loop.** Run tests, the build or a linter after changing code, and feed the failures back to the model. Aider, Codex, Claude Code and SWE-agent all do this.
2. **Exact, unique-match edits with errors that help.** A failed edit is expensive, so the error has to show the real text.
3. **Checks right after an edit** (lint or LSP), as in SWE-agent, opencode and Aider.
4. **Forgiving matching, or near-miss hints**, as in Codex, opencode and Aider.
5. **Bounded reads** with line numbers and offset/limit.
6. **Capped search** with globs, context lines and output modes, skipping ignored folders.
7. **Arguments that are hard to get wrong.**
8. **Background processes with readable logs.**
9. **Repository context:** a repo map, and instruction files such as AGENTS.md or CLAUDE.md.
10. **Prompt discipline:** read first, change little, follow the house style, verify, and never revert the user's work.

## Locus before this change

| Need | Before |
| --- | --- |
| Read in ranges | `read_file` had `start_line`/`max_lines`, but no cap on line length, no message when the start was past the end, and no hint on where to continue. |
| Exact edit | `edit_file` required a unique match, but a miss said only "not found". It had no `replace_all`, didn't handle CRLF, and didn't show the result. |
| Several edits | None. |
| Find by name | None, only `list_files recursive`. |
| Content search | `search_files` took a regex and a suffix only. It had no context lines, globs or output modes, and walked into `node_modules`/`.git`. It also followed symlinks, which could leave the workspace. |
| Repo map | None. |
| Project detection and toolchain hints | None. The agent had to guess how to build and test, and what to install on Alpine (musl). |
| Background processes | `linux_service_start/stop/list` existed, but showed only the last 1,500 characters of a log, with no filter. |
| Git | Only through `run_command`, which asks every time and fails on "dubious ownership" under proot. |
| Prompt guidance | One line: "Work in small, checkable steps. Read before you edit." |

## What we added

Every tool is in `ToolCatalog`, so every chat declares the same fixed tool list, and none is switched on or off mid-chat. The system prompt is still built once per chat. Existing tool names and arguments are unchanged; only optional arguments were added. Saved chats therefore still render and replay.

| Tool | Risk / default | What it does |
| --- | --- | --- |
| `edit_file` (extended) | WRITE / Ask | Adds `replace_all`. Errors list the line of every occurrence. A miss shows the real lines when only whitespace differs, or else the closest lines, and spots copied `read_file` line-number prefixes. Keeps CRLF line endings. Returns the changed lines with numbers. Refuses binary files and anything over 10 MB. |
| `multi_edit` (new) | WRITE / Ask | Applies several exact edits to one file in order, all or nothing. A failure names the edit and leaves the file unchanged. |
| `read_file` (extended) | READ / Allow | Cuts lines over 2,000 characters, caps output at 100k characters, and gives a "continue with start_line=N" hint. Says when start_line is past the end. |
| `find_files` (new) | READ / Allow | Glob search (`**`, `{a,b}`, `[ab]`; a pattern without `/` matches names at any depth), newest first. A glob with an unclosed `{` is refused as invalid, here and in `search_files`. |
| `search_files` (extended) | READ / Allow | Adds `glob`, `context`, `output` = content/files/count, `ignore_case`, `literal` and `max_results`. Output is in ripgrep's format (`path:N:` for matches, `path-N-` for context, `--` between groups). Content output stops at `max_results` matches or 60,000 characters, and the last line says which stopped it and how many matches were shown. |
| `code_outline` (new) | READ / Allow | A light repo map: declarations with line numbers, by per-language patterns, for a file or a folder. Covers Kotlin, Java, C#, Python, JS/TS, Go, Rust, C/C++, Ruby, PHP, Swift, Dart, shell and Markdown. |
| `project_info` (new) | READ / Allow | Detects npm/pnpm/yarn, Python (pip/uv/poetry), Gradle (and whether it's an Android project), Maven, Cargo, Go, CMake, Make, Ruby, PHP, .NET and static sites. Gives the scripts, the Alpine `apk` packages and the build and test commands. Names AGENTS.md, CLAUDE.md and README first, and says whether the folder is a git repository. |
| `linux_service_log` (new) | READ / Allow | The last N lines of a service's log, optionally filtered by regex. Reads from the end of the file, and secrets are scrubbed. |
| `git_inspect` (new) | READ / Allow | status, diff (unstaged, staged or against a ref), log, show, branches and blame, run in Linux. Refs are validated and paths quoted. Git options that could run a program from a cloned repository (`core.fsmonitor`, external diff, textconv) are switched off, and `safe.directory` is set for proot. |

Here is how the safety measures apply across these tools:

- **Ignored folders.** Every walk skips dependency and build folders and `.gitignore`d paths, unless `include_ignored` is set.
- **Symlinks.** No walk follows a symlink, so a link inside the workspace can't expose files outside it.
- **Path escapes.** Paths outside the workspace are refused, as before.
- **Secrets.** Linux output passes through the existing `OutputRedactor`.

The system prompt gains a "Coding:" paragraph. It tells the agent to:

- orient with `project_info` and `code_outline` and follow AGENTS.md;
- read the lines it will change before changing them;
- use only libraries and APIs that exist, and never invent signatures;
- make small edits with `edit_file`/`multi_edit`;
- verify with tests, a build or a linter, and never claim success without a passing check;
- run servers through services and read them with `linux_service_log`;
- review its changes with `git_inspect`, and commit only when asked;
- use the Alpine toolchain packages (checked on pkgs.alpinelinux.org for v3.24: `openjdk21-jdk`, `uv`, `poetry`, `ruby-bundler`, `dotnet8-sdk`).

The Coder helper's instructions and tools follow the same rules.

UI coverage:

- Each new tool has a `toolLabel`, a `toolActivity` and a `ToolCapability`.
- `git_inspect` gets the Linux accent, joins the Linux tool group and appears in the terminal panel. The file tools use the Files accent.

## Second round: the follow-ups

This round worked through the first list of follow-ups. Each one was checked against its source again in November 2026 and against the code as it stands.

### Shipped

**A syntax check after every change.** After `write_file`, `edit_file` or `multi_edit` changes a file, Locus runs a fast checker for that kind of file in Linux. Any errors it finds are added to the end of the tool's result, as SWE-agent's linter guard, Aider's lint step and opencode's diagnostics do.

| File | Check |
| --- | --- |
| `.py` | `python3 -I` compiles the file (`compile()`), without running it or writing `__pycache__` |
| `.js`, `.mjs`, `.cjs` | `node --check`. A "Unexpected token '<'" error is ignored, because that's JSX node can't read, not a mistake. |
| `.ts`, `.tsx`, `.mts`, `.cts` | `tsc --noEmit --noResolve --noLib` on the one file, keeping only grammar errors (`TS1xxx`). It runs only in a project with a `tsconfig.json`, and only with a `tsc` on the system PATH. A single file can't be type-checked without its project. |
| `.go` | `gofmt -e` |
| `.sh`, `.bash` | `sh -n`, or `bash -n` when the shebang names bash |
| `.rb`, `.php` | `ruby -c`, `php -n -l` |

Kotlin and Java are left out: `kotlinc` takes too long on a phone.

- **Optional.** The check is skipped when Linux isn't installed or the checker program isn't there, and nothing is ever installed for it. It is also skipped for any other kind of file.
- **Time-boxed.** A check gets 15 s (25 s for `tsc`) in Linux, and 25 s in all. A timeout, a crash or any other error is simply left out of the result, so the edit itself never fails because of the check.
- **No code from the project runs.** Checkers come only from the system PATH, never `node_modules/.bin`. They run from `/`, so a `php.ini` or Python module in the project folder isn't picked up, and Python runs in isolated mode.
- **Wiring.** `core/agent` defines a `SyntaxCheck` interface. `core/linux`, which depends on `core/agent`, implements it as `LinuxSyntaxCheck`. `ToolCatalog` passes it to `workspaceTools`, the same way it adds the Linux tools, so the modules don't depend on each other in a cycle.

**Read before edit, per chat.** `FileReads` records which files each chat has read, with their time, size and SHA-256. It is keyed by the conversation id that `ToolCallContext` gives every tool call. A helper has its own id, so it reads for itself.

- **What counts as a read.** A `read_file` of any part of the file counts, as do the chat's own writes and edits.
- **Unread files.** An edit or rewrite of an existing file the chat hasn't read is refused, with a message telling the agent to read it first. New files are exempt.
- **Before the user is asked.** A new `Tool.precheck` hook runs before approval, so the user is never asked to allow a change that can only be refused. The tool checks again when it runs, and the audit log records such a refusal as `INVALID_INPUT`.
- **Files changed since the read.** Claude Code's [tools reference](https://code.claude.com/docs/en/tools-reference) asks for the read, and has since relaxed the rule: an edit to a file that changed after the read is still allowed if `old_string` matches the current file exactly and once, and the result says the file has other changes. Locus does the same for `edit_file` and `multi_edit`. On a changed file, only an exact match is accepted (no lenient tiers), and the result says to read the file again before any edit that depends on the lines around it. `write_file` refuses to replace a changed file, because that would throw away the other changes.
- **One step per file.** The parent chat and up to three helpers run tools at the same time. `write_file`, `edit_file` and `multi_edit` hold a lock for the file (`FileReads.locked`, by its canonical path or a connected folder's read key) from the read check through the write and the new stamp. Of two runs that read the same version and write at once, the second then finds the file changed and is refused (`write_file`), or edits the new text by exact match only (`edit_file`, `multi_edit`); of two runs creating the same file, the second finds a file it hasn't read. `read_file` holds the same lock while it shows a workspace file and records it, because the record hashes the file on disk: a write in between would otherwise count as read a version the chat never saw. A connected file is recorded from the bytes shown. Other files' writes don't wait. File times are coarse, so a write in the same clock tick as the read, at the same size, could look unchanged: a stamp taken within 2 s of the file's time is always compared by hash. `move_path` with `overwrite: true` replaces its destination by design, and `run_command` writes aren't tracked (#613).
- **A touched file.** When the time changed but the contents didn't (a `touch`, or a formatter that changed nothing), it still counts as read.
- **Memory only.** The record lives in memory: up to 64 chats, each with up to 4,096 files. After Locus restarts, the agent reads a file again before changing it.

**Lenient matching.** When `old_text` isn't in the file exactly, `TextEdits` tries three more tiers, in order:

1. Typographic look-alikes. Curly quotes, dashes and special spaces count as their plain forms, as in opencode's `normalizeForMatch` and the last tier of Codex.
2. Whole lines compared without trailing whitespace, as in opencode and Codex's `rstrip`.
3. Whole lines whose indentation differs by the same amount on every line. `new_text` is then re-indented by that amount. Codex's `trim` tier ignores the indentation completely and writes the new lines as given. Locus requires the shift to be uniform and re-indents, so in Python the new code keeps its correct nesting.

A tier applies only when it finds exactly one place, and the result says which tier matched. Otherwise the miss is reported as before. That report now also says when the whitespace-blind match fits several places.

**Long command output.** Long output from every tool now goes to a file (see [tool-output.md](tool-output.md)); `run_command` saves its own. Past 30,000 characters the command's output is kept in memory as its start and end only, so all of it, up to 8 MB, is written to `.locus/out/<time>-<id>-run_command.log` and the result carries that path (`ToolResult.savedTo`). The agent loop then shortens the result to its inline size and names the file, so the agent can search it with `search_files` or page through it with `read_file`. Claude Code does the same with long Bash output.

- **Secrets.** The raw copy is written to Locus's private storage, which Linux can't see. It goes into the workspace only after `OutputRedactor` has scrubbed it, so secrets don't reach the model this way either.
- **Clean-up.** Locus keeps the newest 30 saved outputs from all tools. A `.locus/.gitignore` keeps them out of the user's repository, and the walks skip `.locus`.

**`git_commit`** (WRITE / Ask, capability LOCAL, Linux group and accent, terminal panel).

- **What it does.** It stages the given paths, or all changes, new files included, with `git add -A`, then commits with the message and shows the commit's stat. It never pushes.
- **Same safety as `git_inspect`.** It runs with `safe.directory` and `core.fsmonitor=false`, and adds `core.hooksPath=/dev/null`, `--no-verify` and `commit.gpgSign=false`, so hooks and signing programs from the repository don't run.
- **Paths.** Paths are resolved through the workspace, so they can't escape it, and are then quoted.
- **Filter programs.** One gap remained: a repository's own `.git/config` can name a filter program (`filter.<name>.clean`, `smudge` or `process`), and git runs it when it stages, diffs or checks out files. No `-c` option turns that off. Both `git_commit` and `git_inspect` now refuse such a repository and say why. A filter in the user's global config, such as Git LFS, is still trusted.
- **Missing identity.** If git doesn't know who to commit as, the error tells the agent to ask the user for a name and email.
- **Who can use it.** The Coder helper has it since #454 (below). It first went without, because commits happen only when the user asks, but the Coder already had `run_command`, so a commit it made went through plain `git` without these protections. `git_commit` is WRITE / Ask, so a helper's commit still comes to the user as an approval card.

### Audit fixes (#454, December 2026)

A read-only audit of the coding tools found nine rough edges. All were confirmed against the code and fixed, except where noted.

- **Commits go through `git_commit`.** `git_inspect`'s description told the model to commit with `run_command`, which skips `git_commit`'s hardening (no hooks, no signing program, no push). It now says "To commit, use git_commit; to branch or push, use run_command; either only when the user asks". The Coder helper gets `git_commit` (see above). Tool descriptions are part of the cached prefix: a chat that declares `git_inspect` sends the new wording from its first request after the update, so its cached prefix is rebuilt once, as with any release that rewords a description. The tool list, names and arguments are unchanged.
- **Diffs keep lines that look like headers.** The changes sheet dropped every line starting with `--- ` or `+++ `, and `DiffLine` tinted them as headers, so a removed SQL or Lua `-- comment` vanished. `diffLineKinds` (core/designsystem `Diff.kt`) counts each hunk's old and new lines from its `@@ -a,b +c,d @@` header, so only lines outside every hunk can be file headers; `diffWithoutFileHeaders` drops just those (see [change tracking](change-tracking.md)).
- **Service names are checked, and services belong to a project.** A name is 1–64 of `A–Z a–z 0–9 . _ -`, not starting with a dot (`ServiceNames.problem`), checked before the user is asked. Services are keyed by project: a project chat's "web" and another project's "web" (or one started outside projects) are different services with their own log file. The agent's `linux_service_*` tools see and act on only their chat's scope; the app's screens list every service under its id (`projects/garden-app/web`). See [Linux health](linux-health.md#services-and-restarts).
- **Linux output is marked.** `linux_service_start`, `linux_service_list` and `linux_service_log` wrap what the service printed, and `git_inspect` wraps git's output, in `UntrustedContent` as `run_command` does: hidden characters and control sequences are removed and a closing tag is defused. A repository's commit messages and authors are anyone's text, so `git_inspect` now taints the run like `git log` through `run_command`, and like that command it counts as the workspace's own output for remembered approvals ([taint](taint.md)).
- **`search_files` strips hidden characters** from the lines it shows (matches and context), with the same note as `read_file`.
- **`search_files output=files` keeps the newest files.** It stopped at the first `max_results` matching files in path order and then sorted those by time, so newer files further down were dropped. It now searches the files newest first, so the files it lists are the newest that match.
- **Connected folders are refused before asking.** `linux_service_start` checks its `cwd` as `run_command` does, and `git_inspect` and `git_commit` refuse a repository or path in a connected folder in `precheck`, so the user isn't asked to approve a commit that can only fail (docs/design/connected-folders.md).
- **No fixed wait.** `linux_service_start` returns its first output after 4 s or as soon as the service exits, whichever comes first, with the exit code.
- **No phone check for a remote project.** The syntax check after an edit is skipped for a project linked to a machine (including one whose machine is gone): it builds there, with that machine's toolchain, and the phone's checker may be missing or another version.

### Skipped, and why

- **A `background` flag on `run_command`.** `linux_service_start` already starts a command in the background under a name, and `linux_service_log` reads its output, so the flag would only add a second way to do the same thing (the opposite of poka-yoke). Instead, when `run_command` times out, it now points to the service tools.
- **`rg` in Linux.** The in-process search skips ignored folders and is quick on projects of phone size. `rg` would add a proot start-up of about half a second to every search, use Rust's regex dialect instead of the Java one the tool describes, and depend on Linux being installed. It isn't worth it until searches are slow in practice.

## Third round: reviewing changes and the repository's instructions (#455)

- **The diff before the change.** With Ask on `edit_file`, `multi_edit` or `write_file`, the approval card shows the unified diff the call would make, computed with the same matching the edit uses (lenient tiers and the exact-only rule for a changed file included), and says so when an edit wouldn't match. Nothing is written to show it. See [change tracking](change-tracking.md#before-the-change-the-diff-on-the-approval-card).
- **AGENTS.md and CLAUDE.md are loaded.** Item 9 above, the instruction files: a project chat's prompt now carries the AGENTS.md (or else CLAUDE.md) at the root of the project's folder, read when the chat starts, cut to about 12 KB and the model's instructions budget, and marked as the repository's text. `project_info` still names it, and every other instruction file. See [projects](projects.md#the-repositorys-agentsmd).

## Fourth round: undoing a file, and pull requests

The everyday-use research (docs/research/coding-and-everyday-2026-12.md, item 11, "Git flow") found two gaps: no way to put one file back to its committed state, and no pull-request tool. Both are discovery-only (`GitTools`, core/model, in `ToolDiscovery.DISCOVERY_ONLY`): chats made before them keep their tool lists, and they join existing groups without changing any wording, so no chat's cached prefix changes. In find_tools' description `git_restore_file` joins "Linux services and git commits" and the PR tools join "GitHub". On the OpenAI Responses route they sit in the `git` and `github` namespaces, and are left out of the tool count in each namespace's one-line description. With the GitHub MCP server chosen for a chat ([MCP-first](mcp-connectors.md)), the PR tools are left out along with the other `github_*` tools.

**`git_restore_file`** (WRITE / Ask, capability LOCAL, the Linux group and accent, the terminal panel). The follow-up first called it `git_checkout_file`. The new name follows `git_inspect` and `git_commit`, and git's own `git restore`.

- **What it does.** It puts one file back to HEAD, as `git restore --source=HEAD --staged --worktree` does, so the staged changes go as well. A deleted file comes back. Only one file at a time: a folder, the repository itself, a file that isn't in HEAD (new or untracked; the error points to `delete_path`), a folder that isn't a repository and a repository with no commits are each refused in `precheck`, before the user is asked. Paths resolve through the workspace, so they can't leave the project, and git runs with `--literal-pathspecs`, so `*.txt` names a file called `*.txt` and nothing else.
- **Same hardening as `git_commit`.** `GIT_PRELUDE` refuses a repository whose own config names a filter program. It also sets `safe.directory`, `core.fsmonitor=false` and `core.hooksPath=/dev/null`.
- **The approval card shows what gets thrown away.** `preview` runs `git diff -R HEAD -- <file>` (no external diff, no textconv), which is the working file going back to HEAD, staged changes included. The card shows it in the edit tools' `FileDiffRows`: lines from the first hunk on, hidden characters removed; the card draws at most 200, each up to 400 characters, and Show all opens the rest. A deleted file shows as a new file. Other cases get one line each: a file with only staged changes ("would leave every line as it is"), a binary file, a diff over 400,000 characters, and a file git can't diff.
- **Recorded and undoable like an edit.** Before git runs, what's there now goes to the workspace trash (`Workspace.backup`, `OVERWRITTEN`). The change goes to the `ChangeRecorder` with the trash entry, so the turn's changes card lists it ("Restored to the last commit" in the edit history), and Undo, Undo all and Rewind here put the file back (`Rewind.TRACKED_FILE_TOOLS`). Undo restores the working file, not what was staged. If the chat later edits the file, `FileReads` sees the new contents: `edit_file` then needs an exact match, and `write_file` needs a fresh read.
- **Remote projects.** git stays on the phone ([remote execution](remote-execution.md)), so the restore runs there like `git_commit` does, and the file reaches the machine at the next sync. A repository in a connected folder is refused before asking, as with the other git tools.
- **Who can use it.** The Coder helper, which also has `git_commit`. It counts as work for BEFORE_FINISH project rules, and skills declare it as `files.write`.

**`github_create_pr`** (NETWORK / Ask, capability OUTWARD) and **`github_pr`** (NETWORK / Allow, capability READ), in `GitHub.kt` (core/integrations). Both use the vault's `integration-github` token, as the issue tools do, and the token never reaches the model. They follow GitHub's REST reference, read 2026-12-07 ([pulls](https://docs.github.com/en/rest/pulls/pulls), [check runs](https://docs.github.com/en/rest/checks/runs), [commit statuses](https://docs.github.com/en/rest/commits/statuses), API version `2026-03-10`, which is still the newest).

- **Opening a pull request.** `POST /repos/{owner}/{repo}/pulls` with `title`, `head`, `base`, an optional `body` and `draft`. `head` and `base` must be branch names (`owner:branch` for a fork's branch). Anything that could add a path segment, an option or a query is refused before a request is sent, as is a head equal to its base. The approval card reads "Open pull request “Fix login” in me/app: fix-login → main", and the body is under Details.
- **Pushing.** Locus has no push tool, and `git_commit` never pushes. `git_inspect`'s description already says to push with `run_command`, and only when the user asks. A pull request needs its head branch on GitHub, so the tool's description says the branch has to be pushed first. GitHub's 422 errors are spelled out (`errors[]` messages, or a field and code such as "head invalid") and come with what to do next: push the branch first (ask the user, or use `run_command` if they ask for it), commit and push when there's "No commits between", or look at the existing pull request with `github_pr` when "A pull request already exists". This change adds no git push.
- **Watching one.** `github_pr` without a number lists pull requests (draft, open, merged or closed, head → base, author). With a number it shows one: its state, branches, size, and whether GitHub can merge it. `mergeable: null` means GitHub is still working that out, and the result says to ask again shortly. It also lists the checks on the head commit, from both the check runs and the commit statuses, with a tally ("1 failed, 1 running, 2 passed") and one line per check. If the token can't read checks or statuses, the result says so and still shows the pull request. Closed and merged pull requests skip the checks.
- **Outside text.** Titles, descriptions and check names are anyone's text. `github_pr` wraps its output in `UntrustedContent`, and it is a taint source like `github_issues` ([taint](taint.md)).
- **Token permissions.** A fine-grained token needs Pull requests: read and write to open pull requests. To see checks it also needs Commit statuses: read, and read access to checks. GitHub's REST pages for those endpoints don't name a fine-grained permission, so a token that lacks it gets the "couldn't be read" line and no error. Settings → Integrations → GitHub now says the integration covers pull requests and their checks.

Tests: `GitRestoreFileTest` (core/data) runs real git through the host shell. It covers a staged and changed file, a deleted file, the refusals, a repository that names a filter, the card's diff, and the change record with its undo. `GitHubPullRequestTest` (core/integrations) covers the request, the 422 hints, branch checks, the missing token, checks that can't be read, the list, discovery and MCP-first. `ChangeLabelsTest` covers the edit history's label.

## Follow-ups (ranked)

1. **A ranked repo map.** Rank symbols by how often they're referenced (PageRank, as Aider does) to fit a token budget, instead of the alphabetical outline of each file.
2. **Project checks after edits.** Run a project's own linter (`eslint`, `ruff`) when the project has one. That means running the project's tools, so it needs Ask or a setting.
3. **Read state that survives a restart**, if re-reading after a restart turns out to cost too much.
4. **ripgrep in Linux**, if searches are slow on large trees in practice.
5. **Pushing a branch from Locus**, with the same hardening as `git_commit` and the user's own credentials, if asking the user to push before a pull request proves to be friction. `git_restore_file` and the PR tools (fourth round, above) are done.

# Scoped remembered approvals

Status: shipped in 0.1.5. Code: `core/agent/.../RememberedApprovals.kt` (`ApprovalScopes`, `ApprovalMemory`, `ApprovalAnswer`, `RememberOffer`), `core/agent/.../CommandSafety.kt`, `AgentLoop.authorizeAndRun`, `core/model/.../RememberedApproval.kt`, `PolicySeal` in `core/model/.../Integrity.kt`, `core/data/.../agent/ChatApprovalMemory.kt`, the approval card in `feature/chat/.../ChatScreen.kt`, and Settings → Permissions → Remembered in `feature/settings/.../PermissionsSettings.kt`. Tests: `CommandSafetyTest`, `ApprovalScopesTest`, `RememberedApprovalsTest`, `RememberedApprovalSealTest`, `SealedSettingsStoreTest`, `ChatApprovalMemoryTest`, `RememberedApprovalsInChatsTest` (typical calls in real chats, end to end), `RememberedRowsTest`.

## The problem

A tool set to Ask asks every time. In a long task that means the same card again and again: `./gradlew test` after each edit, another file written in `src/`, another page on the same documentation site. People then set the whole tool to Allow, which is far broader than what they meant ("tests are fine", not "any command is fine").

## What others do (researched 2026-11-02)

**Claude Code.** Permission rules have the form `Tool` or `Tool(specifier)`: `Bash(npm run test *)`, `Read(./src/**)`, `Edit(src/**)`, `WebFetch(domain:example.com)` ([permissions](https://code.claude.com/docs/en/permissions)).
- The prompt's "Yes, and don't ask again for …" saves a rule. For Bash and WebFetch it lasts permanently, per repository and per command or domain. For file edits it lasts until the session ends. Saved rules go to `.claude/settings.local.json` in the repository.
- A "don't ask again" option is only offered when the prompt can show everything the rule would allow. Otherwise only a one-time approval is offered.
- Rules are evaluated deny first, then ask, then allow, and the first match decides. Specificity doesn't change the order: a broad deny beats a narrow allow.
- Bash prefix rules match on word boundaries: `Bash(ls *)` matches `ls -la`, not `lsof`. Compound commands (`&&`, `||`, `;`, `|`, `&`, newlines) need every part allowed. Approving one saves a rule per part, never the whole string.
- The docs warn that "Bash permission patterns that try to constrain command arguments are fragile" and "not a security boundary". Their example is `curl` reached through variables, redirects, `sh -c` or full paths. They recommend scoping network access by domain (`WebFetch(domain:…)`) instead.

**OpenAI Codex.** Approval policies (`on-request`, `never`, a granular policy) sit on top of sandbox modes: `read-only`, `workspace-write` (the default, with no network) and `danger-full-access` ([approvals and security](https://learn.chatgpt.com/docs/agent-approvals-security)).
- Remembered commands are `prefix_rule(pattern=[…], decision="allow"|"prompt"|"forbidden")` in `~/.codex/rules/*.rules`. The TUI writes one when you allow-list a command ([rules](https://learn.chatgpt.com/docs/agent-configuration/rules)).
- The most restrictive decision wins: forbidden, then prompt, then allow.
- A shell script made only of plain words joined by `&&`, `||`, `;` or `|` is split, and each command is checked on its own. Anything with redirection, substitution, variables, wildcards or control flow is treated as one opaque command. That way "dangerous commands [can't be] smuggled in alongside safe ones".
- The docs ask you to "review the suggested prefix carefully". They document no expiry.

**How they treat arguments that run a program (researched 2026-11-02, after the #109 review).** A word prefix alone doesn't make a rule safe: many harmless tools have options that run another program.
- Claude Code's own matching table shows `Bash(git * main)` matching `git -c core.fsmonitor=<script> diff main`, and its rule-limits table lists `git -c push.default=current push` and `git 'push'` as forms a `git push` rule doesn't catch ([permissions](https://code.claude.com/docs/en/permissions)).
  - A prefix rule can't auto-approve exec wrappers (`watch`, `setsid`, `ionice`, `flock`) or `find` with `-exec`, `-delete`, `-fprint` or `-files0-from`.
  - Its read-only commands prompt on an unquoted glob for tools with write- or exec-capable flags (`find`, `sort`, `sed`, `git`), "because the glob could expand to a flag like `-delete`".
  - It strips `timeout`, `time`, `nice`, `nohup`, `stdbuf` and bare `xargs` before matching, so a rule for the inner command applies. Locus is stricter and never matches a wrapped command at all.
- Codex's prefix rules (`prefix_rule`) are pure token prefixes with no argument checks ([execpolicy README](https://github.com/openai/codex/blob/ba0d0e1f74ee0f41c27ef24b37ed5fc030b487e7/codex-rs/execpolicy/README.md)); Codex leans on its sandbox for the rest. Its unsandboxed "known safe" list is an allowlist with per-tool refusals ([is_safe_command.rs, rust-v0.100.0](https://github.com/openai/codex/blob/rust-v0.100.0/codex-rs/shell-command/src/command_safety/is_safe_command.rs)):
  - `git`: only `status`, `log`, `diff`, `show` and read-only `branch`. Any `-c`/`--config-env` is refused, because "global config overrides like `-c core.pager=...` can force git to execute arbitrary external commands", as are `--output`, `--ext-diff`, `--textconv`, `--exec` and `--paginate`.
  - `find`: refuses `-exec`, `-execdir`, `-ok`, `-okdir`, `-delete`, `-fls`, `-fprint`, `-fprint0`, `-fprintf`.
  - `rg`: refuses `--pre` and `--hostname-bin` (also as `--opt=value`), and `-z`/`--search-zip`.
  - `sed`: only `sed -n <N>p` / `<M,N>p` on a file. Everything else asks.
  - A quoted word such as `'git status'` is a program named `git status`, not git.

**Browsers and Android.**
- Chrome's one-time permissions are revoked "once you leave the site". Chrome's Safety Check also revokes permissions "from sites you don't visit anymore" ([Google, Sept 2024](https://blog.google/products/chrome/google-chrome-safety-update-september-2024/)). Chromium's threshold looks like 60 days of disuse (`kUnusedSitePermissionsRevocationThreshold`), but we couldn't confirm that figure from an official page.
- Firefox's "Remember this decision" saves a choice per site. Private windows only grant temporary permissions ([Mozilla support](https://support.mozilla.org/en-US/kb/how-manage-your-camera-and-microphone-permissions), [bug 1142123](https://bugzilla.mozilla.org/show_bug.cgi?id=1142123)).
- Android 11 added "Only this time" ([permissions](https://developer.android.com/training/permissions/requesting)). It also resets the runtime permissions of apps left unused "for a few months" ([app hibernation](https://developer.android.com/topic/performance/app-hibernation)).

**Lessons we took:**
1. Deny always wins, and a remembered allow never carves an exception out of a restriction.
2. Remember a scope the user can see on the card, on a stable entity (site, folder, recipient), and don't try to constrain arguments.
3. Command prefixes are word-based. Compound and expanding commands are never remembered. What follows the prefix is checked strictly, because options like `git -c`, pagers and `--to-command` turn a harmless tool into a program launcher.
4. Offer a short tier (this chat) as well as a long one.
5. Long-lived grants expire, and they're listed somewhere the user can revoke them.

## The design

### Choices on the card

Place and look chosen by the owner from pictures, 2026-12-30; what may be remembered, and for how long, didn't change. (Before, a split button `Allow | ▾` had the wider allows in a menu.)

When a call can be remembered, the card asks how long to allow it, in one row over Deny and Allow (`ChoiceRow`; at a large font it's one row that opens):

- **Once.** This call. Every new request starts with it, whatever was chosen on the last one; the choice itself is never remembered.
- **This chat.** The rule applies in this chat only and is deleted with the chat.
- **Always.** The rule applies in every chat of the same project (or every chat outside projects, for one made outside them) for 30 days. Not there where only this chat is safe (a file at the top of the workspace).
- **This task**, when only the address gates asked ([taint.md](taint.md), "Allowing a site for the rest of a task"): this host for the rest of the task. Kept in the running task's memory only.

The line over the row names what the chosen one allows ("Always allow `npm test …`"), and for Always a second line says where and how long ("For 30 days, in every chat of garden-app"), so it's read before the button, which then says **Always allow**, is tapped. Choosing allows nothing yet, and the button counts only while that line is in view ([approvals-waiting.md](approvals-waiting.md#what-the-card-says)). A project whose folder has more than a plain name is "this project" there.

Only the choices that apply are there (`answerChoices`); with none, the row is gone. A card that can't be answered (expired) has no Allow or Deny. A long press on Deny denies with a reason. Deny and Allow stand side by side at every font size. Where nothing can be remembered, Details say why (`rememberNote`).

For TalkBack the row is a group of radio buttons; the card's title offers the answers as actions, each with its scope.

A call with a `command` argument (`run_command`, `ssh_exec` and the like) shows the command on the card as sent, in the code font, selectable and whole. The bold line above it then asks "Run this command?" (or "Run this command on pi?") instead of repeating it ([what the card says](approvals-waiting.md#what-the-card-says)).

Details says in words where the call runs and why it asks ([what the card says](approvals-waiting.md#what-the-card-says)), then shows the arguments those words leave out pretty-printed, the first 3,000 characters in place (`shownArguments`, `ApprovalArguments.kt`). Past that it never cuts silently (#682): a line says how many more characters aren't shown ("1,234 more characters not shown", plural-aware), and **Show all** opens the whole arguments in a sheet that scrolls, selectable, so a second command at the end of a long argument is in view before the user answers. The sheet draws them as a lazy list of pieces of at most 2,000 characters (`argumentChunks`), each ending at a line end when one falls in its second half and never inside an emoji, so arguments of hundreds of kilobytes don't lay out as one block (#687). Line heights aren't trimmed, so where two pieces meet looks like any other line break. Each piece is selectable on its own and TalkBack reads them in order; **Copy** in the sheet's header puts the whole text on the clipboard, marked sensitive (arguments can hold a secret), and shows Copied for a moment. Text too large for the clipboard isn't copied and Copied doesn't show; the pieces can still be selected. The same Details is in the chat's card, Needs you's proposals, the voice screen's card and the browser's Details sheet.

The card and the "Remembered" list both show the scope. A command is set in the code font there (`InlineCode` in core/designsystem), never in literal backticks; sentences that also reach the notification, voice and Telegram quote it instead ("always allow “./gradlew test …”"). Notification actions stay Allow and Deny: a "don't ask again" choice should be made with its scope in view, so it's only on the card.

### Scopes (`ApprovalScopes.derive`)

A rule covers **one tool** and one scope taken from the call's arguments:

| Tools | Scope | Notes |
|---|---|---|
| `fetch_url` | method + origin, e.g. `GET https://api.github.com` | allowing GETs doesn't allow POSTs |
| `web_read`, `browser_open`, `device_open_url` | origin: scheme, host, port | as browsers scope site permissions; never with `user:pass@` in the URL; only http(s) |
| `write_file`, `edit_file`, `multi_edit`, `make_directory`, `copy_path` (destination) | the file's folder, relative to the workspace or project | covers that folder and below; never absolute paths, `~`, `..`, `.git` or `.locus`; a file at the top offers "in this chat" only, since the folder would be the whole workspace |
| `device_email`, `device_sms` | exactly one address or number | several recipients are never remembered |
| `run_command` | a prefix of up to three plain words, e.g. `./gradlew test` | only in `/workspace` or a folder inside it (below); never a dangerous command (below) |
| `mcp_call` | one connector tool with exactly the values of the call | only for tools that read or plainly add; see [below](#a-connector-call-with-exactly-these-values) |

Deleting and moving files, `email_send`, deploys, SSH, other connector calls and everything else have no scope and can't be remembered. `email_send` always confirms because it sends real mail from the agent's own mailbox.

### A connector call with exactly these values

Code: `McpExactCalls` (core/data, `mcp/`), `ExactCall` (core/model), `AgentLoop.onlyItsOwn`. Tests: `McpExactCallsTest`, and the last five tests of `RememberedApprovalsTest`.

Locus can't know what a connector's arguments mean, so no part of them is a safe scope: "any issue in this repository" would need to know which argument is the repository, and a server could change that. What can be remembered is the whole call. A rule (`ApprovalScopeKind.VALUE`) holds:

- the connector's id, and a digest of its address, sign-in and command, so another server under the same id isn't covered;
- the tool's name and the hash of its approved definition ([tool pinning](mcp-connectors.md)): name, description, arguments and hints. A server that changes any of them has another tool, and Locus asks again, also after the user approves the change;
- every argument, with the keys sorted. One more, one fewer, other capitals, or `1` in place of `"1"` is another call.

**The one confirmation a rule may answer.** A connector tool that writes asks through `mustConfirm`, which no rule answers for any other tool. This kind may, because nothing about the call can differ from what the user saw. It only does so where that question is the whole reason the call asks (`onlyItsOwn`). Outside content in the chat, private data, a skill's limits, a workflow's approval point and a call rebuilt from broken text each add their own reason, and then the user is asked as before and no rule is offered. A connector's replies and its tool list are outside content themselves, so in practice a rule spares the question for a call early in a chat ("add milk to the list", "turn on the lamp"), not in the middle of a long one.

**What is never offered** (`McpExactCalls.allowed`, `scope`):

- a tool that may delete, by its hints or its name, one whose server gives no hints, and one the server doesn't list;
- a tool whose name has no harmless verb as a word of its own. The list is short: get, list, read, search, find, fetch, show, view, describe, and add, append, create, insert, log, save, set, update, turn;
- a tool with anything in its name that says it pays, orders, books, sends, publishes, tells other people, gives access, deploys or runs something (`create_invoice`, `add_comment`, `create_event`, `create_issue`), also one that says it only reads. Locus's own tools for those ask every time, so a connector's do too. The parts of words looked for are wide on purpose: a harmless tool caught by one only asks each time;
- what a home's locks, doors and alarms do, and what the user set to always confirm ([integrations](integrations.md));
- values the card can't show as they are: over 300 characters, with characters nobody can see, or holding one of the connector's keys;
- a call with anything in it beside the connector, the tool and the arguments.

The card's line and Settings → Permissions → Remembered both show the values in full. Changing a connector's key, signing in again, updating or removing it drops its rules (`McpToolPinStore.forgetCalls`), since another account may be behind it. Renewing a sign-in the server refused keeps them: it is the same account. When a reviewer looked at the call first, the tool is compared with the rule once more right before it runs.

### Dangerous commands (`CommandSafety`)

A command is never remembered, and never matched by a rule, when any of these hold:

- **It's more than one plain command.** Locus refuses `; & | \` $ > < ( ) { } \ !` and newlines anywhere, and a leading `VAR=value`. This rules out `curl … | sh`, `make && rm -rf .`, `$(…)` and redirects. Only the shapes in "Where a command runs" below are peeled off first.
- **It's a command that is never remembered, whatever its arguments:**
  - privilege: `sudo`, `su`, `doas`, `pkexec`;
  - deleting or wiping: `rm`, `shred`, `dd`, `truncate`, `mkfs*`;
  - ownership and modes: `chmod`, `chown`, `mount`;
  - shells and wrappers that run another program: `sh`, `bash`, `busybox`, `eval`, `exec`, `source`, `env`, `xargs`, `nohup`, `nice`, `timeout`, `time`, `stdbuf`, `watch`, `flock`, `strace` and similar;
  - inline-code languages whose program is the first argument: `sed` (its `e`, `w` and `r` commands) and `awk` (`system()`);
  - pagers and editors: `less`, `more`, `man`, `vi`, `vim`, `nano` (`!cmd`, `-P pager`);
  - network clients: `curl`, `wget`, `nc`, `ssh`, `scp`, `rsync` (`-e`);
  - process and system control: `kill`, `pkill`, `reboot`, `crontab`;
  - system package managers: `apk`, `apt`.
- **It's a subcommand that rewrites history, reaches outward, installs or runs a named tool:** `git push`, `git reset`, `git clean`, `git config`, `git rebase`, `git remote`, `git difftool`, `git mergetool`, `git bisect`, `npm publish`, `npm explore`, `pip install`, `cargo publish`, `gh api`, `docker run` and a few more.
- **It's an interpreter without a script.** `python3 -c …`, `node -e …`, `python -m …`, or `npx`, `make` or `python3` on their own.
- **It has a flag that forces or goes global:** `-f`, `--force`, `--hard`, `-g`, `--global`, `--system`, `find -delete`, `--no-preserve-root`.
- **It has an option that runs a program** (`CommandSafety.EXEC_OPTIONS`), in any spelling: `--opt=value`, `--opt value`, an abbreviation getopt and git accept (`--open-files`, `--to-com`), or a letter in a short bundle (`-nO`, `-xI`, tar's dashless `xI`):
  - `git`: `-c`, `--config-env`, `--open-files-in-pager`/`-O`, `--ext-diff`, `--textconv`, `--output`, `--exec`, `--paginate`, `--git-dir`, `--work-tree`, `--template`, `--upload-pack`;
  - `tar`: `--checkpoint-action`, `--to-command`, `--use-compress-program`/`-I`, `--info-script`/`-F`, `--new-volume-script`, `--rsh-command`, `--files-from`/`-T`;
  - `zip`: `-T`, `-TT`, `--unzip-command`; `rg`: `--pre`, `--hostname-bin`, `-z`; `find`: `-exec`, `-ok`, `-fprint*`, `-fls`; `sort`: `--compress-program`;
  - build tools: Gradle `-I`/`--init-script`, `-b`, `-c`, `-p`; npm `--script-shell`, `--node-options`, `--userconfig`, `-c`; `go` `-exec`, `-toolexec`, `-vettool`; `cargo --config`, `-Z`; `make --eval`, `-E`, `-f`; `pytest -p`.
- **An argument points outside the workspace:** an absolute path, `~`, `..`, `=/…` or `host:/…`. A value written straight after `=` (`--target-directory=..`) or after a short option's letter counts too: `cp -t/usr/local/bin x` and `tar xzf a.tgz -C..` name a folder as surely as `-t /usr/local/bin` (#360). Any short option longer than its letter with `/`, `~` or `..` in it is refused, since a bundle (`-xvf/x`) can hide where its value starts, so `gcc -I/usr/include` asks too.
- **An option comes before the subcommand** of a tool with never-remembered subcommands (`git`, `npm`, `pip`, `docker`…). `git -C . push` reads as subcommand `.` word by word; which word is the subcommand depends on which options take a value, so Locus doesn't guess (#361). The same holds for fetching (under Taint below): `git -C . fetch` and `go -C sub get` count as fetching.

### Where a command runs (`ApprovalScopes.commandCall`)

Models rarely send a bare `npm test`. They write `cd app && npm test`, set `cwd` to `/workspace/app`, or add `2>&1 | tail -30`. Until this was added, none of these could be remembered, so a rule made for `npm test` almost never matched again. Claude Code treats a `cd` into a folder inside the working directory as read-only, lets `cd packages/api && ls` run when each part qualifies, and doesn't check `2>&1` since it names no file; it prompts for `cd` followed by `git`, because git runs the new folder's hooks ([permissions](https://code.claude.com/docs/en/permissions)). Codex lists `cd` as known-safe and splits plain `&&`, `||`, `;` and `|` chains, refusing redirections ([bash.rs](https://github.com/openai/codex/blob/rust-v0.100.0/codex-rs/shell-command/src/bash.rs)).

Locus now reads a call as one plain command plus the folder it runs in, peeling off only:

- a `cwd` of `/workspace` (with or without the slash), `.`, or a folder inside it (`/workspace/app`, `app`). In a project chat `/workspace` is the project's folder;
- one leading `cd <folder> &&`;
- one trailing `| tail` or `| head`, with at most a line count (`-n 30`, `-30`, `--lines=30`);
- one trailing `2>&1`.

The folder must be relative, without `..`, `~`, `$`, quotes or a leading `-`, and outside `.git` and `.locus`. What's left must pass every check in this section. `git` in another folder is refused, as in Claude Code. Anything more stays opaque: `cd a && cd b && …`, `| tail -f`, `| sh`, `> file`, a second `&&`.

A rule is still just the command prefix (`npm test`), and covers it in any such folder. That adds no power: the rule already runs whatever `/workspace`'s `package.json` says, and the agent can write any folder's. The folder must be plainly there, though. `RunCommand.indirectTarget` walks it with `Workspace.indirection`, as for folder rules. A folder that is, or goes through, a symbolic link (Linux could point `app` at `/`) gets no offer, isn't covered by a rule, and is checked again just before the command runs.

The same checks run when a rule is matched, so a rule for `git log` never covers `git log --output=/etc/x`. The list is deliberately broad: a false "dangerous" only means one more card.

### Matching is strict

A rule is not "anything that starts with these words". `CommandSafety.matches` accepts a command only when:

1. it passes every check above, and contains no quote at all (a quoted word can hold `sh -c '…'` or `--open-files-in-pager="…"`);
2. its first words are exactly the rule's words (`./gradlew test` doesn't cover `./gradlew testDebug`, and `git log` doesn't cover `git -c core.pager=… log`);
3. every word after them is a plain token of letters, digits and `. _ / : + @ , % -`. That means no `=` option values (`-Dfoo=bar`, `--opt=…`), no globs (`*` could expand to a file named `--checkpoint-action=exec=sh`), no `$(`, backticks or other shell syntax;
4. options after the rule's words appear only for tools Locus has vetted (`OPTIONS_VETTED`): those with a known list of program-running options above, plain readers and file tools (`ls`, `cat`, `grep`, `diff`, `cp`…), and interpreters, whose options after the script go to the script. For any other tool, only plain non-option words may follow, so `gcc main.c -wrapper ./x` asks;
5. no word after them names a never-remembered program (`env`, `xargs`, `sh`…);
6. no word anywhere names a path in `.git` or `.locus` (`CommandSafety.protectedReason`), also as the value after `=` or glued to a short option (`-d.git/hooks`). The file tools refuse to write there and folder rules never cover them: a hook or `core.fsmonitor` in `.git` runs code, and `.locus` holds Locus's own state. Without this, a rule for `cp` covered `cp evil.sh .git/hooks/pre-commit` and one for `tar xzf a.tgz` covered `tar xzf a.tgz -C .git/hooks` (#379). Such a command isn't offered as a rule either, and the card says why. Reading there (`cat .git/config`) asks too, but its output isn't counted as fetched.

**git under a rule runs no repository code.** Plain `git` runs the repository's hooks (`commit`, `checkout`, `merge`…) and its `core.fsmonitor` program (on `status`, `diff`, `add`…), and an archive a remembered `tar` or `unzip` extracted, or `cp -r` of a folder, can bring a `.git` with either, which no word on the command line shows. So a `git` command a rule lets run without the user (alone, or cleared by the reviewer) runs as `git -c core.fsmonitor=false -c core.hooksPath=/dev/null …` (`ApprovalScopes.forRule`, called in `AgentLoop.authorizeAndRun`), the same switches the git inspection tools use (`GIT` in core/linux `CodingTools.kt`). The model's call in the transcript stays as it sent it, so the history and the prompt cache don't change. A git command the user approved on the card runs exactly as asked, hooks and all. Other settings that name a program (`diff.external`, filters, `gpg.program`, `core.sshCommand`) aren't switched off here; the git inspection tools refuse a repository whose own config names a filter.

This is an allowlist for what may follow a rule, with per-tool refusals for the vetted tools' options. It is closer to Codex's unsandboxed safe list than to its plain prefix rules, because Locus's Linux workspace has no per-command sandbox.

### Taint

**What counts as outside content here.** Taint lists `run_command` as a source because a command can print anything it fetched ([taint](taint.md)). Taken whole, that made remembered commands useless. The first command of a chat tainted the chat for good, because taint is read back from the history. After that, no command or folder was ever offered again unless the user had typed it, and a command rule never applied, not even to the command it was made for. For remembered approvals, and for taint's gate on commands that reach the network, which reads the same set ([taint](taint.md), "Commands that reach the network"; `RunTaint.outside`, `Taint.isLocalOutput`), the output of a local command doesn't count: one that runs in the workspace, names no path outside it (`cat /sdcard/x`, `git -C /tmp/x log` count), and doesn't positively reach the network by taint's reading (`LocalOutput`, `NetworkCommand.isLocal`, [taint](taint.md), "Commands that reach the network"), which knows `curl` to another machine, `w3m`, `dig`, `whois`, `openssl s_client`, `hg pull`, `npm install` and the like (#612). A command Locus can't read (`eval "$X"`, `python3 < x.py`) still asks in a tainted chat, but its output doesn't count here unless its text names a network client or a URL (#618). `npm test`, `./gradlew test` and `ls` print what the workspace's own files and programs produce, as a `read_file` of them returns. `read_file` is a source only for files Locus knows came from outside, and those Locus wrote itself after reading outside content don't count here either ([taint](taint.md), "Files from outside"). A project rule's output counts the same way (`RuleHooks.isLocal`). Their output still counts for every other taint gate, so `fetch_url` after a command asks as before.

Everything else still counts:
- network clients (`curl`, `wget`…);
- package runners (`npx`, `uvx`, `gh`…);
- installs and other fetching subcommands (`npm install`, `pip install`, `git clone`/`pull`/`fetch`, `go get`, `docker pull`…);
- any command with a URL in it;
- and anything that isn't one plain command.

This is a heuristic, not a boundary. A script that downloads something by itself (`python3 scrape.py`) isn't caught, just as a `read_file` of a file some program downloaded isn't. (One the browser downloaded or a connector sent is.) Locus errs towards counting a command as fetching.

`run_command` is a local tool, so taint doesn't make it ask by itself ([taint](taint.md)). A remembered command rule therefore gets one more check. Once the run has read outside content (a web page, mail, a Telegram message, an MCP result), a command rule never turns the Ask into an Allow: the user is asked. The card explains it, for example: "You chose to always allow “./gradlew test …”, but this task has read outside content (from web), so Locus asks before running commands that rule covers". The request carries the `TAINTED` flag, so voice and Telegram approvals treat it as needing a tap in the app. No new rule is offered on that card. Folder, site and recipient rules are unchanged: the tools they cover are already gated by taint where they could carry data out.

### Never remembered

A call gets no "don't ask again" choice, and no rule applies to it, when:

- **It must be confirmed.** The tool's `mustConfirm` gave a reason: a payment or other sensitive browser action, a URL carrying a lot of data, sending real email. The one exception is a [connector call with exactly the remembered values](#a-connector-call-with-exactly-these-values).
- **The reviewer had a say.** It was consulted and didn't clear the call (it said "ask", it was unavailable, or it had no request from the user to check against). A rule's call is still reviewed in "All changes" mode, and if the reviewer doesn't clear it, the user is asked without a remember option.
- **Taint made it ask** ([taint](taint.md)), or the run is tainted (by outside content as defined under Taint above) and the target came from untrusted content. In a run that has read outside content, a scope is only offered when the user named the target themselves: the host, folder, recipient or command prefix appears in what they typed, as a whole word or path part (`namesTarget`: "happy" doesn't name a folder `app`, "test" doesn't name a prefix `te`, "app.js" doesn't name `app`; "the app folder", "/sdcard/app" and "git status" for `git` do). Text another app sent or shared doesn't count as typed. A page can't talk Locus into remembering anything.
- **Something else made it ask:** a loaded skill's manifest, or a workflow's declared tools and approval points.
- **It leaves the phone.** For example, `run_command` in a project linked to an SSH machine.
- **Nobody can be asked.** Background and read-only runs, and helpers (sub-agents): their config carries no `ApprovalMemory`.

When a plain Ask card can't offer to remember (no "in this chat" or "Always allow" under Allow), one line on the card says why (`ApprovalRequest.rememberNote`): the command chains or runs elsewhere, the project asks for this tool every time, the path goes through a link, the call runs on another machine, or the chat has read outside content and the user didn't name the target. Nothing is added where something else made the call ask or the reviewer spoke, since the card already says why.

### Folders and symbolic links

A folder rule matches the call's path by name (`src/` covers `src/a/b.txt`), but the workspace tools act on the real, canonical file (`Workspace.resolve`). With `src/alias -> private/`, the name `src/alias/config.txt` is inside `src/`, while the write lands in `private/config.txt`. The same trick could reach `.git` (hooks run code) or `.locus`. So for a folder-scoped tool (`write_file`, `edit_file`, `multi_edit`, `make_directory`, and `copy_path`'s destination), `Tool.indirectTarget` → `Workspace.indirection`:

- walks the path from the chat's root (the project's folder in a project chat), one component at a time, and refuses it if any existing component is a symbolic link;
- then checks that the canonical file is exactly the named one, and that it isn't inside `.git` or `.locus`.

If the path is indirect, no folder rule covers the call and none is offered for it. The card says the path isn't plainly inside the remembered folder. For a call a folder rule did allow, the check runs again just before the tool executes, after the reviewer, if any. If the path now goes through a link, the call is refused (`POLICY_DENIED`) and the agent is told to ask. That narrows the window for swapping a folder for a link but can't close it: a program in Locus's Linux runs as the same user and could still race the write itself (see [linux isolation](linux-isolation.md)). The read-before-write rule (`precheck`) still applies to every write a rule allows.

### Evaluation and precedence

Remembered approvals are a policy-layer decision in `AgentLoop.authorizeAndRun`, made after every deterministic limit. The tool list and system prompt don't change, so cached prefixes stay valid. The order is:

1. The chat's and project's restrictions (`restrict`: mode, plan mode, tools switched off, connectors outside the project). A refusal here ends it.
2. Deny, and read-only (a read-only run denies everything that isn't an observation).
3. Forced confirmations, taint, skills and workflow escalations, which make the call ask.
4. **Remembered approvals.** Only when the policy is exactly Ask and nothing in step 3 applied (or only a connector tool's own question did, and the rule is for exactly this call), `ApprovalMemory.match` may turn the Ask into an Allow. The audit records `REMEMBERED_ALLOWED`, and the Activity screen shows "Remembered approval".
5. The reviewer, for what's left, exactly as for a tool set to Allow.

A rule can't widen a project's restriction. Where the chat's project sets the tool to Ask or Deny itself, no rule applies and none is offered (`ChatApprovalMemory.offers`). Rules are bound to the project they were made in, so one made outside projects never applies inside one, and the reverse.

### Storage and the seal

Both kinds of rule are stored in `AppSettings.rememberedApprovals` and covered by `PolicySeal`, which seals the id, tool, kind, value, project, chat, creation time and expiry of each rule:

- **"Always" rules** have `conversationId = null`.
- **"This chat" rules** have `conversationId` set. They live with the chat: deleting the chat deletes them (`ConversationRepository.delete`), and deleting a project deletes its rules.

They are kept in the sealed settings, not in the chat's database row, because the database is reachable through the same route the seal defends against ([linux isolation](linux-isolation.md)). A Linux program that adds, widens or extends a rule breaks the seal. Locus then falls back to `PolicySeal.restricted`, which keeps no remembered approvals at all, since each one allows something. Settings without rules seal exactly as before, so existing seals still match.

At most 200 rules are kept, oldest dropped first. Remembering the same scope again replaces the earlier rule, which also renews its expiry.

### Expiry

"Always" rules expire **30 days after they're made**. Browsers and Android expire unused grants after months of disuse: Chrome probably after 60 days, Android after "a few months". Claude Code and Codex rules don't expire at all.

We chose a fixed age, not disuse, and the shorter end of that range, for two reasons:
- These rules let an agent act (run, write, open), not just grant a passive capability.
- A fixed age needs no sealed write on every use.

Approving the same scope again renews it. "This chat" rules don't expire; they end with the chat.

### Revoke

Settings → Permissions → Remembered lists every live rule. Each row shows the tool and scope, whether it's for one chat or always, and the days left, with a Revoke button. Rules are read fresh for every call, so a revoke applies to the very next one. Revoke is at once, with Undo on the message after it ("Revoked. Locus will ask again."): putting the rule back is exact (same id, scope and expiry), so there's nothing to confirm.

## Deny with a reason

Built 2026-11-21 (the "Smaller" list of [feature opportunities](../research/feature-opportunities-2026-11.md)). Code: `ApprovalReply`, `DenyReason` (core/agent `DenyReason.kt`), `ApprovalGate.reply`, `AgentRunner.denyWithReason`, `DenyReasonSheet` and the card's Deny (core/ui `ApprovalCard.kt`).

A person denying a call could say no but not why; the AI reviewer could. Now the in-app card can carry a short reason ("Don't email them, use Slack") to the model.

- **On the card.** A tap on Deny denies at once, as before. A long press on Deny opens **Deny with a reason**: a sheet with what is being denied, one field (up to 300 characters, with a count) and Deny, off until something is typed. TalkBack offers it as Deny's long-press action. It is a long press only, with no extra button: the card is the one thing docked over the composer, and at a large font another row pushed it past the screen in the renders. Cancelling the sheet leaves the card waiting. The chat's card and the full-screen browser's card both have it; a helper's card in its parent chat too.
- **What the model reads.** The denied call's result is `The user declined this action and said: "<reason>"` and a line telling it to take that into account (change course as asked, or ask). With no reason it is exactly the old `The user declined this action. Ask them how they would like to proceed.`, so every existing request, and its prompt cache, is byte-identical (`DenyReasonTest`). The reason is cleaned (`DenyReason.clean`: hidden characters out, white space folded to single spaces, trimmed, cut to 300 characters without splitting a surrogate pair) and an empty one is a plain Deny.
- **It's the user's words.** Typed in Locus by the person answering the card, so it is read like a message they sent: no taint, no untrusted-content wrapper. It is in the transcript (and exports) as part of that tool result, and nowhere else; the audit log records the denial as before.
- **Only in the app.** Notifications, Telegram and voice mode answer plain Deny (`ApprovalGate.reply` defaults to `answer` with no reason). A reason needs a keyboard and a moment to think, and voice would have to tell a reason from an answer.
- **Helpers.** `SubagentBackend.requestReply` carries the reason from the parent chat's card to the helper's loop; an allowing answer is still a plain Allow for a helper (nothing is remembered from its card).

## Not done

- Notification actions only allow once.
- Helpers don't use their parent chat's rules yet.

Backups carry the rules with the rest of the settings. A restore brings them back only when the user turns on "Also restore these permissions" in its preview ([backup.md](backup.md), "Permissions in a backup"), and then seals them with this phone's key (`PolicyIntegrity.sealRestored`).

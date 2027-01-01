# Fix with a coding agent

Status: built 2026-12-17, not yet tried on a phone. Code: `FixRequest` (core/model), `FixDraft` and `FixWithAgent` (core/data, `fix/`), `FixWithAgentLinks`, `rememberFixWithAgent` and `FixWithAgentButton` (core/designsystem), `rememberFixWithAgentLinks` (app, `FixWithAgentHost.kt`), and the surfaces listed below.

When something in Locus's Linux or tooling fails, the screen that shows the failure offers **Fix with Codex** (the agent's name), or **Ask Locus to fix it** when no coding agent is ready. The tap opens a new chat with a draft in its box: what failed, the command, its exit code, the end of its output, a few facts about the phone's Linux, and the ask. The user reads it, edits it and sends it, or leaves it. The idea comes from TermFold 2.4.4's "repair agent" (market research 2026-12-17, candidate 10); the design is Locus's own.

## Rules

- **Never sent, never run.** The action only makes a chat and keeps the draft as that chat's unsent text (`ChatDrafts`, as if the user had typed it), then opens it (`ChatRoute(id)`, no draft in the back stack). Nothing is sent to a model or an agent and no command runs until the user taps Send. Both chats read the same draft, so the user's edits survive switching. A second tap while the chat is being made does nothing.
- **Secrets never reach the draft.** Every piece taken from the failure (what failed, the command, the output, the package names) is first cleaned (colours and other escapes out, so a coloured token reads as one word), then scrubbed, then cut: Linux's `OutputRedactor` (values handed to local MCP servers that still run), `SecretScrubber` with the vault's values (`SecretStore.valuesForScrubbing`) and every credential shape it knows (`Bearer …`, `x-api-key`, `sk-…`, GitHub, Slack, Google, Telegram, Hugging Face, Groq and GitLab tokens, JWTs, AWS key ids, private key blocks), then `FixDraft.maskFlags` for the forms those labels miss: a value after a credential-named flag (`--api-key abc`, `--token=abc`) or assignment (`GH_TOKEN=abc`); words in prose ("invalid token") are left alone. Scrubbing before the cut means a credential the cut would have split is replaced whole. Sources that cut before their own scrub start at a whole line: a server's stderr tail (`StderrTail`) and a service's log (read twice, and its first line dropped when the file is longer than what was read).
- **Vault unreadable.** When the vault can't be read (locked, or its key is gone), a service's log and a server's stderr are left out and the draft says why (`data_fix_withheld`); the command still goes through the shape scrubs. Other output (an install's, apk's, the user's own terminal selection) stays, scrubbed by shape. A value that was encoded first isn't caught: a guard, not a guarantee, as everywhere else `SecretScrubber` runs.
- **Only what the screen showed.** The output is what the failing screen already had (the install's output, apk's last lines, the server's stderr, the selected terminal text) or, for a crashed service, Locus's own copy of its log. No file contents, no environment values, no chat history.
- **Trimmed.** Colours and other escapes go, a line rewritten with carriage returns keeps its last state, then the last 60 lines within 4,000 characters, cut at a line, with "…" first when something was left out (`FixDraft.tail`). A command over 600 characters (an install script) is cut after a line. Code blocks use a fence longer than any backtick run in the text.

- **The log isn't the user's words.** They send the draft as their message, so its code blocks are left out (`DraftLogs`, which knows the draft by its log's `text` block) wherever Locus goes by what the user typed: the reviewer's trusted messages and the sites they named. The model and the agent still read the whole message.

## Who it goes to

`FixWithAgent.choose`:

1. A failure of Linux itself (setup, repair, reinstall, an update; `FixWithAgent.LOCUS_ONLY`), or Linux not installed: Locus's own chat, since an agent runs in that Linux. The label says "Ask Locus to fix it" there (`FixWithAgentLinks.locusFor`).
2. The agent of the newest agent chat **on the phone** whose agent is **Ready** or **Running** (installed and signed in). Chats over SSH don't count: the failure is in the phone's Linux.
3. Else the first agent that is Ready on the phone, in the catalog's order.
4. Else Locus's own chat.

A new Locus chat is made (`ConversationRepository.create` with the default model) and, with an agent picked, turned into that agent's chat in place (`ExternalAgents.adopt`, phone, whole workspace). So the user can switch before sending, either way: an adopted empty chat offers **Use Locus instead**, and a Locus chat's model sheet has the Coding agents tab; the draft follows both ways (`ChatDrafts`). If the agent can't take the chat (it was removed meanwhile), it stays Locus's and a message says so. The label follows `FixWithAgent.target` (collected from app start, so it doesn't flick from Locus to the agent), refreshed (at most once a minute) when an action shows.

## The draft

In the app's language (`data_fix_*`), for example:

```
Something failed in Locus's Linux on my phone.

What failed: Couldn't install Codex
Command: `npm install -g …`
Exit code: 1

Last lines of output:
(the scrubbed, trimmed output in a code block)

Environment:
- Alpine Linux 3.24.3 (aarch64, proot)
- Android 15
- Locus 0.2.3
- Installing: @openai/codex@…

Please find out why it failed and fix it. Tell me what you'll change before you change it, and ask before you delete or reinstall anything.
```

Alpine's version is given only when Linux is installed. The CPU is Android's first ABI as `uname -m` says it. The agent's packages and versions are named only for a coding agent's own install.

## Surfaces

| Where | When | What it hands over |
|---|---|---|
| Install sheet (Agents, the model sheet, a chat's dock) | a coding agent's install failed | the failed step's command, the script's exit code (`AgentInstall.exitCode`), the install output, the agent |
| Workspace → Linux card | Linux couldn't be installed | the card's reason |
| Workspace → Linux card | the error after adding tools, a repair or an update | with tools that failed: `apk add` for them and each one's reason and apk's last lines; else the error |
| Library → Connectors, a local MCP server | it didn't start or stopped | its command line (arguments quoted, never its environment's values), the exit code when the reason has one, the end of its stderr |
| Linux health → Services | a service crashed | its command, exit code, and its log, read when the draft is made |
| Terminal | text selected (the ⋮ menu, or the selection's More… menu) | the selection, with the tab's exit status when its shell has ended |

Not offered: failures inside a chat (a command the agent ran, a project rule's check, a verification), where the model already sees the output and can be asked in place; and the Linux card while an operation runs. Each surface shows the action only where the app provides it (`ProvideFixWithAgent` at the app root); previews and tests without it show nothing. Screenshot renders provide a ready agent ("Codex").

## Tests

`FixDraftTest` (what goes in and what's left out, translated words, trimming by lines and characters, escapes and progress lines, fences, a multi-line and a long command, tokens and keys in the log, command and title, a vault value the cut would have split, a token in colour, flag values, output withheld), `StderrTailTest` (a whole first line), `FixWithAgentTest` (the choice of agent: last used, not ready, SSH, none; ABI names; a Locus chat with the scrubbed draft and no message; an agent's chat with nothing in its transcript; an agent that can't take it; a service's draft; the draft as the chat's own unsent text; the vault unreadable; Linux's own failures), `FixWithAgentButtonTest` (labels, Locus for Linux's own failures, hidden without the app, the request read on the tap and handed over once), `LocalMcpFixTest` (a failed server's request, none for a running one), `LinuxFixTest` (the Linux card's, a service's and the terminal's requests), `InstallFixTest`. Renders: `fix-with-agent` (core/designsystem), `agents-install-failed`, `linux-health-problems`, `library-local-mcp-failed`.

## Phone checklist

- Make an agent install fail (airplane mode), tap Fix with …: a new chat with the draft, nothing sent; Use Locus instead keeps the draft.
- With no agent signed in, the label says Ask Locus to fix it and opens Locus's chat.
- A local MCP server with a key in its environment that prints the key on failure: the draft shows `[secret]`.
- A locked app opens the new chat behind the lock as any chat.

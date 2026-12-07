# External agents: Claude, Codex, Gemini and others in a Locus chat

Status: designed and built 2026-12-07 (v1). Code: `core/data/.../acp/` (the ACP client, the catalog, sessions, launchers, files), `core/data/.../agent/ExternalRuns.kt` (foreground service), `core/database/.../ExternalAgentChats.kt` (database version 22), and the UI in `feature/chat/.../agents/`. Research: [comparable apps](../research/comparable-apps.md#termfold-added-2026-12-07).

Coding agents such as Claude Code, Codex and Gemini CLI have their own tools, prompts and sign-ins. Many of them speak the [Agent Client Protocol](https://agentclientprotocol.com) (ACP): a client starts the agent as a program and talks JSON-RPC to it over its stdin and stdout. Locus is such a client. It can run an agent in two places:

1. **On the phone,** in Locus's own Linux (Alpine under proot), in a project's folder.
2. **On the user's machine,** over the SSH connection a project is already [linked to](remote-execution.md), in the project's folder there.

SSH works even when the agent can't run under proot, so it's the way out when the phone can't run an agent.

An external agent's chat is a separate kind of chat. Locus's own agent, its system prompt and its tool list don't change, so its prompt cache doesn't either; nothing from an external chat goes into Locus's prompts (the chats are hidden from the chat list, search, history and the "recent chats" context).

## The agents

The built-in list was checked against each agent's own docs and the [ACP registry](https://github.com/agentclientprotocol/registry) (commit `1383681b`, 2026-12-06; Apache-2.0). Versions and checksums are the registry's.

| Agent | Command | On the phone | Sign-in |
|---|---|---|---|
| Claude | `claude-agent-acp` ([adapter](https://github.com/agentclientprotocol/claude-agent-acp)) | registry's `linux-aarch64-musl` build, v0.115.0, after `apk add bash curl libgcc libstdc++ ripgrep` (its README: "On Alpine install libgcc and libstdc++") | `claude-agent-acp --cli auth login --claudeai` (the adapter's terminal sign-in) |
| Codex | `codex-acp` ([adapter](https://github.com/agentclientprotocol/codex-acp)) | `npm install -g @agentclientprotocol/codex-acp` with Alpine's `nodejs npm` | through ACP: the agent offers ChatGPT sign-in or an API key it reads itself |
| Gemini CLI | `gemini --acp` ([repo](https://github.com/google-gemini/gemini-cli)) | `npm install -g @google/gemini-cli` | run `gemini` once |
| OpenCode | `opencode acp` ([docs](https://opencode.ai/docs/acp/)) | registry's `linux-arm64-musl` build, v2.4.5 | `opencode auth login` |
| Kiro CLI | `kiro-cli acp` ([docs](https://kiro.dev/docs/cli/acp/)) | registry's musl zip, v3.8.2 | `kiro-cli login` |
| GitHub Copilot CLI | `copilot --acp` ([docs](https://docs.github.com/en/copilot/reference/copilot-cli-reference/acp-server)) | `npm install -g @github/copilot` | run `copilot`, then `/login` |
| Antigravity | `agy acp` ([docs](https://antigravity.google/docs/ide/extensions)) | no build for musl: on a machine over SSH only | in the desktop app |
| Custom agent | any command the user types | as typed | the agent's own |

Downloads are checked against the registry's SHA-256 before they're unpacked (`sha256sum -c`); a mismatch stops the install. Claude Code and OpenCode are built with Bun, which under proot on some Android versions dies with "Bad system call" (seccomp). That isn't something Locus can fix from outside, so the chat says so and points to SSH; those two are marked as at risk on the phone.

Over SSH Locus doesn't install anything: each agent shows the install command from its docs to run on the machine.

### Logos

Each agent is shown with its own logo, from the ACP registry's `icon.svg` for it (16×16, one colour `currentColor`): [Claude](https://github.com/agentclientprotocol/registry/blob/1383681b/claude-acp/icon.svg), [Codex](https://github.com/agentclientprotocol/registry/blob/1383681b/codex-acp/icon.svg), [Gemini](https://github.com/agentclientprotocol/registry/blob/1383681b/gemini/icon.svg), [OpenCode](https://github.com/agentclientprotocol/registry/blob/1383681b/opencode/icon.svg), [Kiro](https://github.com/agentclientprotocol/registry/blob/1383681b/kiro/icon.svg), [GitHub Copilot](https://github.com/agentclientprotocol/registry/blob/1383681b/github-copilot-cli/icon.svg), [Antigravity](https://github.com/agentclientprotocol/registry/blob/1383681b/antigravity-acp/icon.svg). They're converted path for path into vector drawables in the design system (`core/designsystem/src/main/res/drawable/logo_agent_*.xml`, listed in its `NOTICE.md`) and, being one-colour marks, drawn in the theme's text colour so they show in light and dark. A custom agent gets a design-system icon. The marks belong to their owners and are used only to identify their products.

## Protocol

ACP v1, written by hand (no SDK: the Kotlin SDK would bring new dependencies). The client sends `protocolVersion: 1`, the integer the [initialization page](https://agentclientprotocol.com/protocol/v1/initialization) defines for v1, and refuses an agent that answers with another version. Checked against `schema/v1/schema.json` and `meta.json` at release [`schema-v1.35.0`](https://github.com/agentclientprotocol/agent-client-protocol/releases) (2026-11-23).

- **Transport:** JSON-RPC 2.0, one message per line, UTF-8 (`AcpTransport`). Lines that aren't JSON (an agent's stray log output) are skipped and counted. A line over 16 MB is dropped. The last 4,000 characters of stderr are kept for error messages.
- **Agent methods Locus calls:** `initialize`, `authenticate`, `session/new` (with the folder as `cwd`, no MCP servers), `session/load` when the agent says `loadSession`, `session/prompt` (one text block), `session/cancel`, `session/set_mode`.
- **Client capabilities:** `fs.readTextFile` and `fs.writeTextFile` only for an agent on the phone; `terminal: false`; `auth.terminal` only on the phone. Over SSH the agent uses its own file access, as it does on the user's desktop.
- **Methods Locus answers:** `session/update` (text, thoughts, user text during a load, tool calls and their updates with text, diff and terminal content, plans, mode changes, command lists, session title), `session/request_permission`, `fs/read_text_file`, `fs/write_text_file`. Anything else gets `-32601 Method not found`; `$/cancel_request` cancels a request Locus is still answering (`-32800`).
- **Errors:** `-32000` (auth required) shows the sign-in state; others end the turn with the agent's message.
- **Cancel:** Stop sends `session/cancel` and answers every open permission request with `cancelled`, as the spec requires. If the agent hasn't ended its turn after 10 s, its process is killed.

### Files on the phone

The agent names paths as it sees them (`/workspace/<project>/…`). Locus serves only paths inside the session's folder: absolute, without `.` or `..`, and never through a link out of it (the workspace's own resolver). `.locus` is never read or written, `.git` is never written. The spec says clients should ask before writing files that run code or steer an agent, so a write to `.git/`, `.github/`, `.vscode/`, `.idea/`, `.claude/`, `.codex/`, `.gemini/`, `.kiro/`, `.opencode/`, `.cursor/`, `.husky/` or to `.mcp.json`, `mcp.json`, `opencode.json`, `AGENTS.md`, `CLAUDE.md`, `GEMINI.md`, `.envrc` asks the user first, with Locus's own Allow and Deny.

Every write keeps the previous version in the workspace trash and is recorded as a change of the turn ([change tracking](change-tracking.md)), so it shows on the turn's changes card with Undo. Reads and writes are capped at 10 MB.

## Security

- **No secrets go to the agent.** The agent runs with Linux's own minimal environment on the phone, or the login shell's on the machine. Nothing from Locus's vault (API keys, tokens, passwords) is put in its environment, its arguments or its prompts.
- **Locus never touches the vendor's sign-in.** The user signs in with the agent's own command in a terminal (Locus can open its terminal with the command typed in), or through the agent's own ACP sign-in methods. Locus doesn't read, store or pass on the tokens; they stay in the agent's own files.
- **The agent's own tools are its own.** An external agent runs commands and edits files with its own tools, outside Locus's approvals, AI reviewer, rules and policy. Locus shows the agent's permission questions and records the writes it makes through Locus, but it can't vet the rest. The first external chat says so plainly, once.
- **Stopping:** Stop cancels the turn and kills the process if it doesn't stop; leaving the chat ends the agent once it's idle (after the turn if one runs); deleting the chat kills it.
- **Background:** a running turn keeps Locus's foreground service up as an own-agent run does, with the same notification.
- **SSH:** the connection uses the machine's stored key or password and trusted host key, as every other SSH feature. Over SSH the agent runs `"$SHELL" -lc 'cd -- <folder> && <command>'`, with every part quoted.

## The screens

### Agents

Reached from home's top bar and from a project. Each agent is a row: logo tile, name, where it can run, a status chip and the next action.

| Status (on the phone) | Shown | Action |
|---|---|---|
| Checking | Checking… | none |
| Linux not set up | Set up Linux first | Set up Linux |
| Desktop only | Runs on a computer over SSH | Start chat (when a project is linked) |
| Not installed | Not installed | Install |
| Installed | Installed | Start chat, Sign in |
| Needs sign-in | Needs sign-in | Sign in |
| Ready | Ready | Start chat |
| Running | Running | Start chat |

**Install** runs the agent's steps in Locus's Linux in a sheet with the step it's on, the end of the output and Cancel; it ends with Done, Failed (with the output) or Cancelled. **Sign in** opens Locus's terminal with the sign-in command typed in. **Start chat** asks where: the project's folder on the phone, or the machine the project is linked to; with no project, the whole workspace on the phone. **Custom agent** adds any ACP command (name and command), editable and removable. Recent external chats are listed under the agents.

### The chat

The same pieces as a Locus chat: the user's bubble, Markdown replies streaming in, thoughts, tool-call cards (title, kind, status; tapped to show text, diffs with the usual diff rows, and file locations), the plan as the usual checklist, and the turn's changes card with Undo. Permission questions are cards with the agent's own options (Allow once, Always allow, Reject…). The header shows the agent and where it runs (Phone, or the machine's name), the mode picker when the agent has modes, and Stop while a turn runs.

States:

| State | What the chat shows |
|---|---|
| Connecting | Starting, Handshake, Opening session, with Stop |
| Ready / working | the composer; while working, Stop |
| Sign-in needed | the agent's sign-in methods as buttons, Open terminal (phone), and "I've signed in" to try again |
| Not installed | Install (phone) or the install command to run on the machine |
| Linux not set up | Set up Linux |
| Bad system call | proot can't run this agent on this phone; run it on a linked machine over SSH |
| Exited / failed / timed out | the exit code or message and the end of stderr, with Reconnect |
| SSH failed / dropped | the connection's error, with Reconnect |
| Other protocol version | the version the agent wants |

Reconnect uses `session/load` when the agent can, so the conversation goes on (a "Resumed" note marks it); otherwise it opens a new session and says so. The transcript is Locus's own copy, saved as it changes, so it's there after a restart even when the agent can't load sessions.

## Storage

A chat is a hidden row in `conversations` (`agentType = "external-agent"`, empty system prompt), which keeps the change-tracking link and deletion; its own row in `external_agent_chats` (database version 22) holds the agent's id, the machine, the folder, the ACP session id and the transcript as JSON. Custom agents are in settings (sealed like other settings that change what runs).

## Not in v1

- ACP v2 and the session methods beyond v1's core: `session/list`, `session/resume`, `session/close`, `session/set_config_option` (a model picker), `logout`.
- `terminal/*`: agents run commands with their own tools.
- Images and files in prompts; resources and embedded context.
- MCP servers passed to the agent (MCP-over-ACP), and Locus's own tools offered to it.
- Remote transports (Streamable HTTP, WebSocket) and agents reached without SSH.
- Installing agents on the machine over SSH.
- More agents from the registry (Qwen Code, Goose, Mistral Vibe, Cursor…), and reading the registry live.
- External chats in home's chat list and search.

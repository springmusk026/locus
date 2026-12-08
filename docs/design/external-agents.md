# External agents: Claude, Codex, Antigravity and others in a Locus chat

Status: designed and built 2026-12-07 (v1). Code: `core/data/.../acp/` (the ACP client, the catalog, sessions, launchers, files), `core/data/.../agent/ExternalRuns.kt` (foreground service), `core/database/.../ExternalAgentChats.kt` (database version 22), and the UI in `feature/chat/.../agents/`. Research: [comparable apps](../research/comparable-apps.md#termfold-added-2026-12-07).

Coding agents such as Claude Code, Codex and Gemini CLI have their own tools, prompts and sign-ins. Many of them speak the [Agent Client Protocol](https://agentclientprotocol.com) (ACP): a client starts the agent as a program and talks JSON-RPC to it over its stdin and stdout. Locus is such a client. It can run an agent in two places:

1. **On the phone,** in Locus's own Linux (Alpine under proot), in a project's folder.
2. **On the user's machine,** over the SSH connection a project is already [linked to](remote-execution.md), in the project's folder there.

SSH works even when the agent can't run under proot, so it's the way out when the phone can't run an agent.

An external agent's chat is a separate kind of chat. Locus's own agent, its system prompt and its tool list don't change, so its prompt cache doesn't either; nothing from an external chat goes into Locus's prompts (the chats are kept out of chat_history, memory suggestions and the "recent chats" context). Since 2026-12-08 they are in the user's own lists: home, search, project pages and launcher shortcuts, and any chat id opens through one route ([unified agent chats](unified-agent-chats.md), phase 1).

## The agents

The built-in list was checked against each agent's own docs and the [ACP registry](https://github.com/agentclientprotocol/registry) (commit `1383681b`, 2026-12-06; Apache-2.0). Versions and checksums are the registry's.

| Agent | Command | On the phone | Sign-in |
|---|---|---|---|
| Claude | `claude-agent-acp` ([adapter](https://github.com/agentclientprotocol/claude-agent-acp)) | registry's `linux-aarch64-musl` build, v0.115.0, after `apk add bash curl libgcc libstdc++ ripgrep` (its README: "On Alpine install libgcc and libstdc++") | in Locus's sign-in sheet (see [Signing in](#signing-in)) |
| Codex | `codex-acp` ([adapter](https://github.com/agentclientprotocol/codex-acp)) | `npm install -g @agentclientprotocol/codex-acp` with Alpine's `nodejs npm` | in the sign-in sheet (device code) |
| OpenCode | `opencode acp` ([docs](https://opencode.ai/docs/acp/)) | registry's `linux-arm64-musl` build, v2.4.5 | `opencode auth login` in the terminal (its provider picker needs one) |
| Kiro CLI | `kiro-cli acp` ([docs](https://kiro.dev/docs/cli/acp/)), on the phone with `KIRO_KAS_NODE_PATH=/usr/bin/node` | registry's musl zip, v3.8.2, after `apk add curl unzip nodejs`; then `kiro-cli settings app.warnOnElevatedPrivileges false` | in the sign-in sheet (device code) |
| GitHub Copilot CLI | `copilot --acp` ([docs](https://docs.github.com/en/copilot/reference/copilot-cli-reference/acp-server)) | `npm install -g @github/copilot`, then `copilot` is made a script that runs its JavaScript package with Alpine's `node` (its own single-file build doesn't run under proot; see [On the phone, 2026-12-08](#on-the-phone-2026-12-08)) | in the sign-in sheet (device code) |
| Antigravity | `agy acp` ([docs](https://antigravity.google/docs/cli/acp)) | Google's own `linux_arm64_musl` / `linux_amd64_musl` build, 1.5.26, checked against its SHA-512, after `apk add curl tar` | in the sign-in sheet (paste-back, `agy acp --login`) |
| Custom agent | any command the user types | as typed | the agent's own |

Downloads are checked against the published checksum before they're unpacked (`sha256sum -c` with the registry's SHA-256; `sha512sum -c` with the SHA-512 of Google's manifest for Antigravity); a mismatch stops the install.

Gemini CLI was in the list until 2026-12-08 and was replaced by Antigravity, Google's successor CLI (the owner: "use agy not gemini cli"). Its spec stays as a hidden legacy entry (`AgentCatalog.legacy`), so chats with it keep their name and logo and can go on; it's no longer listed, installed or offered. Claude Code and OpenCode are built with Bun, which under proot on some Android versions dies with "Bad system call" (seccomp). That isn't something Locus can fix from outside, so the chat says so and points to SSH; those two are marked as at risk on the phone.

Over SSH Locus doesn't install anything: each agent shows the install command from its docs to run on the machine.

### Logos

Each agent is shown with its own logo, from the ACP registry's `icon.svg` for it (16×16, one colour `currentColor`): [Claude](https://github.com/agentclientprotocol/registry/blob/1383681b/claude-acp/icon.svg), [Codex](https://github.com/agentclientprotocol/registry/blob/1383681b/codex-acp/icon.svg), [Gemini](https://github.com/agentclientprotocol/registry/blob/1383681b/gemini/icon.svg) (kept for old Gemini CLI chats), [OpenCode](https://github.com/agentclientprotocol/registry/blob/1383681b/opencode/icon.svg), [Kiro](https://github.com/agentclientprotocol/registry/blob/1383681b/kiro/icon.svg), [GitHub Copilot](https://github.com/agentclientprotocol/registry/blob/1383681b/github-copilot-cli/icon.svg), [Antigravity](https://github.com/agentclientprotocol/registry/blob/1383681b/antigravity-acp/icon.svg). They're converted path for path into vector drawables in the design system (`core/designsystem/src/main/res/drawable/logo_agent_*.xml`, listed in its `NOTICE.md`) and, being one-colour marks, drawn in the theme's text colour so they show in light and dark. A custom agent gets a design-system icon. The marks belong to their owners and are used only to identify their products.

## Protocol

ACP v1, written by hand (no SDK: the Kotlin SDK would bring new dependencies). The client sends `protocolVersion: 1`, the integer the [initialization page](https://agentclientprotocol.com/protocol/v1/initialization) defines for v1, and refuses an agent that answers with another version. Checked against `schema/v1/schema.json` and `meta.json` at release [`schema-v1.36.1`](https://github.com/agentclientprotocol/agent-client-protocol/releases), and against what Claude, Codex, Kiro, Copilot and Antigravity answered to `initialize` and `session/new` on the phone (fixtures under `core/data/src/test/resources/acp/`).

- **Transport:** JSON-RPC 2.0, one message per line, UTF-8 (`AcpTransport`). Lines that aren't JSON (an agent's stray log output) are skipped and counted. A line over 16 MB is dropped. The last 4,000 characters of stderr are kept for error messages; when the agent ends, Locus waits (up to 1.5 s) for the rest of its stderr before reporting it, because why it died is often the last thing it wrote after its stdout closed. The chat's banner shows the last six meaningful lines, wrapped: colours, blank lines and known start-up warnings (Kiro's "running as root") left out.
- **Agent methods Locus calls:** `initialize`, `authenticate`, `session/new` (with the folder as `cwd`, no MCP servers), `session/resume` when the agent has `sessionCapabilities.resume` (nothing replayed) else `session/load` when it says `loadSession`, `session/list` when it has `sessionCapabilities.list`, `session/prompt` (text, `resource_link`/`resource` blocks for `@` files, `image` blocks when it says `promptCapabilities.image`), `session/cancel`, `session/set_mode`, `session/set_config_option`, and the older `session/set_model` for an agent that lists `models` without config options.
- **Client capabilities:** `fs.readTextFile`, `fs.writeTextFile` and `terminal` only for an agent on the phone; `auth.terminal` only on the phone. Over SSH the agent uses its own file access and shell, as it does on the user's desktop.
- **Methods Locus answers:** `session/update` (text, thoughts, user text during a load, tool calls and their updates with text, diff, terminal, image and resource content, plans, mode changes, `config_option_update`, `current_mode_update`, command lists, session title, `usage_update`, and image/resource blocks in the reply), `session/request_permission`, `fs/read_text_file`, `fs/write_text_file`, `terminal/create`, `terminal/output`, `terminal/wait_for_exit`, `terminal/kill`, `terminal/release`. Anything else gets `-32601 Method not found`; `$/cancel_request` cancels a request Locus is still answering (`-32800`).
- **Errors:** `-32000` is ACP's auth_required, but it is also JSON-RPC's first "server error" code and agents use it for other things: Kiro answers a prompt from a suspended account with `-32000` "Your User ID is temporarily suspended… https://support.aws.amazon.com/#/contacts/kiro" (`data.errorType` "TemporarilySuspendedError"). So a `-32000` is a sign-in only when its message or data speaks of signing in (auth required, authenticate, unauthorized, log in, sign in, credentials, OAuth, API key, token) or Locus's own check finds no sign-in. Then the chat shows the sign-in state, keeps the user's message and sends it again once signed in. Any other error ends the turn with the agent's message in the transcript and in a banner over the composer with Retry (sends the same message again) and, when the message has a link, Open link.
- **Timeouts:** `initialize` 30 s, `session/new` and `session/load` 45 s, `authenticate` 3 min; a turn (`session/prompt`) has none. A request that runs out ends in the Timeout state with Retry and the agent's output, or in the sign-in state when the agent isn't signed in (Codex waits for a sign-in instead of answering `session/new`). The timeout is its own error, not a coroutine cancellation: before this, a `withTimeout` cancellation was taken for the user leaving, and the chat stayed on "Opening the session…" for good.
- **Cancel:** Stop sends `session/cancel` and answers every open permission request with `cancelled`, as the spec requires. If the agent hasn't ended its turn after 10 s, its process is killed.

### Files on the phone

The agent names paths as it sees them (`/workspace/<project>/…`). Locus serves only paths inside the session's folder: absolute, without `.` or `..`, and never through a link out of it (the workspace's own resolver). `.locus` is never read or written, `.git` is never written. The spec says clients should ask before writing files that run code or steer an agent, so a write to `.git/`, `.github/`, `.vscode/`, `.idea/`, `.claude/`, `.codex/`, `.gemini/`, `.kiro/`, `.opencode/`, `.cursor/`, `.husky/` or to `.mcp.json`, `mcp.json`, `opencode.json`, `AGENTS.md`, `CLAUDE.md`, `GEMINI.md`, `.envrc` asks the user first, with Locus's own Allow and Deny.

Every write keeps the previous version in the workspace trash and is recorded as a change of the turn ([change tracking](change-tracking.md)), so it shows on the turn's changes card with Undo. Reads and writes are capped at 10 MB.

### Terminals on the phone

An agent on the phone can ask Locus to run a command (`terminal/create`): `/bin/sh -c` in Locus's Linux, in the session's folder or a folder inside it (any other `cwd` is refused with `-32602`), with the variables it sends (valid names only, at most 64) added to Linux's own minimal environment, never Locus's secrets. The project's "before a command" rules apply as they do to Locus's own `run_command`; a refused command is an error with the rule's reason. Output (stdout and stderr merged) is kept up to the agent's `outputByteLimit`, at most 1 MiB, cut from the start at a character boundary. A command still running after 10 minutes is stopped. The terminal shows inside its tool call, live, with Stop; Stop, the turn's Stop, leaving the chat and `terminal/release` all kill it (and what it started); how it ended (exit code or signal) stays in the transcript.

### Options, modes, commands and sessions

- **Options** (`configOptions` from `session/new`/`load`/`resume`, `config_option_update`): the model, thinking level and mode are pills in the composer, like the normal chat's model and effort pills, each opening a sheet of its choices (grouped as the agent groups them). Other selects and on/off options (Claude's fast mode, Copilot's allow-all) are in the + sheet; an on option also shows as an active pill. A change goes out with `session/set_config_option` and the agent's answer (all its options) replaces Locus's copy. An agent with `models` and no config options gets the same model pill through `session/set_model`; one with `modes` and no mode option keeps the mode sheet through `session/set_mode`.
- **Slash commands** (`available_commands_update`): typing `/` lists the agent's own commands (prefix matches first, then ones containing the text, in the agent's order) with their hints; picking one puts `/name ` in the box, sent as text as the spec says.
- **`@` files:** the normal composer's `@` list. On the phone each named file goes as a `resource` block with its text when the agent says `embeddedContext` and the file is text of at most 64 KB, else as a `resource_link` (`file:///workspace/…`). Over SSH the paths stay in the text.
- **Pictures:** when the agent says `promptCapabilities.image`, + offers photos and the camera; pictures go as `image` blocks and show in the user's bubble.
- **Earlier sessions** (`session/list`, when the agent has it): from the chat's menu (the agent already running) and from the agent's sheet on the Agents screen (a short run of the agent started to ask). Loading, the list with titles and times and Show more (the `nextCursor`), none, or the error with Retry. Picking one opens it as its own chat (or the chat that already has it), which resumes or loads it.
- **Context meter** (`usage_update`): the normal chat's ring in the header, with a sheet of tokens used of the window and the session's cost when the agent sends one. None of the agents sent it in the probe; the ring shows only once one does.
- **Tool locations:** a location under `/workspace` opens the file in Files at its line (source view, the line highlighted).

### Files and pictures from the agent

Advertised capabilities stay as they were; this is about what agents send anyway.

- **Content blocks:** an `image`, `audio`, `resource` (blob or text) or `resource_link` to a local file in `agent_message_chunk` or in a tool call's content is a file card, in the look of the files Locus's own agent sends (`SentFileCard`: the picture or the file's icon, name, size, Open, Share, Save). Inline bytes are saved under `inbox/agents/<chat>/` in the workspace (at most 25 MB each; a bigger one is named but not kept) and the transcript keeps only the path, never base64. A `resource_link` to a web page stays a Markdown link in the text.
- **Markdown that names local files:** `![alt](/abs/path)`, `[name](/abs/path)`, `file://` URLs and `~/…` in the reply (not inside code) are taken out of the text and shown as cards under it, so a picture doesn't render blank and a link doesn't go nowhere. Antigravity does this with pictures it generates (`![…](/root/.gemini/antigravity-cli/brain/…/x.jpg)`).
- **Where those paths are:** on the phone a path is the agent's view of Locus's Linux: `/workspace/…` is the workspace, `/tmp/…` Linux's temp folder, anything else the Alpine system folder (`~` is `/root`). A relative path, one with `..`, or one whose canonical path (links followed) leaves its base is refused and shows as not found. A file outside the workspace is copied into `inbox/agents/<chat>/linux/` so Open and Share work. Over SSH the file is on the machine: the card names it and says so, without fetching it. A file that isn't there says "File not found".

## Security

- **No secrets go to the agent.** The agent runs with Linux's own minimal environment on the phone, or the login shell's on the machine. Nothing from Locus's vault (API keys, tokens, passwords) is put in its environment, its arguments or its prompts.
- **Locus runs the vendor's own sign-in and never touches the tokens.** The sign-in sheet runs the agent's own login command, hidden, and shows only the link and code it prints; a pasted code goes to that command's input. Whether the agent is signed in is asked of the shell (`test -s <file>`, or the vendor's `whoami`); Locus never reads, stores or passes on the tokens, which stay in the agent's own files. Signing out runs the vendor's own command where it has one. The terminal and the agent's own ACP sign-in methods stay as the way out.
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
| Installed | Installed (Locus can't tell whether it's signed in: Copilot, custom agents) | Start chat, Sign in |
| Needs sign-in | Needs sign-in (its sign-in file isn't there) | Sign in; Start chat signs in first |
| Ready | Ready (installed and signed in) | Start chat, Sign out |
| Running | Running | Start chat |

**Install** runs the agent's steps in Locus's Linux in a sheet with the step it's on, the live end of the output (the last 12 lines of all steps, newest last, Show all and Copy; colours stripped, a line rewritten with `\r` shown at its last state) and Cancel; it ends with Failed (with the output), Cancelled, or done. Once done Locus runs the agent's sign-in check before saying so: the sheet's main action is then Sign in (with Done as a text button), or Start chat when it's signed in already, and the list shows Needs sign-in or Ready straight away, never Installed while the check is still running. The list asks again (installed? signed in?) every time the screen shows, and after every sign-in attempt. What's installed shows first; the sign-in checks then run side by side, each in its own Linux run, so each row updates as its own answer comes (file checks at once; `kiro-cli whoami` about 1.5 s; `opencode auth list` and `agy usage` about 6 s, so a sign-in file of theirs is looked for first). An agent keeps its last answer while it's checked again, and one with none shows Checking… (a chat can start meanwhile); a refresh asked for during one runs after it; a check that answered replaces what a chat last saw ("asked to sign in"), so a sign-in made in the terminal, or a `-32000` that wasn't about signing in, no longer leaves an agent on Needs sign-in. **Sign in** opens the sign-in sheet ([Signing in](#signing-in)); an agent without one (OpenCode, custom agents) opens Locus's terminal with the sign-in command typed in. **Start chat** asks where: the project's folder on the phone, or the machine the project is linked to; with no project, the whole workspace on the phone. **Custom agent** adds any ACP command (name and command), editable and removable. Recent external chats are listed under the agents (until they move out for good, [unified agent chats](unified-agent-chats.md) phase 6); they open through the normal chat route.

### The chat

The normal chat's own components, not look-alikes: the user's bubble (with its pictures), Markdown replies streaming in with Copy and Read aloud, thoughts, a turn's tool calls in the normal steps card (the narration between them as step notes, each call a tool row with the colour and icon of the matching Locus tool, expanding to its text, diffs, terminal and file locations), the live line with the running tool's title (or the working line when nothing moves), the plan as the checklist dock, the turn's changes card with Undo, and the normal composer (`/` and `@` lists, + sheet, option pills, mic, send and Stop). Permission questions are cards with the agent's own options (Allow once, Always allow, Reject…). The header shows the agent and where it runs (Phone, or the machine's name) and the context meter once the agent reports usage; the menu has Earlier sessions when the agent can list them.

States:

| State | What the chat shows |
|---|---|
| Connecting | Starting, Handshake, Opening session, with Stop |
| Ready / working | the composer; while working, Stop |
| Sign-in needed | why (no sign-in file, the agent asked, or it didn't answer while not signed in), Sign in (opens the sheet, which also opens by itself), "I've signed in" or, when only Locus's file check failed, "Try anyway", and Show agent output. The waiting message goes once signed in. Agents without a sheet keep their ACP methods and Open terminal; on a machine, How to sign in shows the command to run there |
| Not installed | Install (phone) or the install command to run on the machine |
| Linux not set up | Set up Linux |
| Bad system call | proot can't run this agent on this phone; run it on a linked machine over SSH |
| Exited / failed | the exit code or message and the end of stderr, with Reconnect |
| Timed out | which step didn't answer (start, opening the session) and in how long, with Retry and Show agent output (a sheet with the end of stderr and Copy) |
| SSH failed / dropped | the connection's error, with Reconnect |
| Other protocol version | the version the agent wants |

Reconnect uses `session/load` when the agent can, so the conversation goes on (a "Resumed" note marks it); otherwise it opens a new session and says so. The transcript is Locus's own copy, saved as it changes, so it's there after a restart even when the agent can't load sessions.

## Signing in

The owner's bug: Codex installed but not signed in hung the chat on "Opening the session…", because `codex app-server` waits for a sign-in instead of answering `session/new`, Locus had no timeout, and nothing checked first. Now:

1. **Never hang.** The timeouts under [Protocol](#protocol).
2. **Know first.** Each agent has a sign-in check (`credentialCheck`) run in Locus's Linux: exit 0 signed in, 1 not, anything else can't tell. The Agents list shows Needs sign-in or Ready from it, Start on an agent that isn't signed in goes through the sign-in sheet and then starts the chat, and a chat checks before `session/new`. Over SSH the check runs on the machine only after a `session/new` timed out, to tell a missing sign-in from a broken agent.
3. **Sign in without the terminal.** The sheet (`SignInSheet`, `AgentSignIns`) runs the agent's login command hidden in Locus's Linux with stdout and stderr merged, reads what it prints (`LoginOutput`: escapes stripped, OSC 8 link targets kept, tolerant of wording) and shows one of: a **device code** (the code large, Copy, Open the page), a **browser** sign-in (Open the page; the command's callback on 127.0.0.1 is reachable because proot shares the phone's network), or **paste-back** (Open the page, then a box for the code it ends with, typed into the command; an error after it says the code wasn't accepted). A yes/no question the command asks is shown with No and Yes. States: starting, waiting, checking, signed in (goes on by itself after a moment), failed (the command's last lines and Retry), timed out (15 minutes, when device codes expire), cancelled. Cancel stops the command. While it runs the foreground service keeps Locus alive (`sign-in:<agent>`), so the command is still there when the user comes back from the browser. Done is the command exiting 0 with the check passing, or the check passing while it keeps running (it's then stopped). "Use the terminal instead" stays as a small link.
4. **Commands that want a terminal** run under `script -qfec` from util-linux (`util-linux-misc` on Alpine, installed when missing; busybox has no `script`), with `stty cols 1000` so a long link isn't wrapped. Enter is then a carriage return.
5. **On a machine** the sheet shows the command to run there, with Copy and Try again.

| Agent | Method | Command | Done when | Sign-in check | Sign out | Checked against |
|---|---|---|---|---|---|---|
| Claude | paste-back (terminal) | `claude-agent-acp --cli auth login --claudeai` | exits 0 and the check passes | `${CLAUDE_CONFIG_DIR:-~/.claude}/.credentials.json` not empty | `claude-agent-acp --cli auth logout` | [adapter `src/auth-methods.ts`](https://github.com/agentclientprotocol/claude-agent-acp/blob/af40e384d873fcf0d7fc19371138c6e644b79248/src/auth-methods.ts#L47-L81), [Claude Code auth docs](https://code.claude.com/docs/en/authentication) |
| Codex | device code | `codex-acp cli login --device-auth` | exits 0 ("Successfully logged in") and the check passes | `${CODEX_HOME:-~/.codex}/auth.json` not empty | `codex-acp cli logout` | [`device_code_auth.rs`](https://github.com/openai/codex/blob/d280a5008143790a9bd682eea95ae4ada5fd4d1f/codex-rs/login/src/device_code_auth.rs#L149-L163), codex-acp `src/index.ts` and `CodexCli.ts` at `c2fa0a4` |
| Gemini CLI (legacy, chats only) | paste-back (terminal, `NO_BROWSER=true`, Google sign-in chosen in `~/.gemini/settings.json` first) | `gemini --acp` | `oauth_creds.json` appears (the command keeps running and is stopped) | `~/.gemini/oauth_creds.json` not empty; another sign-in type chosen in settings is "can't tell" | removes `oauth_creds.json` (Gemini has no logout command) | [`oauth2.ts`](https://github.com/google-gemini/gemini-cli/blob/47337ee168e88a99efc7a3f88fefcb539156d9e6/packages/core/src/code_assist/oauth2.ts#L441-L491) |
| Kiro CLI | device code | `kiro-cli login --use-device-flow` | exits 0 and the check passes; or it says "Already logged in" | `kiro-cli whoami` exit status | `kiro-cli logout` | [Kiro CLI commands](https://kiro.dev/docs/reference/cli-commands/), Amazon Q CLI `user.rs` at `15cc8f3` |
| GitHub Copilot CLI | device code (terminal) | `copilot login --device-code` | exits 0 | `"loggedInUsers"` listing an account in `~/.copilot/config.json` (`$COPILOT_HOME`), seen on the phone after a device-code sign-in | none | [Authenticate Copilot CLI](https://docs.github.com/en/copilot/how-tos/copilot-cli/set-up-copilot-cli/authenticate-copilot-cli) |
| OpenCode | terminal only (it asks which provider in a picker) | `opencode auth login` | — | `opencode auth list` says "No authenticated integrations" | — | `anomalyco/opencode` at `891bb1b` |
| Antigravity | paste-back (no terminal needed) | `agy acp --login` | exits 0 and the check passes | `agy usage`: exit 0 signed in; "Please sign in" is not; anything else (offline) can't tell | none on the command line (its `/logout`, ACP `logout`) | [`agy acp` docs](https://antigravity.google/docs/cli/acp) (fetched 2026-12-08), `agy acp --help` 1.5.26 on the phone |

The Codex row's command runs the Codex binary codex-acp bundles, not `codex-acp cli`: through `codex-acp cli` (Node starting `@openai/codex/bin/codex.js`, which starts the binary) the login printed nothing for 25 s on the phone and later failed with "error sending request for url (https://auth.openai.com/api/accounts/deviceauth/token)", while the binary itself printed the link and code at once. Locus finds it (`AgentCatalog.CODEX`): `vendor/*/bin/codex` under codex-acp's `node_modules/@openai/codex-linux-*` (or hoisted beside codex-acp), else `codex` on the PATH, else `codex-acp cli`. Sign-out runs the same binary's `logout`.

A login that won't run because it is signed in already ("error: Already logged in, please logout with kiro-cli logout first") counts as signed in: the sheet says so and the chat goes on. A login that fails shows one line in the banner (the first that reads as an error, or "<agent>'s program crashed (SIGABRT)" when it died of a signal) and the whole output below it.

Not checked on a phone yet: Claude's exact output under a terminal, Kiro's device-code wording (taken from Amazon Q CLI, which it continues), and Antigravity's flow after the code is pasted (the owner hasn't signed in yet; the prompt itself is verified). The parser doesn't depend on exact wording, and a sign-in it can't read still ends in failed with the command's own output and the terminal link.

## On the phone, 2026-12-08

Checked on the owner's phone (Alpine 3.24 under proot, aarch64, fake root, Alpine `nodejs` v24.22.1) by running commands in Locus's Linux; no sign-in was completed.

| Agent | Install | Launch (`initialize`) | Sign-in | Credential check | Verified on the phone |
|---|---|---|---|---|---|
| Codex | npm, as before | as before | the bundled binary's `login --device-auth`: link and code at once (sample in `LoginOutputTest`) | `auth.json` | yes (prompt; not completed) |
| Kiro CLI | + `nodejs`, + the setting | answers with `KIRO_KAS_NODE_PATH=/usr/bin/node` | device code, "Already logged in" counts | `whoami` exit 0 in ~1-2 s, also under Locus's own proot command line | yes |
| Antigravity | Locus's generated script ran: `pkg: OK`, linked at `/usr/local/bin/agy` | answers; `authMethods` oauth-personal, oauth-business, gemini-api-key, agent-platform, terminal-login (`--login`); `session/new` before a sign-in: `-32000` "Authentication required" | `agy acp --login` prints the Google link and "Then paste the authorization code, or the full URL of the page you land on, and press Enter:" through a pipe (no terminal needed) | `agy usage` exits 1 with "Please sign in…" when not signed in | yes, except a completed sign-in |
| GitHub Copilot CLI | npm, then the Node launcher | answers on Alpine's `node`; `authMethods` `copilot-login` (terminal auth: `node …/index.js login`) | "To authenticate, visit https://github.com/login/device and enter code XXXX-XXXX", then "Waiting for authorization..." | none | yes (prompt; not completed) |

- **Codex:** see the sign-in table above.
- **Kiro:** `kiro-cli acp` printed "terminate called after throwing an instance of 'std::system_error' what(): No error information" and exited 1. Its v3 engine runs on a Node it downloads to `~/.local/share/kiro-cli/node`, a glibc build (interpreter `/lib/ld-linux-aarch64.so.1`) that can't run on musl. Linking Alpine's `/usr/bin/node` in its place doesn't last: kiro-cli checks it against a checksum built into it and downloads it again. Its binary names the variable that picks the Node ("Cannot resolve the node binary for the v3 engine: KIRO_KAS_NODE_PATH is not set…"); with `KIRO_KAS_NODE_PATH=/usr/bin/node` it answers `initialize`. Locus sets it (`ExternalAgentSpec.phoneEnv`) for Kiro's launch, sign-in, check and sign-out on the phone only, never over SSH. The chat's banner had shown only the end of Kiro's root warning: the `terminate called…` line came after its stdout closed and wasn't read yet.
- **Kiro "Needs sign-in":** `kiro-cli whoami` exits 0 in Locus's Linux, with Locus's own proot command line too (bindings, fake `/proc` files, `/workspace`, `TERM=dumb`), so the check was right. The status came from the chat: Kiro answered a prompt with `-32000` for a suspended account, Locus took it for a sign-in, noted "asked to sign in" for the list, and that outlived every later check; the sign-in sheet's `kiro-cli login` then said "Already logged in" and showed it as a failure. Fixed by the three rules above (what `-32000` means, a check replaces an old outcome, "Already logged in" is signed in). Gemini's "Needs sign-in" with `~/.gemini/oauth_creds.json` present was the same stale outcome: the file appeared (a terminal sign-in at 04:16) after a chat had seen "auth required", and the list wasn't asked again when it showed.
- **Antigravity (`agy`):** Google's installer (`https://antigravity.google/cli/install.sh`, fetched 2026-12-08) picks `linux_${arch}_musl` when `/lib/libc.musl-*.so.1` exists and reads `https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/<platform>.json` for the archive and its SHA-512; Locus pins 1.5.26 from those manifests (`linux-arm-musl/cli_linux_arm64_musl.tar.gz`, `linux-x64-musl/cli_linux_x64_musl.tar.gz`; an `android_arm64` Bionic build exists too, for Termux). The archive holds one statically linked binary, `antigravity`, linked as `agy`; it updates itself afterwards. The [ACP page](https://antigravity.google/docs/cli/acp) (fetched 2026-12-08): "`agy acp` starts an Agent Client Protocol (ACP) server", "Sign in once with an interactive `agy` session, or run `agy acp --login`", "`agy acp` reuses the cached credentials". Its [authentication page](https://antigravity.google/docs/install/?tab=cli) says it keeps tokens in the OS keyring and, over SSH, prints a URL and reads back a code; with no keyring in proot it uses its own encrypted file store (`AGY_CLI_FORCE_FILE_TOKEN_STORAGE` and "Using file-based token storage…" in its binary), whose path isn't documented, so the check asks `agy usage` instead of looking for a file. A [Google forum post](https://discuss.ai.google.dev/t/solution-to-tcmalloc-memory-size-error-when-it-is-installed-antigravity-cli-in-chromebook-with-linux-arm-64/166801) (2026-05-26) reports the arm64 binary aborting on Chromebooks whose kernel gives 39-bit addresses (TCMalloc "MmapAligned() failed"); on the owner's phone it ran.
- **GitHub Copilot CLI** (`@github/copilot` 1.0.122): npm's `copilot` (`npm-loader.js`) starts `@github/copilot-linuxmusl-arm64/copilot`, a Node single executable. Under proot it runs `--version` and nothing else: it can't resolve Node-API symbols (thousands of "Node-API symbol napi_… has not been loaded", then "TypeError: x.cliUserArgs is not a function" and "terminated by signal SIGABRT"), for `copilot login --device-code` (with and without a terminal) and `copilot --acp` alike. Its first run, even `--version` (2 s, offline), unpacks the JavaScript package it carries to `~/.cache/copilot/pkg/linuxmusl-arm64/<version>/`, and that package runs fully on Alpine's `node`: `--version`, `login --device-code` (the device-code lines above, and a harmless "Failed to copy to clipboard"), and `--acp`. So the install runs `copilot --version` once, then replaces `/usr/local/bin/copilot` with a script that runs the newest unpacked version's `index.js` with `/usr/bin/node` (it updates itself into a new version folder), or npm's loader when there's none; npm's own link is removed first on a reinstall, which npm wouldn't write over. The rule for agents like it: when a vendor's prebuilt single executable fails under proot, run its JavaScript package with Alpine's Node.
- **Claude's install sheet** said it was installed but its output box showed one early `apk` line. The sheet now reads the output as it comes (not line by line), keeps a `\r`-rewritten line at its last state, strips colours, and shows the last 12 lines of every step, with Show all and Copy.

## Storage

A chat is a hidden row in `conversations` (`agentType = "external-agent"`, empty system prompt), which keeps the change-tracking link and deletion, and keeps it out of `observeVisible` (what the model may read); the user's lists read `observeListed`, which adds it back ([unified agent chats](unified-agent-chats.md#2-data-model)); its own row in `external_agent_chats` (database version 22) holds the agent's id, the machine, the folder, the ACP session id and the transcript as JSON. Custom agents are in settings (sealed like other settings that change what runs).

## Not in v1

- ACP v2; `session/close`, `session/delete` and `session/fork` (Claude has them; deleting a Locus chat ends the agent but doesn't delete its session); ACP `logout` (sign out uses the vendor's command instead).
- Audio in prompts (no agent advertised it); files other than pictures from the phone's storage in prompts (the `@` list covers project files).
- Terminals over SSH (the agent has the machine's own shell).
- Fetching an agent's files from the SSH machine.
- MCP servers passed to the agent (MCP-over-ACP), and Locus's own tools offered to it.
- Remote transports (Streamable HTTP, WebSocket) and agents reached without SSH.
- Installing agents on the machine over SSH.
- More agents from the registry (Qwen Code, Goose, Mistral Vibe, Cursor…), and reading the registry live.
- Signing in through Custom Tabs (it would need `androidx.browser`, a new dependency): the page opens in the default browser.
- A sheet sign-in for OpenCode (its provider picker needs a terminal) and for custom agents.

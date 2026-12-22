# Security policy

Locus runs an AI agent that can act on a user's phone, files, servers and accounts, so security reports matter a lot.

## Reporting a vulnerability

Please don't open a public issue. Use GitHub's private reporting instead: **Security → Report a vulnerability** on this repository. Include steps to reproduce, the affected version or commit, and the impact you expect.

You'll get an acknowledgement within a few days. Please give us reasonable time to fix the problem before you disclose it.

## In scope

- Secrets reaching the model, logs, backups or other apps: API keys, OAuth tokens, vault entries, saved site logins (passwords, authenticator keys and the codes made from them).
- A saved login filled anywhere but its exact origin, into anything but its sign-in fields, or on a page the run was steered to (below).
- Bypassing approvals, tool policies, read-only mode for scheduled tasks, or the sensitive-action checks in the browser.
- Prompt injection that leads to actions the user didn't approve, including getting past taint tracking (below).
- A loaded skill making a call its manifest doesn't declare without the user being asked, or an update that asks for more without showing the difference.
- A helper (sub-agent) doing something the run that started it couldn't.
- Problems in the OAuth sign-in flows (ChatGPT, MCP), the loopback redirect listener, or the DocumentsProvider. An MCP server's token and refresh requests ask for JSON, never follow a redirect, and their errors name the HTTP status and, for a non-2xx JSON error only, a short scrubbed `error_description` or the OAuth error code; nothing else of the server's answer is quoted.
- Escaping the connector script sandbox.
- Getting past Lock Locus or a locked chat (on `main` since 0.2.0): seeing a locked chat's name or messages, or Locus's content, without unlocking, outside what [docs/design/app-lock.md](docs/design/app-lock.md) lists as not covered.
- A page published to the user's own host (on `main` since 0.2.0) carrying a value from the vault ([docs/design/publish.md](docs/design/publish.md)).
- Backup files (`.locusbackup`, docs/design/backup.md). In scope:
  - Reading or changing a backup without its password.
  - A restore that accepts a changed, cut-short or crafted file.
  - Paths in a backup that escape the restore folder.
  - Plaintext of a backup reaching shared storage or other apps.
  - Keys or passwords getting into a backup when "Include keys and passwords" is off. With it off, a custom MCP server's address goes in without its user and password, key-like query values (`api_key=…`, `token=…`) and path parts that look like a key, which are replaced by `REMOVED`.
  - Guessing a weak backup password offline is a known limit of password-based encryption, not a vulnerability.

## Taint and egress

Once a run has read outside content (a web page, an email, an MCP or connector reply, command or SSH output, a helper's report), these ask the user, and scheduled runs refuse them:

- anything that sends or changes something outside the phone;
- opening or fetching a host the user didn't name in the chat or set up in Locus;
- saving to or forgetting from memory, creating a skill, creating a connector or drafting a helper type (`agent_create`).

**Event-triggered tasks.** Some runs are started by an event: a calendar entry, an ntfy message, new mail in the agent's mailbox, or another app's `dev.locus.action.EVENT`. Such a run starts tainted.

- The event's text is marked as untrusted and isn't the user's words.
- Every vault value and anything shaped like a credential is removed from it before the model sees it.
- An ntfy trigger's access token is kept in the vault.
- A trigger can't watch the topic Locus sends results to.

See docs/design/event-triggers.md, "Security model".

**Shared text.** Text another app shares to Locus (the share sheet's text and subject, a share of files alone, or a text selection's Ask in a new chat) becomes a draft, and the message sent from it is marked as that app's words, even if the user edited it. The mark follows the draft when it's moved to another chat, and stays when the sent message, or a queued one, is edited. The run starts tainted, and the hosts in that message don't count as named by the user. Files shared with it are copied into `inbox/`; when the draft is dropped (the chat left with an empty composer), copies no draft names are deleted. Shared text sent as the answer to the agent's question (`ask_user`) is marked as outside text in that answer, so the run is tainted the same way. The mark and the copies are tracked in memory only, so after Locus is stopped the draft is plain text again and its copies stay. The exception is a share or selection Android stopped Locus during, before its chat was on screen: when it is replayed after the restart, its chat is marked again (without its copies). See docs/design/android-bridge.md.

**Private data in a link.** A run that has read the user's own data (files, memory, chat history, mail, calendar, a contact, git diffs, deploy settings) but nothing from outside could still send a PIN or a line of a file in a short address such as `https://site.example/4821`. So once a run has read private data, opening a new host with anything in its path, query or fragment asks, whatever its length and in every chat mode, and background runs refuse it. Search engines, Wikipedia, hosts the user named or set up, local servers, bare hosts and hosts the task already opened are unaffected. The card can allow that one host for the rest of the task, never saved. A link in a notification (`notify_me`'s tap target and the links in its text) follows the same rules, and taint's, as any other address the agent opens: in a chat it asks, and a background run sends the notification without that link. The same holds for the links in a background run's answer when it is sent to those channels. On top of that, what runs that read outside content or private data, background runs and remote-mode answers send to the user's channels, and approvals mirrored to Telegram, go as plain text with every address to a host the user didn't name or set up shown as non-clickable text, checked again on each part after a channel cuts it. So does a notification the user runs anyway on an idle chat that has read either. File names that can't be read as an address (`README.md`, `build.gradle.kts`) are left as written, and an address with a malformed port is never trusted. See docs/design/taint.md, "Disclosure" and "Notification links", and docs/design/reach-me-channels.md, "Link-safe text".

**Remembered approvals** ("Don't ask again" for a chat or 30 days) only turn an Ask into an Allow for one tool and one site, folder, recipient or command prefix. They never apply to payments, forced confirmations, calls the reviewer flagged, targets from outside content, dangerous commands, or, after outside content was read, commands. After outside content, a target counts as named only when the user's own words name it as a whole word or path part ("happy" doesn't name a folder `app`). A folder rule never covers a path through a symbolic link. Getting a remembered rule to cover more than that is in scope (docs/design/remembered-approvals.md).

The system prompt and tool list don't change; it's a decision at run time. `fetch_url` refuses private and loopback addresses unless the host is set up in Locus, checks every redirect and caps the response. Known limits, documented in docs/design/taint.md: taint is per run, not per value; `run_command` and `linux_service_start` ask in a tainted run only when their command looks like it reaches the network (a network client such as `curl` to anything but the phone's loopback, a fetching subcommand such as `git push`, inline code that opens a socket, `/dev/tcp`, a URL given to a program that opens it, or a command Locus can't read, such as `eval`, a runner like `watch` or `su -c`, a variable like `GIT_SSH_COMMAND`, or awk's `system()`), and a command's output counts as outside content when that reading finds it positively reaches the network (a command Locus can't read asks, and taints only when it names a network client or a URL) or when it reads outside the workspace, which is a reading of the command and not a network block: proot runs under the app's own UID, so a script on disk, a build tool that downloads, an obfuscated program, settings made earlier (a git alias, a proxy variable, `~/.curlrc`) or a process started earlier can still reach the network (unreleased, #612, #618); MCP and connector reads and web search queries aren't gated, because the user chose those destinations; and `fetch_url`'s private-address check is pinned to the connection: its HTTP client's own DNS lookup refuses any private answer, so DNS rebinding fails at connect time (docs/design/network.md). The browser is not covered: it opens local pages on purpose.

## Saved site logins

Settings → Saved logins keeps a username, password and optional authenticator (TOTP) key per exact origin (`scheme://host[:port]`), in the encrypted vault. The agent asks Locus to fill one with `browser_login`, and never sees the values. Locus fills one only when all of these hold:

- the browser's own record of the top frame equals the saved origin exactly: no subdomains, no other port, and HTTPS unless it's the phone's loopback;
- the password goes into the one visible `type=password` field of a sign-in form (not a sign-up or password change), whose form submits to the same site;
- the code is computed on the phone (RFC 6238) and goes only into a one-time-code field;
- once the run has read outside content, the user named the site in this chat or the chat opened it before reading anything.

The first fill per site asks; "Always" is a remembered approval for that origin. Submitting the form still asks. Every browser result is scrubbed of saved passwords, keys and current codes, as a backstop against a page that echoes them.

The save prompt reads a password the user typed into a page. It does so only from trusted keyboard input into a password field, in the top frame, through the page helper that ran before the page's scripts, and keeps the value in memory until the user answers.

CAPTCHAs, passkeys, SMS and app approvals, "Sign in with Google" consent and payments always go to the user. Design and limits: docs/design/browser.md, "Saved logins".

## Hidden characters, MCP tool pinning and links

**Hidden characters.** Some text reaches the model with characters a person can't see:

- Unicode tag characters (U+E0000–E007F);
- bidi controls;
- zero-width and other invisible format characters;
- runs of variation selectors.

These characters are removed from every tool result that carries outside text, from page text and snapshots, MCP descriptions and schemas, file reads, SKILL.md on import, and memory saved by a run that read outside content. The result then says how many were removed. Joiners that emoji, Indic and Persian scripts need stay. Other files in a skill keep their characters, and the import review names each file that has some. See docs/design/taint.md, "Hidden characters".

**MCP tool pinning.** The tools an MCP server offers when it's first connected are pinned by a hash of name, description, input schema and hints. A tool that later changes, and any new tool, is held back from chats until the user approves it in Library → Connectors, after reading a diff. An approval applies to chats created after it. The pins are sealed with the tool permissions; if the seal breaks, every tool waits for review again. See docs/design/mcp-connectors.md, "Tool pinning".

**Links in replies.** A link in a reply asks before it opens, showing the full address with its host picked out, in either of these cases:

- the reply was written after the chat read outside content, and the host isn't one the user named or set up;
- the query and fragment are longer than 40 characters;
- it isn't a web, mail or phone link.

Remote images in replies are never loaded. See docs/design/taint.md, "Links in replies".

In scope:

- hidden text reaching the model through one of these paths;
- a changed or new MCP tool reaching a chat without the user's approval, or reaching a chat started before the approval;
- a reply link that opens without asking in one of the cases above.

## Secret scrubbing and shared copies

`SecretScrubber` (core/agent) is the one scrubber behind the "What was sent" viewer, the Activity log, Diagnostics, the publish page, chat exports and shares. It replaces the vault's values (and the parts of structured ones) and credentials found by pattern: values after a credential's name (`Bearer …`, `password=…`, `DB_PASSWORD=…`, `client_secret: …`, `"token": "…"`, labelled AWS secret keys and session tokens) and the shapes of known keys (OpenAI-style `sk-…`, Stripe `sk_live_`/`rk_live_`, GitHub, Slack, Google, Telegram, GitLab, Hugging Face, Groq, JWTs, AWS key ids, Bedrock API keys, private key blocks). Names in prose and code (`max_tokens: 4096`, `val token: String`) are left alone, so a value that looks like code (`process.env.KEY`, a plain word after a space) isn't scrubbed either. Every pattern runs in time linear in the text.

Share chat (Markdown and PDF), Save to workspace, exporting several chats, Share reply (Markdown and picture) and Share full text all go through it with the vault's values; their copies wait in `cache/exports` for the app they were shared to. Each new copy and Locus's start clear those older than an hour, and the folder is emptied when Locus locks (with Lock Locus on). Deleting a chat deletes its copies; one younger than two minutes, which the app it went to may still be reading, is deleted a few seconds after it turns two minutes old (if Locus is stopped before then, it goes with the hour's clearing). Once another app has a copy, Locus can't take it back.

Pictures can't be scrubbed. One an MCP server returns is re-encoded without metadata, but any text drawn in it reaches the model (when it sees images) and a published page (when tool results are on) as it is.

In scope: a share or export path that skips the scrubber, or text that makes a scrubber pattern take seconds.

## Pictures from MCP servers

A picture in an MCP result is untrusted input (docs/design/mcp-connectors.md, "Pictures in replies"): typed from its bytes, PNG, JPEG, GIF or WebP only, at most 4 per result, 10 MB and 50 million pixels each (checked before decoding), decoded sub-sampled and re-encoded off the main thread. It reaches the model only when the model is known to see images; otherwise only the user sees it. Each reply is capped at 16 MB, the SDK's own frame limit: a reply body in all, a local server's line, and only the standalone GET event stream per event; an error reply is cut to 64 KB. It reaches the model only when the model asked for each request is known to see images, at most 20 such pictures and 15 MB of them at once. In scope: a picture that crashes Locus or runs it out of memory, one that reaches a model that can't see images, a name or path taken from a server, or a reply that gets past the cap.

## Files and links from MCP servers

A file in an MCP result (an embedded resource or a sound) is saved in the workspace's `inbox/connectors/<connector>/` (a project chat's own folder), never through a link and never over another file, at most 10 per result and 10 MB each (checked before decoding), and at most 100 MB in each `inbox/connectors/` folder. Its type comes from its bytes; a name whose extension claims another type is corrected, HTML and SVG are kept as `.txt`, and names are cleaned (last segment only, no `..`, separators, hidden or reserved characters, nothing named like an agent's rules file). Read-only and scheduled runs save nothing. A local server's environment values are scrubbed from text files, links and names before they're written or shown, and a file of another type holding one is refused. A `resource_link` is never fetched; only an http or https one can be tapped, and the tap goes through the link check. In scope: a server's file written outside its folder, over another file or through a link; a disguised file that Open hands to a viewer as its claimed type; a file an agent then reads as instructions; a link Locus fetches, or one of another scheme that opens; a server's secret in a saved file, link or name; a way past the size or count limits.

## Skill manifests

A skill can declare in its SKILL.md frontmatter the tool groups it needs, the network hosts it contacts, its dependencies, its version and a hash of its files. Import shows this in plain words before anything is saved. Once a declared skill is loaded, any call it doesn't declare asks first ("Not declared by skill X"), and scheduled runs refuse it. An update that asks for more needs the new permissions accepted first, and a content change without a new version is flagged. Skills without a manifest keep the user's normal permissions and are marked "Undeclared". The host list isn't enforced on `run_command`'s own network access. See docs/design/skill-manifests.md.

## What the model provider receives

Locus has no server. Your messages, attachments (files, photos) and what the agent reads for you go to the chat's model provider, the one you chose: calendar events after you allow calendar access (a calendar-triggered task also sends the event's title, location and description), a contact you pick, email, pages read with `fetch_url`, `web_read` or the browser, files, and memory notes. A model on the phone keeps all of it on the phone. Helper, reviewer and backup models, when set, receive the parts of a chat their jobs need and are your own providers too. Secrets never reach the model. Providers can be plain `http://` (a model server on your own network), which the app allows and the provider editor warns about for public addresses; the provider's own retention is under its policy. The privacy map (Settings → About & privacy → Where your data goes) shows this for the current settings, and [the Play Data safety answers](docs/play-data-safety.md) are built from it.

## Update check

The update check is off by default. When the user turns it on (in setup or Settings → About & privacy), Locus makes one unauthenticated request about once a day on Wi-Fi to `https://api.github.com/repos/springmusk026/locus/releases/latest` (with beta versions on, `https://api.github.com/repos/springmusk026/locus/releases?per_page=20` instead, since GitHub's latest release leaves pre-releases out), with a fixed `User-Agent: Locus-update-check` and no token, cookies, version or device details. GitHub sees the IP address, as for any request. **Check now** makes the same request on demand. Both addresses are constants in code, not settings.

Before an update is installed, Locus checks the downloaded APK's SHA-256 against the release's `SHA256SUMS.txt` (or GitHub's asset digest), then checks that it's `dev.locus`, newer than the installed version and signed with the same key. Android's installer still asks the user to confirm, and refuses a different key anyway. The checksums come from the same release as the APK, so they catch corruption and swapped files, not a compromised release account; the signing key is the defence against that. Builds made with `-Plocus.updateCheck=false`, debug builds and installs from an app store don't install updates themselves. See docs/design/updates.md.

In scope: getting Locus to install, or offer to install, an APK that isn't a newer Locus signed with Locus's key, or to send anything about the user or the phone with the check.

## Release builds

How a release APK is made, from 0.1.6 (details in docs/RELEASING.md):

- **The key is kept apart from the build.** One job runs the tests and builds unsigned APKs with read-only access and no secrets. A separate job, in the `release` environment, signs them with `apksigner`, writes `SHA256SUMS.txt` and publishes. It runs no project code, so a compromised dependency or Gradle plugin in the build can't read the key.
- **Dependencies are checked.** Gradle verifies the SHA-256 of every dependency, plugin and build-logic artifact against `gradle/verification-metadata.xml`, in CI and in the release build.
- **Actions are pinned** by commit SHA in every workflow; Dependabot proposes updates.
- **Build provenance.** Each release's APKs and mapping have a signed SLSA provenance attestation. `gh attestation verify <apk> --repo springmusk026/locus --signer-workflow springmusk026/locus/.github/workflows/release.yml` shows the commit and workflow run that built it. The release key's SHA-256 certificate fingerprint is `0fc4ab07aa5522dfabac92d818fd5cf075ead96da4e2b40a757ac80541490e1b`.

In scope: a way for code in the build job, a pull request or a workflow on a branch to read the signing key or publish a release.

## Providers the agent drafts

The agent can't add a model provider; it can only **draft** one with `provider_draft` (docs/design/provider-drafts.md), for the user to review in Settings → Models:

- The tool takes a name, an API type, a base URL, optional model ids and optional non-secret headers. It has no key argument, refuses key-like values in every field (the transcript scrubber's patterns, vault values, other known key prefixes, long random tokens) and credential headers, and accepts only https addresses (plain http only to this phone or the local network, flagged) without a login, query or fragment.
- A draft is kept apart from the providers. No chat, helper, backup model or model list can use it, it is never the default, and nothing is sent to its address. It records the chat that drafted it and whether that run had read outside content.
- Only the review sheet's **Approve** turns a draft into a provider, saved and sealed exactly as one the user typed in, with the key the user pastes there. No tool, Telegram button or voice answer can approve one. A drafting call in a run that read outside content always asks, in Locus only.
- The review shows the destination host first, in the caution tone when it isn't a known provider and the user didn't name it, and warns when the draft was made after reading a web page, an email or another outside source.

In scope: getting a drafted address to receive a request or a key without the user's Approve in the review sheet, getting a key into a draft or the transcript through `provider_draft`, or approving a draft from outside the Locus UI.

## Linux commands and the app's uid

Locus's Linux system (Alpine under proot) runs as **the app's own Linux user**. proot translates paths; it isn't a sandbox. So Linux commands, packages they install and local MCP servers run with the app's privileges, except where the measures below stand in the way. docs/design/linux-isolation.md has the details.

What's blocked:

- Locus's processes are non-dumpable. The kernel then refuses same-uid access to their `/proc/<pid>` entries: open files, memory, environment, `cwd`/`root`/`exe`. It also refuses `ptrace` and `process_vm_readv`.
- proot additionally hides `/proc/<pid>` of every Locus process and thread with an empty directory, and hides the binder devices. Without binder, Linux programs can't call Android services (the Keystore among them) as Locus.
- Tool policies, the AI reviewer's settings and connector approvals are sealed with an HMAC key kept in the Android Keystore. If they're changed outside Locus, Allow overrides are dropped, the reviewer is turned off, changed connectors go back to drafts, and the user is told. Remembered approvals, the Telegram chat and remote mode are sealed with them.
- Active skills, helper definitions and the persona files (what tells the model what to do) are sealed with a Keystore key of their own. A skill or helper changed, added or removed outside Locus is taken out of use: the changed version waits in Library as a draft marked "Changed outside Locus", the version the user approved is put back from a kept copy, and the user is told. A changed persona file is held for review in Settings → Agent → Agent identity, and new chats keep the saved version. Nothing changed outside Locus is loaded into a prompt until the user approves it.
- Provider addresses, proxies, imported CA certificates and SSH machines (address, user, host key, alias and login method) are sealed with a Keystore key of their own. A seal made before the alias and login method were sealed is still accepted when it matches, and is resealed, so an update doesn't ask for host keys again; until that older format is dropped, an old seal copied from before the update and put back with the endpoints unchanged lets an alias swap through (docs/design/linux-isolation.md). Two machines can't have aliases that differ only in case, and the SSH and SFTP approval cards show `user@host:port` beside the alias. If they're changed outside Locus, nothing is sent to that provider until the user saves it again, proxies and certificates are removed, and SSH host keys must be confirmed again. Provider drafts (below) are sealed with them; a broken seal drops every draft.
- Saved keys (the vault) and the saved automatic-backup password are encrypted with keys wrapped by the Android Keystore. When the Keystore can't make or use its key, the encryption library Locus uses (Tink) would keep the key unencrypted in Locus's files instead; Locus never accepts that. The saved keys or the backup password stay unavailable and are tried again later. A key an older version of Locus stored unencrypted is treated as lost: the user resets saved keys and enters them again, or enters the backup password again.
- Locus checks for symbolic links a Linux program left in the rootfs, `/tmp` or `/workspace` before it deletes, copies or writes there (removing Linux, Repair, Reset DNS, a restore, the trash, `copy_path`, the file tools, saved command output), and before it binds a folder into Linux. Such a link can name any of Locus's own files, because proot keeps a link's target as written. Writes into the workspace (the file tools, helper reports, saved artifacts and command output) open the file with `O_NOFOLLOW` and, before writing, check through `/proc/self/fd` that the open file is the intended one, so swapping a folder for a link doesn't redirect them. Deletes, copies and binds are still checks on paths, so a Linux program still running and swapping a folder for a link at the right moment can win those races; the design doc lists where.
- Linux programs get a fixed, cleared environment and no file descriptors beyond stdin, stdout and stderr.

What isn't, by design:

- `/workspace` and `/tmp` are shared read-write with Linux.
- All Linux processes share one uid, so they can see each other. A local MCP server gets its secrets as environment variables, because that's what standard MCP stdio servers read. Its process tree is hidden from every Linux command, terminal and server started after it, and its secrets are scrubbed from command output and from what servers return to the model, but a Linux program started earlier, one that reads its memory by pid with `process_vm_readv`, or one that modifies the server's installed package can still get them.
- Linux has the app's network access.
- The seals detect changes to permissions, connectors, endpoints, skills, helpers and the persona; they don't encrypt anything. Memory, project instructions and custom instructions aren't sealed.

### Known limitation: one user for Locus and its Linux

The measures above make it hard for a Linux program to reach Locus, but they are not a boundary the kernel enforces between two users. Locus and every Linux program run as the same Android uid, so:

- Anything that gets past proot's path translation, a kernel or proot bug, or a route we haven't thought of (an fd, a socket, a file Locus shares into `/workspace`) acts with Locus's full privileges: its files, its database, its network access.
- Locus's own state files can't be named from Linux today, but nothing below proot stops a same-uid process from opening them. These include settings, the database, agent-home and the Telegram inbox. The seals only detect changes to permissions, connectors, provider addresses, the Telegram inbox, skills, helpers and the persona; they don't hide anything.
- Races are possible. Writes into the workspace are race-free against a swapped link on Android (`O_NOFOLLOW` and a check of the open file's real path), but deletes, copies and binds check paths first, and a Linux program working at the same moment could still swap a folder between the check and the use.

Treat Linux as code you chose to run with Locus's rights, and install only what you trust. Running Linux under a separate uid is on the roadmap (docs/ROADMAP.md, "Known limitations").

Reports in scope: a Linux program reaching Locus's private files, memory or Keystore keys; getting past a seal without the user being told; or reaching Android services through binder.

The long-term fix is to run Linux under a different uid. The design doc compares a companion APK, an isolated process, `sharedUserId`, in-uid hardening and the Android Virtualization Framework, and recommends staying in one uid for now, with the conditions that would change that.

## Notification actions

Locus's "needs you" notifications carry buttons (docs/design/needs-you.md). Apps with notification access, and devices the phone's notifications are bridged to (a watch, a car), can press those buttons too, also while the phone is locked. They can answer Deny, Stop, a coding agent's Reject and Locus's own questions. Allow, Continue and a coding agent's answers (its Allow, a choice, Reply) act only after the phone is unlocked, never for a locked chat, and, with Lock Locus on (where those buttons aren't shown), only while Locus's own session is unlocked; otherwise nothing is answered, the request keeps waiting, and its notification alerts again so its tap opens Locus on the chat. Until Locus has read the lock's settings, every notification, the status notification's Live Update included, treats every chat as locked and the lock as on. See docs/design/app-lock.md, "Notifications".

## Out of scope

- Problems in the model providers themselves.
- Actions the user explicitly approved, or tools the user set to Allow.

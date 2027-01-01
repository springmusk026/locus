# Encrypted backup and restore

Settings → Backup & restore writes one `.locusbackup` file to a place the user picks with the system picker (Storage Access Framework), and restores from one. Locus has no server, and `allowBackup` stays `false`, so Android's cloud backup never sees the data. Code: `core/backup` (a module above `core/data`; `AutoBackupWorker` keeps the package `core.data.backup`, since WorkManager saves its full name), `core/data/.../restore` (what the code below shares with a restore), `core/database/DatabaseBackup.kt`, `feature/settings/Backup*.kt`.

## What's in a backup

| Part | Source | When |
|---|---|---|
| `manifest.json` | App version, schema version, time, and each part's file count and bytes | Always, first entry |
| `database/locus.db` | `VACUUM INTO` snapshot of Room's database, cleaned of keys when the vault is left out ("Chats without keys") | Always |
| `settings/settings.json` | The settings DataStore file | Always (if it exists) |
| `agent-home/…` | Memory, skills, workflows, saved prompts (`prompts.json`), connectors, helpers, persona files, the skill, connector, helper and persona drafts waiting for review (`skills-drafts/`, `connectors-drafts/`, `agents-drafts/`, `persona-drafts/`), history | Always |
| `workspace/…` | The workspace folder (symbolic links skipped), chat attachments included: they are copied into its `inbox/` (a project chat's into the project's `inbox/`), and so are the files MCP servers returned (`inbox/connectors/`, docs/design/mcp-connectors.md) | Toggle, **off by default**, size shown |
| `vault/secrets.json` | Every vault entry, decrypted from the Keystore-wrapped store | Second toggle, **off by default** |

Not included: the Linux root filesystem, on-device models, the workspace trash, caches and WebView data. They are large, rebuildable or device-bound. The backup takes only the parts above (`BackupManager`, `BackupArchive.plan`), so these stay out too:

- `files/published-pages.json`, the list of pages Locus published (`PublishedPagesFile`). The pages stay live on their host, but on a new phone Locus doesn't know them, so they can't be updated or unpublished from Locus.
- `files/remote-sync/`, what Locus last agreed with a linked SSH machine for each project (`RemoteExecution`, docs/design/remote-execution.md). A restore that replaces the workspace removes this phone's copy too ("Applying a restore").
- The `task_times` preferences file (`TaskTimes`): each daily task's time of day, its planned next run and when a trigger's extra check is due. A restore leaves this phone's file as it is: a restored task that has an entry here keeps its time, and entries of tasks that are gone are dropped when the schedules are set up again.
- Pictures MCP servers returned (`files/connector-images/`, `ConnectorImages`), like view_image's `tool-images/` and the browser's kept pages: a restored chat shows the image icon in their place. The pictures in a model's own replies are in the same folder ([reply-pictures.md](reply-pictures.md)): one that matters should be saved to the device. The in-app note says so.
- Chat composer drafts, the text typed and not sent (`noBackupFilesDir/drafts`, `ChatDrafts`).
- Agent chats' full texts of shortened items (`noBackupFilesDir/agent-full-texts`, `ExternalFullTexts`): a restored agent chat shows those items shortened.
- The changes card's per-edit history (`noBackupFilesDir/change-history`, `ChangeHistory`): the cards come back with their net diffs only.

The workspace toggle is off by default, and automatic backups use the defaults, because attachments and project files can be large. Its text names chat attachments ("The agent's files and chat attachments"). A backup without the workspace brings chats back without their attached photos and files. Restored on the same phone they are still there, since a restore leaves a part the backup doesn't have untouched.

The vault's own file can't be copied: it's encrypted under a Keystore key that never leaves this phone. With the toggle on, its entries go into the zip and so are encrypted only by the backup password. The UI says so: anyone with the file and the password gets the keys. With it off, a restore keeps the keys already on the phone.

With it off, keys inside connector files stay out too (#709, #752, #827). Hosted MCP services often put the key in the address (`https://…/s/<key>/mcp`, `?api_key=…`), people paste keys into a local server's command line, and the connector files that hold them are in agent-home, which every backup includes. So without the vault, each connector file under `agent-home/connectors/`, `connectors-drafts/` and `history/connectors/` goes into the zip cleaned as described in "Connector files without keys" below, with what was taken out replaced by `REMOVED`. The phone's own files are unchanged. After a restore, the restore notice names the active connectors that need something typed in again. `ConnectorKeysBackupTest`, `CommandLineKeysTest`, `NoKeysBackupFileTest`.

### Connector files without keys

`ConnectorAddresses.withoutKeys` cleans each connector file (`BackupArchive.plan`, only when the vault is left out):

- **`baseUrl`** (`AddressSecrets`, then `SecretScrubber`): the user and password go; the value of a query or fragment parameter goes when its name is key-like (the names the Activity log redacts, `key`, `code`, `auth`…, and the rules below, read after percent-decoding, so `api%5Fkey` counts), when the value is itself an address that holds a key (`?next=https%3A%2F%2Fu%3Apw%40…`), or when it holds a key-shaped run; a path or fragment part goes when it is, or holds after splitting at `:`, `=`, `,`, `;`, `@` and `+`, a key-shaped run (20 or more letters, digits and `_-.~%` with upper and lower case and digits, or 32 or more; never a UUID), so `https://api.telegram.org/bot<id>:<token>/` loses `bot<id>:<token>`. Then `SecretScrubber`'s patterns (with `REMOVED` as the label) run over the result, so a Slack token or `sk-…` key in any part goes too.
- **`description`**: one Locus wrote is rebuilt from the cleaned address's host (`ConnectorDescriptions.safe`); every address in it is cleaned as above, and `SecretScrubber` runs over the rest.
- **`local.command` and `local.args`** (`CommandLineSecrets`): see below.
- **Fail closed.** A file that isn't a JSON object (not JSON at all, or a list) is left out of the backup; so is one whose cleaning throws. A `baseUrl`, `description` or `local` that isn't a string (or, for `local`, an object), a `command` that isn't a string and `args` that aren't a list are left out of the file; an argument that isn't a string becomes `REMOVED`. A file never goes in as it was because it couldn't be read. A file is always written as it was parsed, so a key in a duplicate member doesn't go in either. Restoring such a backup works: a connector missing its `local` or `command` simply doesn't load, as it wouldn't have on the phone either, and the restore notice names it.
- **`connectors/.seal`** is left out: it lists each active file's SHA-256 as it was, and with the cleaned file in hand a short password (`--pin 1234`) could be found by trying values against that hash. A restore writes a new seal for the restored files anyway (`PolicyIntegrity.sealRestored`).

**The command line.** `command` is one shell line; each of `args` is one word, passed after it as LocalLaunch quotes it, so they're read as one run and a flag at the end of `command` (or of one argument) takes its value from the next argument. `ShellWords` splits `command` the way `/bin/sh` reads it: single and double quotes, `$'…'`, backslashes, quotes in the middle of a word (`--token="Bearer x"`), empty words, `${…}`, `$(…)` and backticks kept whole, operators (`;`, `&&`, `|`, `>`, parentheses) as their own pieces, and a `#` that starts a word as a comment, to the end of its line (read as a command line and as free text). Each word keeps its place in the line, so a line with nothing to take out comes back byte for byte; a word that changes is written back whole, with balanced quotes in the style it had. Each word is judged once (`WordSecrets`):

- a flag and its value: `--name=value`, `--name value`, `-name value`;
- a `NAME=value` assignment, also after `--env` and `-e` (`--env=API_KEY=…` too);
- a header: after `--header`, `-H` (also `-H"Name: v"` and `--header=Name: v`), and a bare `Name: value` word; a header split over words (`-H Authorization: Bearer abc`) is followed word by word;
- JSON (`JsonSecrets`): an argument or a flag's value that starts with `{` or `[` is parsed with kotlinx.serialization; a member under a key-like name loses its value (everything inside it, numbers included), a `value` beside a `name`, `key` or `header` that is a credential's goes; a `command` and `args` pair (another server's, as in an `mcpServers` config) and any list of plain values are cleaned as a command line, every other string is read as an argument; names, numbers, booleans and harmless members stay;
- an address, as for `baseUrl`;
- `sh -c '…'`, `bash -lc "…"` (any of `sh`, `bash`, `zsh`, `dash`, `ash`, `ksh`, `mksh` with a flag that includes `c`): the next word is cleaned as a command line of its own; so is the inside of a `$(…)` (six levels at most; deeper, it goes whole);
- last, a word that looks like a key on its own: the key-shaped rule above, with a digit in it, or 8 to 64 letters and digits that switch between the two four times or more (`a8f3k2m9x1`). A git revision stays after `--rev`, `--ref`, `--commit`, `--sha` or `--branch`, and at the end of a git repository's address, after `@` or `#`.

Then `SecretScrubber` runs over each word, each whole argument and the whole line; whatever it finds goes too. A find that spans words (`client_secret = abc123…`) takes the word where it starts. A word or an argument with spaces in it (`ssh box "srv --api-key …"`) is also read word by word, whatever the first pass changed (its quotes are its own characters, so only the quotes at a word's ends are read past); from a `{` or `[` that starts JSON in it on, it's read as JSON, and goes when that doesn't parse.

**Names.** `KeyNames` (core/model; approvals use it too) splits a name into words (`--api-key-file` is `api key file`, `apiKey` is `api key`) and, after `SecretScrubber`'s rule, looks for a credential's word:

- a credential's name holds, anywhere and with trailing digits ignored (`GITHUB_TOKEN_RO`, `API_KEY_2`, `--password2`), `token`, `secret`, `password`, `passwd`, `passphrase`, `pwd`, `pass`, `apikey`, `authorization`, `cookie`, `pin`, `otp`, `sig`, `signature`, `sid`, `credential(s)`, `bearer`, `pat`, `jwt`, `cvv`… or in `key` after another word (`api-key`, `X-Api-Key`, `license-key`, but not `public-key` or `sort-key`); one-word names ending in such a word count (`githubtoken`, `dbpass`; not `bypass` or `compass`), and so does a card number. Its value goes whatever its shape, also when it starts with a dash and isn't a plain flag (`-S3cret9`), a plain number too (`--password 12345678`, `--pin 1234`, `--token 123456`).
- `auth`, `session`, `code` and `key` on their own (and `--basic-auth`, `--auth-code`, `--otp-code`) are ambiguous: a mode stays (`none`, `stdio`, `oauth`, `basic`, `bearer`, `token`, `env`, `true`, `false`, `on`, `off`, `auto`, `http`, `sse`, `local`, `remote`…), anything else goes.
- a name whose last word says where or what the value is (`-file`, `-path`, `-env`, `-name`, `-url`, `-uri`, `-dir`, `-id`, `-type`, `-mode`, `-limit`, `-timeout`, `-port`, `-header`, `-audience`, `-version`…) is a plain one: `--api-key-file /run/k`, `--token-url …` and `--api-key-env BRAVE_KEY` stay. So do counts of tokens (`--max-tokens 4096`, `--prompt-tokens 200`; a bare `--tokens` loses its value), `--tokenizer cl100k`, `--exit-code 0` and `--country-code US`. The value of a plain name is still read as a word of its own (an address, JSON, a key-shaped word).

**What a credential's value keeps.** Nothing, except: a variable (`$TOKEN` in capitals, `${TOKEN}`; `$db_token` and `$up3rS3cret` go, and a password in the shape of `$NAME` stays); a scheme before the key, which stays while the key goes (`Bearer REMOVED`, `Token REMOVED`; `Bearer $TOKEN` stays whole); a `${NAME:-default}`, which keeps the variable and loses the default (`${TOKEN:-REMOVED}`); and a `$(…)` whose command reads a key from somewhere else (`cat`, `head`, `tail`, `pass`, `gopass`, `op`, `security`, `secret-tool`, `gpg`, `bw`, `vault`, `aws`, `gcloud`, `az`, `printenv`, `jq`, `kubectl`, `doppler`, `sops`, `keyring`), with its own line cleaned. `$(echo hunter2)` goes, and so does a reader followed by another command (`$(cat f || echo …)`). A plain path stays under a key file's flag (`--ssh-key ~/.ssh/id_ed25519`, `--tls-key /etc/ssl/srv.key`), not under `--api-key`, `--token` or `--password`. A value of any other shape goes whole: under `--password`, `"correct horse battery"` becomes `REMOVED`, not `"REMOVED horse battery"`.

**One-letter flags.** `-p`'s value goes, as the next word, attached (`-phunter2`) or after `=` (`-p=hunter2`); a longer single-dash flag of letters only (`-port`, `-password`) is read as a name; a package (`-p @scope/pkg`) stays. `-u` and `--user` keep the user and lose what follows a colon (`-u alice:REMOVED`, also `-ualice:…`; a user and group id, `-u 1000:1000`, stays). `-H` takes a header and `-e` an assignment. Every other one-letter flag takes no key: its value is read as an ordinary word. In particular `-k` (curl's `--insecure`), `-t`, `-a`, `-s`, `-c` (outside `sh -c`), `-x`, `-d`, `-i`, `-o` and `-v` are not treated as key flags.

**What can't be read goes.** A quote, `${`, `$(` or backtick that never closes: the word from where it opens to the end of the line becomes `REMOVED` (and the part before it too, if that holds a key). Text that starts like JSON but doesn't parse, under any name: `REMOVED`. A `$(…)` inside a word that never closes: `REMOVED` from there.

**Limits.** Known and accepted:

- The rules read words, not programs. A key passed in a form they don't know (a positional argument a server reads as its key, a short word after a one-letter flag other than `-p` such as `-t abc123`, unless it switches between letters and digits four times or more, as `a8f3k2m9x1` does, a flag of letters only like `-phunter`) stays unless `SecretScrubber` or the key-shaped rule knows it. Short key-like values that aren't under a key-like name aren't recognised.
- Over-removal is preferred: a `-pin123` or `-password2` goes with the word after it, since it can be a flag or a password after `-p`; a path with a blank in it goes under a key file's flag; `-p 8080` (a port, for some programs) goes; a commit's short hash elsewhere in a command can go; text that looks like JSON or a brace expansion (`{a,b}`) but doesn't parse goes; a long mixed-case word with digits goes; a `$(…)` under a key-like name goes unless its command is one of the readers above.
- Nesting deeper than six levels (`sh -c` in `$(…)` in JSON…) goes whole.
- A connector whose whole file was left out isn't named by the restore notice: nothing in the backup says it existed.
- Only `baseUrl`, `description` and `local` are cleaned. A connector's `operations` (paths an agent wrote), `script` and `auth` (which names a vault entry, never its value) go in as they are, and so do members of `local` other than `command` and `args` (`env` lists variable and vault entry names only).
- Elsewhere in the backup, the database holds what was said in chats: an agent's `connector_create` call (its `connector_json` argument holds the whole connector) and its result ("runs `<command>`"). Since #847 those are cleaned too, with this same code for the connector and with what it removed taken out of the rest of that chat; see "Chats without keys" below.
- A restored command shows `REMOVED` where the key was, and a restored server with `-p REMOVED` or `--api-key REMOVED` starts and fails until it's set up again.

Agent-home's temporary files are left out of every backup (#744): `.locus-<number>.tmp`, which an agent-home save writes and renames over its file (`writeAtomically`), and `.<name>.tmp` in the global or a project's `memory/`, the name memory notes used before. One exists only when a process died mid-write; one in `connectors/` would hold a connector's address uncut, since the scrubbing above reads `.json` files. `AgentHome` deletes such leftovers when it starts, outside `history/` (`AtomicTemps`).

## Chats without keys (#847)

With "Include keys and passwords" off (`BackupOptions.includeVault = false`, and every automatic backup), the copy that goes into the backup loses the keys Locus recognises, wherever they were typed, proposed or printed. The live database, agent-home and settings are never written. A backup with the keys takes none of these steps and pays nothing: its zip holds the same bytes as before.

**What counts as a key.** `SecretScrubber` with the vault's values (`SecretStore.valuesOrThrow`; while the vault can't be read there are none, the patterns still run) and all its patterns, plus the Activity screen's rules for addresses (`AuditRedactor.withAddressSecrets`: the password in `scheme://user:password@host` and secret query values such as `?code=`, `&sig=`). What it finds becomes a label: `[secret]` in text, `AuditRedactor`'s `[redacted: …]` in a call's arguments, `REMOVED` in a connector. What `SecretScrubber` finds is the same everywhere it is used.

**A cheap first look.** `ScrubAnchors` (core/agent) reads a text once (an Aho-Corasick automaton over ASCII) and says whether any rule could match. It has an anchor for every pattern (`bearer`, `basic`, `key`, `token`, `secret`, `passw`, `authorization`, each token shape's prefix, `eyJ`, `private key`, `://`, the Activity log's query names and form-field words…), a run of 8 or more digits before `:` (Telegram), and each vault value's longest run of printable ASCII characters other than `"`, `\` and `/`, which JSON escaping can't change, so a password with symbols is looked for too. A vault value without a run of 4 such characters, a `\u` or `\/` escape, a character a person can't see, or a letter outside ASCII that Android's case-insensitive regex folds into ASCII ones (`AnchorMachine.FOLDED`), makes every text a yes. A text it says no to isn't parsed. How often it says no with real chats isn't measured; words such as `key`, `token` and `://` are common in code and tool output. `ScrubAnchorsTest` proves it never says no where a scrub would change the text: every string in the `SecretScrubber*` and `AuditRedactor*` tests, and 3,000 random texts with planted keys (seed 847), each plain, as JSON once and twice escaped, and with slashes escaped as `\/`. It runs on the JVM, whose `(?i)` folds ASCII only; Android's wider folding is covered by those letters. A pattern added to `SecretScrubber` without an anchor fails it.

**Only the patterns that could match (#906).** A text the first look lets through used to be read by all 23 patterns. `SecretScrubber` now asks `ScrubGuard` first: one more pass (`AnchorMachine`, the same automaton) says which patterns' words are in the text, and only those run. For the patterns that read a name and a value it also checks what follows the name (a quote at most, up to eight spaces, then `:` or `=`; for `Bearer` a space), so prose that says "token" costs nothing more. It may be wrong one way only: a pattern can run for nothing, never be skipped when it could match.

- The words are looked for again each time a replacement changes the text, so a pattern is judged on the text it would read.
- Text with a character a person can't see runs every pattern, as before: a split key's words aren't in it as written.
- So does text with a letter Android's regex folds into ASCII. The list was checked against ICU itself (the Mac's copy, every code point against every name in the case-insensitive patterns), since the JVM's `(?i)` folds ASCII only.
- A pattern without words in the table always runs.
- `AuditRedactor.withAddressSecrets` runs its two address patterns only on text with `=` and `?` or `&`, and with `://` and `@`.

`ScrubGuardTest` keeps the old way (every pattern, in order) as the reference and compares results on every string in the scrubber's and the Activity log's tests, every key shape at the start, middle and end, in mixed case, beside other scripts, broken over lines and in JSON once and twice escaped, and 40,000 random texts of key fragments and words (seed 906).

**The database.** After `VACUUM INTO`, `SnapshotCleaner` opens the snapshot file on its own bundled-driver connection (`synchronous = OFF`, the journal in memory) and reads every table in rowid order, 32 rows at a time, checking for cancellation between batches. Every TEXT column has a rule (`SnapshotColumns`). `SnapshotColumnsTest` reads the newest exported Room schema and fails for a column that isn't listed, so a new one can't be forgotten.

- `messages.partsJson`: decoded with the app's own Json, each part's text cleaned (a text, a call's arguments, a result, a link's address (by the address rules, so ids in its path stay) and label, an attachment's name, a checkpoint's summary, recent messages and checklist, the reasoning shown, a found tool's description and its schema's descriptions), then encoded again. Ids, call ids, tool names, paths, kinds and formats stay. A row nothing changes in stays byte for byte. One that doesn't decode is cleaned as JSON or text. `searchText` is cleaned as text.
- Arguments (`ToolCall.argumentsJson`, `audit_log.argumentsJson`, `proposals.argumentsJson`): parsed, each value cleaned with its key's name taken into account (a number under a credential's name too, `{"password": 12345678}`, but not `max_tokens`), each key cleaned and kept unique, and written back of the same shape: a string stays a string. JSON in a string is read as JSON, three levels down at most. Text matching never runs on JSON that parses.
- A whole connector in an argument (`connector_json`, of `connector_create` or any tool): cleaned with the connector files' own code (`ConnectorAddresses.scrubFile`), so `--api-key hunter2` goes too. What it removed, 6 characters or more, is taken out of the rest of that chat, its Activity rows and its proposals, in a second pass over only those chats (the call's result says "runs `<command>`").
- Other JSON: a tool's result, a trigger event's payload and any JSON in a string are foreign, so every value and every key is cleaned. Locus's own JSON (`triggerJson`, `triggerStateJson`, `previewJson`, the agent chat transcript, agent-home's `.json` files) keeps its keys and the values of structural keys (`type`, `id`, `key`, `path`, `file`, call ids…), which Locus reads back. Outside Locus's own JSON, a number that is, whole, a vault value (a PIN) becomes the label string, and so does a number under a credential's name in arguments; a number that only contains a vault value's digits (a time) stays. In Locus's own JSON numbers are never touched. Booleans and null stay. JSON nested deeper than 100 levels (checked by a scan before parsing, `JsonScan`) isn't walked as JSON: it is cleaned as text, and arguments that lost something there become a small object with the label (`{"removed":"[redacted: credential]"}`), so they stay JSON. A raw payload that deep is dropped when its text holds a key. A repeated member, which a parser keeps only one of, makes the parsed and cleaned text go in, never the text as written.
- Free text, with the address rules above: tool results, titles, system prompts (the project memory is in them), task prompts and summaries, run details, project names (not folders), proposal summaries, reasons and outcomes, the reach-me outbox.
- `file_changes.diff`: the changes card reads it line by line, so each line's text after its `+`, `-` or space is cleaned on its own, and every line of a private key block from its BEGIN line to its END line becomes `[secret]`. When a diff changes, `afterSha256` (the file's hash as it was) is set to null, since it would let a short key be guessed. The card then treats the file as changed outside Locus, so undo asks first.
- Kept, each with a reason in `SnapshotColumns`: ids, roles, formats, model and tool names, states, token counts, currencies, folders and paths.
- **Raw payloads** (`messages.rawPayload`) are replayed to the provider verbatim, so their text is never edited. One that holds anything the cleaning would take out is set to null, and so is one whose message's parts changed. A Chat Completions payload is the exception: it is cleaned in place ("What a cleaned chat sends" below). Its strings, keys and numbers are read; key names count only inside a call's arguments; signatures and encrypted reasoning aren't read. In a chat where something the model sees changed (its system prompt, an earlier message's parts as the model gets them, or its payload; a change only in the reasoning shown or in a result's extras doesn't count), each later Anthropic payload loses its `thinking` and `redacted_thinking` blocks and keeps the rest, as the app's own recovery does (`AnthropicHistory.forWire`). One left with no block becomes null.

**What a cleaned chat sends.** A turn without its payload is rebuilt from its parts, as a turn from another provider is. `NoKeysChatsBackupTest` builds each adapter's request from restored chats with tools and checks every call has its result.

- Anthropic Messages: text and `tool_use` blocks from the parts, with the same ids and no thinking. A server `compaction` block in a dropped payload is gone, so the next request sends the whole chat again (more tokens once; Locus's own compaction still applies). On newer models a later turn's thinking would be bound to the old prefix, so those blocks are left out, as above.
- OpenAI Responses: `message` and `function_call` items from the parts. The reasoning items and their `encrypted_content` are gone, so the model starts its reasoning afresh. Requests are `store: false`, so nothing on the server refers to them.
- Gemini: `text` and `functionCall` parts with Locus's call ids, the first call with the documented skip signature (`GeminiContents.SKIP_SIGNATURE`), as for a reply from another format. The original thought signatures are gone.
- OpenAI Chat Completions: the payload here doesn't repeat the turn's text or calls. It holds each call's `extra_content` (Gemini's signature on its compatible endpoint) and the reasoning to send back (DeepSeek, Kimi, OpenRouter, DashScope). DeepSeek refuses a request with tools when an earlier assistant turn lacks its `reasoning_content`, so this payload is cleaned in place, not dropped (core/llm `ChatPayloadCopy`): the reasoning text is cleaned and still goes back on every turn; OpenRouter's `reasoning_details` go only when they hold a key, or when they are signed or encrypted (`bindsToPrefix`) and something the model sees changed in or before that turn; a call's `extra_content` goes only when it holds a key. A change in the turn's parts is no reason to drop it, and the calls keep their ids. A payload of another shape is dropped when it holds a key, as for the other formats. `NoKeysChatPayloadsTest` builds the DeepSeek, OpenRouter and Gemini-compatible requests from restored chats. Not tried against the real services.

**Search indexes and the second file.** Before the first write, the snapshot's triggers are dropped, so Room's search triggers don't run for each row. Afterwards they are put back from the exact SQL `sqlite_master` held. Each index whose text changed is rebuilt (`INSERT INTO <fts>(<fts>) VALUES('rebuild')`). Then the snapshot goes `VACUUM INTO` a second scratch file, so no freed page or old index segment keeps a deleted word, and the first file is deleted. A snapshot nothing changed in skips both and is used as it is. Any exception fails the backup: it never falls back to the uncleaned copy. `user_version`, Room's identity hash, triggers and indexes stay as they were (`NoKeysChatsBackupTest`).

**Files.** `BackupCleaning` reads each file as the archive would (a file gone or cut short since the plan fails the backup, #855), cleans it if it is UTF-8 text, writes the copy to the backup's scratch folder with the file's time, and gives the archive the copy. So what is checked is what is written. Binary files go as they are.

- agent-home: every text file (memory, global and per project; persona; `prompts.json`; workflows; helpers; skills; drafts; `history/`). Its `.json` files are Locus's own JSON. Connector files keep #844's cleaning. The seals `skills/.seal`, `agents/.seal` and `.persona.seal` are left out, as `connectors/.seal` already was, since they hold each file's hash as it was. A restore seals what it restores (`PolicyIntegrity.sealRestored`), so cleaned skills, helpers and persona files are trusted (`NoKeysFilesBackupTest`). In a memory whose notes changed, the undo list's fingerprints (`.undo.json`, `.profile.json`: SHA-256 of a note) are emptied. Undoing such a save after a restore says the note changed since.
- `settings.json`, field by field (`SettingsCopy`): the custom instructions, the helper prompts, provider, rule, folder and custom agent names, reminders, a rule's pattern and message and a remembered approval's value are cleaned as text. A provider draft's name, address, header values (read as a call's arguments) and chat title are cleaned too. A provider's or draft's address loses a password and secret query values, by the address rules above, and keeps the ids in its path (an AI gateway's account id). A custom agent's or rule's command is cleaned as a connector's command line. `NoKeysReviewTest` checks every string field of providers, drafts and custom agents is cleaned or kept on purpose. Ids, switches, permissions, seals, hosts and certificates stay. It's written as parsed, so it loads, and a restore seals it as before.
- The workspace (only when the user includes it) is the user's own and goes as it is. The exception is Locus's saved long tool outputs (`.locus/out/*.log`, a project's too): `WorkspaceOutputSpill` scrubs them when it writes, but with the vault of that day, so they're cleaned again.

**Exports and imports.** A chat export, a shared reply and the "What was sent" viewer already scrub with `SecretScrubber`. Chats imported from ChatGPT or Claude archives become ordinary messages, so a backup cleans them like any other. Locus doesn't keep the imported archive file.

### What can still end up in a backup without keys

Locus only replaces what it recognises. These can still be in the file:

- A key that doesn't look like one: a short password, a plain word, or a key of a shape Locus doesn't know, written where no name like "password" or "token" is next to it.
- A saved key shorter than 6 characters.
- Every saved key, when the vault can't be opened during the backup. Then only keys of known shapes and keys next to a name like "password" are replaced. The backup is still made, so its owner can always save the rest, and the screen says it wasn't checked for the saved keys: `BackupManifest.keysRead` (for the screen only, never in the file), and `AutoBackupSettings.lastKeysUnread` for an automatic one.
- Names: a chat's or a memory note's file name, a skill's or a project folder's name. Only the text inside files is cleaned.
- Anything inside pictures, PDFs and other files that aren't plain text, in agent-home and in chats' attachments.
- Your workspace files, when you include the workspace. They are copied as they are; only Locus's saved tool outputs in them are cleaned.
- In data Locus writes and reads back itself (a trigger's settings, a proposal's preview, an agent chat's transcript, agent-home's lists), the names of fields and values such as ids, paths and types.
- A password taken out of a drafted connector is also taken out of the rest of that chat, but not of other chats, and only when it is 6 characters or more.
- Encrypted reasoning and signatures in model replies that are kept. Locus can't read them.
- What a connector file keeps (see "Connector files without keys"): its operations, script and `auth` names.
- In a changes card's diff that starts inside a private key file (no BEGIN line in it), the key's lines.
- In a tool's schema from a tool search (`found_tools`) nested deeper than 100 levels, its descriptions.

### Costs

Since #906 only the patterns that could match run. Old and new, in turns in one process, on the same made-up history as below but 1,000 chats (87 MB), on a 4-core build box with nothing else running (Java 21):

| Made-up text | Clean, before | Clean, now | Whole backup without keys, before | Now | With keys |
|---|---|---|---|---|---|
| A word like "key" or "token" 1 in 60 (4 runs each) | 18.8 to 20.9 s | 1.6 to 2.1 s | 23.1 to 25.3 s | 6.0 to 6.9 s | 4.0 to 4.6 s |
| Such a word 1 in 400 (2 runs each) | 16.3 to 16.7 s | 1.4 s | 20.7 to 21.2 s | 5.7 to 5.9 s | 4.0 to 4.2 s |

The cleaned databases were the same byte for byte. Made-up text is kind to this: it has names such as "token" but almost never one with `=` after it. This repository's own 3,352 source and doc files (30 million characters) took 12.0 to 12.9 s before and 2.3 to 2.4 s now, with the same result. The table below is from before #906. With 1,000 chats of the same made-up kind (an 87 MB database, a key in 1 chat in 50; the same Mac, 2027-01-01, twice each way with the same times), the cleaning took 12.6 s with every pattern and 1.3 s with the guard, and the whole backup 15.8 s and 4.5 s; with the keys it takes 3.0 s. Not measured on a phone.

Measured 2026-12-23 with `NoKeysBackupBenchTest` (off by default; `LOCUS_BACKUP_BENCH=1`): 5,000 made-up chats of 20 messages, a 436 MB database, a vault of 15 values, on a Mac (Apple M5, 10 cores, Java 21, a 512 MB heap). Not measured on a phone, which is slower.

| Made-up text | Snapshot | Clean | Rebuild search | Second vacuum | Zip and encrypt | Total with keys | Total without keys |
|---|---|---|---|---|---|---|---|
| A word like "key" or "token" 1 in 60, a key in 1 chat in 50 | 0.7 s | 72.1 s | 1.2 s | 0.5 s | 14.4 s | 17.5 s | 88.9 s |
| Such a word 1 in 400, a key in 1 chat in 50 | 0.5 s | 62.6 s | 1.2 s | 0.5 s | 14.5 s | 15.2 s | 79.3 s |
| 1 in 60, no key planted | 0.5 s | 71.2 s | 1.2 s | 0.5 s | 13.6 s | 14.4 s | 87.0 s |

So, before #906, a backup without keys took five to six times as long, about 6 MB of database a second in the cleaning. The heap peaked at 96 MB, 42 MB above where it started. In a sampled run, about 80% of the cleaning was inside `SecretScrubber`'s patterns: a tool output of several KB nearly always has one word the first look can't rule out, and then every pattern runs over all of it. With no key planted, 12,679 rows still changed, because the made-up text has word pairs such as "Bearer function" that the `Bearer` rule reads as a key.

A backup with the keys does none of this and costs what it did. For the database, memory holds a batch of 32 rows at a time, however long the history. Files are read one at a time, each whole. Cancelling a backup stops the database between batches and the files between files. Extra disk space: when something changed, the cleaned second copy of the database sits beside the snapshot until the snapshot is deleted, so the cache needs the database's size twice for a moment. The cleaned copies of agent-home's text files and of `settings.json` are in the scratch folder too, and go with it. A snapshot nothing changed in needs no second copy.

## Choosing the password

The password is all that protects the file wherever it's saved (and, with the keys included, the keys too), so the sheet that asks for it checks it before the file picker opens (`NewPasswordSheet`, `passwordStrength` in BackupSettings.kt):

- At least 8 characters, typed twice. The too-short or too-easy message shows under the first field once something is typed and the person moves on, not at the first key.
- **Weak, refused:** fewer than five different characters ("aaaaaaaa", "abababab"), a run up or down ("12345678", "abcdefgh"), or one of the passwords anyone tries first, with digits on the end ("password1"). "Too easy to guess. Use more different characters, or a few random words."
- **Fair:** anything else under the strong mark. **Strong:** 16 characters or more, or 12 or more mixing three kinds of character.
- A meter in the strength's tone (critical, caution, live) and a line ("Strength: fair. A longer password is stronger.") sit under the first field. It isn't a guess count: it turns away the obvious and nudges towards length, which PBKDF2's 600,000 iterations then multiply.
- Both fields have show/hide (`PasswordField`), and they, the sheet and the restore password survive a rotation.

## The password in memory

The backup password opens everything in the file, the keys too when they're included, so it's handled more tightly
than other secrets in forms (an idea from a fork's "keep backup passphrase transient" change; checked 2026-12-17):

- **Not in saved state.** Other secret fields are kept in `rememberSaveable` ([design system](design-system.md),
  "Secrets in a form"). The backup and restore fields aren't: their text lives in `BackupPasswordFields`, which
  `BackupViewModel` holds. Turning the phone keeps it (the view model outlives the activity); the saved-state
  Bundle, which Android keeps for the task after the process is gone, never sees it. If Locus is killed while a
  password sheet is open, the sheet comes back empty. `BackupPasswordRotationTest` types into both sheets, recreates the
  activity from its saved state with a new holder (process death) and checks the fields come back empty, and that
  with the same holder (a rotation) they come back filled.
- **Emptied after use.** Continue on the new-password sheet hands the password to the view model as a `CharArray`
  and empties both fields; closing the sheet empties them too. Check on the restore sheet does the same, so a wrong
  password is typed again, as on a sign-in screen. Closing the restore sheet and the view model's end empty them.
- **Wiped after use.** The `CharArray` is zeroed once the backup is written or the check ends, whatever the outcome
  (as before), and when the save dialog is cancelled. PBKDF2's `PBEKeySpec.clearPassword()` and the UTF-8 copy are
  wiped in `BackupCrypto`. If Locus was closed while the save dialog was open, the password is gone with it: the
  screen says nothing was backed up and to try again (and to delete the empty file the dialog made).
- **A limit:** a Compose text field holds a `String`, which can't be zeroed. Locus drops every reference to it as
  soon as it's used, so the garbage collector can reclaim it; it can't do more without a text field of its own.
- **Never logged, never autofilled.** No backup code logs, and errors never carry the password. Both fields use
  `PasswordField(autofill = false)`: a password keyboard that doesn't learn or suggest, no password hint, and
  `ContentDataType.None`, so password managers neither offer to fill them nor to save what's typed. The backup
  password is meant to be written down or kept by the person, not by another app on the same phone as the backup.

## Automatic backups

Settings → Backup & restore → Automatic backups (#328) writes the same `.locusbackup` file as Back up now, on a
schedule, into a folder the user picks. The code is `AutoBackupRunner` (the job), `AutoBackupWorker` and
`AutoBackupSchedule` (WorkManager), `SafBackupFolder` (the folder) and `AutoBackups` (the settings screen's side).

- **Schedule.** Unique periodic work `auto-backup`, every 1 or 7 days as the user picks, replaced with
  `ExistingPeriodicWorkPolicy.UPDATE` when the interval changes and at every start (`AppStart`), and cancelled
  when turned off. Constraints: charging, device idle and storage not low. Back up now enqueues one `auto-backup-now`
  run of the same worker without the charging and idle conditions; the screen shows it running from WorkManager's
  work info. Both run through one `AutoBackupRunner` (a singleton) whose lock lets only one run write at a time; a
  second run returns "retry" to WorkManager.
- **What's in it.** `BackupManager.backup` with the default options: base data only, no workspace and no saved keys,
  encrypted with the saved password. With a locked chat, switching this on, another password or folder, and Back up now ask for the unlock
  first ([app lock](app-lock.md), "Backups"); a scheduled backup doesn't. The manual flow is unchanged; both go through the same code, which now takes
  either the chosen `Uri` or a stream. While a manual backup or a restore is under way (`BackupManager.busy()`), the
  job asks WorkManager to try again later. Agent runs don't hold it back: the snapshot is `VACUUM INTO`, as for a
  manual backup.
- **Folder.** Picked with `OpenDocumentTree`; Locus keeps a persisted read and write grant and releases the old one when
  another folder is picked. The file is created with `DocumentsContract.createDocument` in the tree's document as
  `locus-auto-YYYYMMDD-HHmmss.locusbackup` (UTC, so names sort in the order they were made), MIME
  `application/octet-stream`. A backup that fails or is stopped part-way deletes its file. A missing persisted grant,
  or a `SecurityException`, `FileNotFoundException` or `IllegalArgumentException` from the provider, is "folder lost".
  `BackupFolder` lists, creates, opens for reading and deletes by name; a delete the provider refuses (an exception,
  or `false`) throws, and so does a name several files have (some cloud folders allow it): one may be another
  phone's, so none is touched.
- **Whose backups (#861).** `AutoBackupSettings.recorded` holds, per folder URI, the names this install made there.
  A finished backup is added in the same `store.update` that clears `writing`, so a kill can't separate the two.
  Two phones syncing one folder each keep their own; files from before records, or from another phone, are never
  counted or deleted by Locus itself. Records of other folders stay when the folder changes, access is lost, or
  automatic backups are turned off and on: the same folder (the same URI) picked again carries on. A folder with a
  different URI starts empty, even if names match, since those may be copies the user made. The record is in
  `auto_backup.json`, which no backup carries, so a phone restored from another's backup starts with none.
- **Retention.** After a backup, only names that are recorded for this folder and whose whole name matches
  `locus-auto-\d{8}-\d{6}\.locusbackup` are counted, and the oldest beyond the number to keep (1, 3, 5 or 10; 5 by
  default) are deleted (`ownRetentionVictims`, over `retentionVictims`). Manual backups, renamed copies and every
  other file are never touched. The backup just written is never deleted and counts among the kept ones, even if a
  wrong clock dated another automatic backup later. A name leaves the record only once its delete worked, so a failed
  delete is tried again at the next backup. A recorded name missing from a listing stays recorded (a synced folder
  may list a file late). The record keeps the 100 newest names per folder (`MAX_RECORDED_PER_FOLDER`): without a cap,
  names of files the user deleted by hand would pile up for ever. 100 is ten times the largest number to keep, and a
  name that drops off only means Locus leaves that file alone.
- **Taking over what is already there.** After an update, on a new phone, or for a folder reached by a new address,
  the folder may hold automatic backups nothing proves this phone made. Settings lists the folder on IO
  (`AutoBackupTakeOver.unrecorded`) while the section is shown, when what is recorded changes and when a run starts
  or ends; a lost folder or a provider error shows nothing extra. When it holds unrecorded automatic backups (never
  the file being written), a note under the card says only this phone's backups count towards the number to keep
  and how many others are left alone, with "Count them too". That opens a `ConfirmSheet` saying to do this only if
  no other phone saves backups to the folder, because the oldest will be deleted after the next backup so that only
  the number to keep remain. Confirming (`countToo`) records exactly the names listed when the sheet opened that are
  still in the folder: never a file that appeared since, never the file named in `writing`. Nothing is deleted at
  confirm time. The action and the confirm are off while a backup runs. The "Copies to keep" text says it counts
  this phone's backups.
- **Its own unfinished file (#855, #861).** The file being written is noted with its folder (`writing`, `writingIn`)
  before it is made, under a name nothing in the folder has, and the note is cleared once the file is finished or
  deleted. A note still there at the next run is settled (`UnfinishedBackups`) before a new one is made, only in that
  same folder, only by that exact name and only for a name of the pattern above. A file of that name elsewhere is a
  synced or copied backup, and a note from a version without the folder deletes nothing. A process killed after
  the file was written but before the note was cleared left a whole backup under it, which the next run used to
  delete, so the file is now checked first:
  - The file is gone from the folder: the note is cleared.
  - Otherwise `UnfinishedBackupCheck` opens it, runs `BackupCrypto.open`, unlocks it with the saved password, and
    decrypts and reads it to its end in chunks, as ManualBackup's check does. It is never held in memory.
  - Whole: kept, recorded, note cleared, so it counts among the kept.
  - Read to its end and not whole (empty, no header, cut off, failing authentication, or an
    archive without its zip end record, which a failed write leaves with the encryption closed cleanly): deleted, note cleared. If the
    folder refuses the delete, the file is left and the backup goes on.
  - Can't tell: the password check doesn't match (the password was changed since), a newer format, the provider
    threw while opening or reading or gave fewer bytes than it says the file has, the time limit passed, or anything unexpected. The file is left, the note
    cleared, and the name not recorded. Nothing is deleted on doubt. The provider's stream is wrapped so its
    `IOException`s are told apart from Tink's own for a damaged or cut-off stream. A cancel is rethrown.
  - **Cost.** This only happens after a kill mid-run. The check stops after 2 minutes, looked at between chunks and
    around the whole read, so a provider that blocks keeps only its own thread. A provider may block inside one open or read for longer (it downloads the file), and
    WorkManager stops a job at about 10 minutes, so `checking` is stored before the file is opened. A later run that
    finds it gives up: it leaves the file, clears the note and goes on with the backup. So a slow file can never
    stop backups for good. A job stopped during the check (unplugged) gives up the same way next time.
  - A backup that is cancelled or fails to write still discards its own file, as before.
- **Settings and status.** In their own DataStore file, `datastore/auto_backup.json`, not in `settings.json`: a backup
  carries only `settings.json`, so a restore never brings another phone's folder or status. The last run's time and
  outcome (success, folder lost, password needed, key lost, failed with a message) show in Settings.
- **Notifications.** Only on failure, one notification on the "Backups" channel, in localized words only (the
  system's own detail, often English, shows under the localized line in Settings), posted only when notifications are
  allowed (`areNotificationsEnabled`, which is false without `POST_NOTIFICATIONS`). A tap opens Locus. The next
  successful backup takes it back. With Locus's notifications off, the section says that a failure shows only there.
- **Retries.** Problems only the user can fix (folder lost, password missing, key lost) are recorded, notified and end
  the run as a success, so WorkManager doesn't keep trying. A missing or lost password also cancels the periodic
  schedule, and it isn't scheduled again at start until a new password is saved, so nothing re-notifies daily. A write
  error (`IOException`) or a key store that isn't ready is retried up to three attempts, then recorded as failed.
- **Stopped for time (#906).** Android stops a job after about 10 minutes
  ([Manage work](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/manage-work),
  read 2026-12-23), and WorkManager ignores what a stopped worker returns, so a backup too slow for that used to be cut
  off night after night with nothing recorded or said. The runner now notes it at the stop, beside the backup's own
  cleanup, as `AutoBackupOutcome.OutOfTime`: Settings says the backup took too long, that earlier ones are kept and that
  a manual one has no such limit, and one notification a day says so. The half-written file is deleted and nothing is
  pruned, since older backups go only after a new one is whole. WorkManager tries again by itself. "For time" is the
  stop reason `TIMEOUT` or `QUOTA`
  ([JobParameters](https://developer.android.com/reference/android/app/job/JobParameters), read 2026-12-23); before
  Android 12 no reason is given, so a stop after 590 seconds counts. A stop because the phone was unplugged or picked
  up is still tried again without a word; Settings then shows the date of the last run that ended.
- **Errors in Settings.** A change that can't be saved (a broken Keystore, a full disk) shows "Couldn't save the
  automatic backup settings" instead of crashing; nothing is left half-enabled.

Tests: `AutoBackupRunnerTest`, `AutoBackupOwnershipTest` (two phones on one folder, settings from before records, a folder changed and back, a delete that fails then works, the cap, nothing in a backup carries the record), `AutoBackupUnfinishedTest` (whole kept and counted, cut-off and empty deleted, another password, provider errors, the time limit and a check that never ended leave the file while the new backup is made), `AutoBackupTakeOverTest`, `AutoBackupsTest`, `AutoBackupOthersTest` and `AutoBackupOthersScreenshots`.

### The saved password

The job needs the password without asking, so turning automatic backups on asks for it once (the same new-password
sheet as a manual backup, the same strength rules, autofill off), then for the folder; both are needed before
anything is scheduled. The password is saved (encrypted) as soon as it's entered and the setup marked pending in the
store, so the folder picker's answer finishes turning on even if Locus was killed while the picker was open;
cancelling the picker forgets the password. The old folder's grant is released only once the new folder is stored.
"Change password" replaces it, and starts the schedule again if it had stopped; older backups keep the password they were made with.

- It's encrypted with a Tink AEAD (AES-256-GCM, associated data `locus auto backup password v1`) whose keyset is in its
  own SharedPreferences file (`locus_auto_backup_tink`), wrapped by its own Android Keystore key
  (`android-keystore://locus_auto_backup_key`). Nothing is shared with the vault's keyset or key.
- It's not in the vault, which a backup can carry, and its file (`noBackupFilesDir/auto-backup-password.enc`) is
  outside everything `BackupArchive` collects (the database, `settings.json`, agent home, the workspace and the vault).
  Android's own backup is off for Locus (`allowBackup="false"`).
- The same rules as [the password in memory](#the-password-in-memory): the sheet's text is in a view model's
  `BackupPasswordFields`, never in saved state; between the sheet and the folder picker it's a `CharArray`; every
  `CharArray` and byte array is wiped after use. Turning automatic backups off deletes it.
- **Key not ready.** A Keystore failure that looks passing (`classifyKeyFailure` says temporary, or unknown while the
  Keystore key still exists) is "key store wasn't ready": retried, then reported, and the schedule stays on.
- **Key lost.** If the ciphertext is there but the Keystore key is gone or permanently invalid, or the keyset can't
  decrypt it, nothing is written
  (there is no unencrypted path), the status is "key lost", the user is notified, and Settings asks to re-enter the
  password. Saving a new one makes a new keyset and clears the error.
- **No unencrypted key.** The keyset is opened through `openKeystoreKeyset` (docs/design/diagnostics.md, "An unusable
  Keystore key"), so Locus never accepts Tink's cleartext fallback. A Keystore that can't make the key makes saving a
  password fail with nothing kept (so automatic backups can't be turned on); a saved password whose keyset can't be
  made again reads as "key lost", or "key store wasn't ready" while the Keystore key still exists. A
  keyset an older version stored in cleartext is "key lost": the user enters the password again, which makes a new
  keyset under the Keystore.

### The reminder on Home

Automatic backups are off until someone finds them, so Home offers them once (#328): "Back up your chats", with **Set up
backups**, which opens Settings → Backup & restore (Back returns to Home), and a close button. The code is
`BackupReminder` (core/backup) and `HomeBackupOffer.kt` (feature/chat).

- **When.** 20 chats, or at least 5 with the oldest two weeks old. Twenty is a history someone would miss; five over two
  weeks is someone who came back, while two weeks alone would nag a person who tried Locus once. Imported chats don't
  count (their export is a copy, and they keep their original dates), nor do scheduled runs' chats, which a task makes by
  itself. It is counted from the chat list Home already has: no message is read, and whether a backup was made is
  looked up only once there are enough chats, apart from the list, so Home never waits for it.
- **It goes for good** when it's dismissed, a manual backup was saved, automatic backups were turned on or worked (also if
  they are off again), or a backup was restored on this phone: whoever restores has one. The answer is in
  `auto_backup.json` (`AutoBackupSettings.reminderClosed` and `mayRemind`), which no backup carries. Locus kept no record
  of manual backups before this, so someone who only made those can see the card once; its text is true for them too.
- **One card.** It takes the place Quick start's setup cards have, before them, because lost chats can't be brought back
  and a skipped step can wait. While something waits for the user (an approval, a question, a budget pause, a proposal)
  or no model is connected, the place stays empty. Unread results don't hold it back: a daily task would for ever.
- **What it says is true.** Android's cloud backup skips Locus (`allowBackup="false"`), and the device-to-device transfer
  that some phones do regardless is told to leave out every file, database and setting (`data_extraction_rules.xml`;
  [Auto Backup](https://developer.android.com/identity/data/autobackup), read 2026-12-24).
- **Failing automatic backups** aren't its business: a notification and Settings say so ("Notifications" above).

Tests: `BackupReminderTest`, `HomeBackupOfferTest`, `HomeBackupOfferUiTest`, `ConversationsViewModelTest`,
`HomeScreenshots.homeBackupOffer`.

### Not done: Argon2id

Part 3 of #328, deriving the file key with Argon2id instead of PBKDF2, isn't done. It needs a new crypto dependency
(Tink has no Argon2), which needs the owner's approval first.

## File format (version 1)

```
"LOCUSBAK"          8 bytes
header length       4 bytes, big-endian, at most 16 KiB
header              UTF-8 JSON:
                    {"format":1,"kdf":"PBKDF2-HMAC-SHA256","iterations":600000,
                     "salt":"<16 bytes, base64>","cipher":"AES256_GCM_HKDF_1MB",
                     "check":"<HMAC-SHA256(master, "locus-backup v1 password check"), base64>"}
ciphertext          Tink Streaming AEAD of the zip, with associated data =
                    every byte before it (magic, length and header)
```

Keys:

- `master = PBKDF2-HMAC-SHA256(P, salt, iterations, 32 bytes)`, where `P` is the password normalised to NFC, UTF-8 encoded and written as lowercase hex. Hex makes every provider feed PBKDF2 the same bytes: providers differ on how they turn `char`s into bytes, and some older Android ones keep only the low 8 bits.
- Stream key: `HMAC-SHA256(master, "locus-backup v1 stream key")`, used as the 32-byte key of `AesGcmHkdfStreaming` (HKDF-SHA256, AES-256 derived keys, 1 MiB ciphertext segments: Tink's `AES256_GCM_HKDF_1MB`).
- Check: `HMAC-SHA256(master, "locus-backup v1 password check")` lets Locus say "wrong password" rather than "damaged". It gives an attacker nothing new: each guess still costs a full PBKDF2 run, the same as trying to decrypt the first segment.

Readers accept 10,000 to 10,000,000 iterations, so a crafted header can't stall the phone. Writers use 600,000.

## Research and choices (checked 2026-10-31)

**Tink has no password-based encryption.** Tink 1.24.0 (the version in `libs.versions.toml`) has no Argon2, scrypt or PBKDF2: the `tink-android-1.24.0.jar` contains no such classes. Tink keys are random keysets. So the key comes from the platform, and Tink does the encryption.

**Key derivation: PBKDF2-HMAC-SHA256 with 600,000 iterations and a 128-bit random salt.**
- OWASP Password Storage Cheat Sheet: "PBKDF2-HMAC-SHA256: 600,000 iterations". It ranks Argon2id (19 MiB, t=2, p=1) and scrypt (N=2^17, r=8, p=1) higher. ([OWASP](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html))
- NIST SP 800-132 §5.1: "the randomly-generated portion of the salt shall be at least 128 bits". §5.2 sets 1,000 iterations as a minimum, and up to 10,000,000 "for especially critical keys". ([NIST SP 800-132](https://nvlpubs.nist.gov/nistpubs/Legacy/SP/nistspecialpublication800-132.pdf))
- Why not Argon2id or scrypt: neither is in Tink or in Android's `javax.crypto`. Either would need a new crypto dependency (for example Bouncy Castle) or native code. PBKDF2WithHmacSHA256 is a standard `SecretKeyFactory` algorithm, provided on Android by Conscrypt; Android's reference lists it from API 26, Locus's minSdk. ([SecretKeyFactory](https://developer.android.com/reference/javax/crypto/SecretKeyFactory); the API-level table couldn't be read automatically on 2026-10-31, so confirm on an API 26 device.) The trade-off is that PBKDF2 isn't memory-hard, so a GPU attacker guesses faster than against Argon2id. The UI asks for at least 8 characters and suggests a few random words. The format records the KDF, so a later version can switch to Argon2id.

**Encryption: Tink Streaming AEAD, `AES256_GCM_HKDF_1MB`.**
- Tink's Streaming AEAD page: it's for data "too large to be processed in a single step", such as large files. Its guarantees: changes are detected, and segments can't be removed, reordered or moved between ciphertexts. ([Tink Streaming AEAD](https://developers.google.com/tink/streaming-aead))
- Tink recommends AES128_GCM_HKDF_1MB as the default and lists AES256_GCM_HKDF_1MB alongside it. The 256-bit variant matches the existing vault (`AES256_GCM`).
- Streaming means a multi-GB workspace never sits in memory or in a plaintext temp file. Each 1 MiB segment is authenticated before any of its plaintext is released. A file that's cut short fails on its last segment.
- Tink's fork-safety note says AES-GCM-HKDF streaming can reuse a nonce if a process is forked or a VM is cloned mid-encryption. ([Tink fork safety](https://developers.google.com/tink/issues/fork-safety)) That doesn't apply here: every backup has a fresh salt, so a fresh key, and Tink adds a random per-stream salt and nonce prefix.

**Database copy: `VACUUM INTO` on a connection of its own.**
- SQLite: "The VACUUM INTO command is transactional in the sense that the generated output database is a consistent snapshot of the original database." It also purges deleted content, leaving "no forensic traces" in the backup. It was added in 3.27.0. ([VACUUM](https://www.sqlite.org/lang_vacuum.html), [3.27.0 release notes](https://www.sqlite.org/releaselog/3_27_0.html))
- Locus uses the bundled SQLite 3.50.1 on every Android version (docs/design/search.md), so `VACUUM INTO` is always there.
- A plain file copy is unsafe in WAL mode: "If a database file is separated from its WAL file, then transactions that were previously committed to the database might be lost, or the database file might become corrupted." ([WAL](https://www.sqlite.org/wal.html)) The alternative (checkpoint, close Room, copy) would stop the whole app. `VACUUM INTO` needs neither.
- `DatabaseBackup` runs it outside a transaction (VACUUM fails inside one) on a new read-only connection to the same file (`DatabaseBackup.snapshotFile`, the bundled driver opened with `SQLITE_OPEN_READONLY`, closed afterwards), off the main thread. For `VACUUM INTO` SQLite begins a read transaction on the source, and in WAL mode a reader doesn't block the writer, so a chat saving streamed messages isn't held up while a large database is copied (#317). Running it on Room's writer connection, as before, made every write wait until the copy ended. The copy sees the database as of when it starts; later writes aren't in it. The file's path comes from `PRAGMA database_list`. The snapshot keeps the header's `user_version`, which is Room's schema version.

## Saving a backup to a file you pick (#743)

A manual backup used to be streamed into the picked document opened with `"wt"`, which truncates it at once: a backup that then failed (the phone ran out of space, the user cancelled) had already destroyed the earlier backup in that file and left a cut-off one. `BackupManager.backup(target: Uri, …)` now goes through `ManualBackup`:

1. The whole backup is written to a scratch folder in the cache (`cacheDir/backup-<n>-manual`, so `BackupManager.sweepScratch` removes one a dead process left). The picked file isn't opened.
2. It is read back and authenticated to its end (`BackupCrypto.open`, `unlock`, then `decrypt` read to the end, without unpacking): a cut-off or damaged file fails here, before the target is touched. This costs one more read and decrypt of the backup's size, a fraction of the time compression and encryption took to write it; the key derivation runs once more (well under a second).
3. What the picked file holds is decided by reading it, not by the provider's reported size (some report 0 for a file with content): a reported size above 0 means bytes; 0 or none is checked by reading one byte (`classifyHeld`). A file that can't be opened for reading at all (a write-only provider) is *unknown*: it is never deleted, no copy of it is kept, and it is written to without being read back. For a file with bytes, a copy is kept in the scratch folder first, in chunks that a cancel stops; its own length is what was read. If that copy can't be made, the backup fails with the file untouched.
4. A cancel is honoured until the copy into the picked file starts; from there the copy runs to its end (`NonCancellable`). A file with bytes must be opened with truncation (`"wt"`); if the provider has no such mode the backup fails before anything is written, as a `"w"` open would leave the old file's tail after the new bytes. After writing, the file is read back and must be exactly as long as the temporary file; otherwise it counts as a failed copy.
5. If the copy fails, the kept bytes are written back (and checked the same way); a file that was new and empty (what the save dialog creates) is deleted (`DocumentsContract.deleteDocument`). If the kept bytes can't be written back, they are moved out of the scratch folder to `filesDir/backup-recovery/<time>.locusbackup`, which nothing sweeps, and `BackupNotRestoredException` is thrown; the screen says the earlier backup couldn't be put back and that Locus keeps a copy, which the user can save from the top of the page ("Kept copies of earlier backups" below).
6. A failure or cancel before step 4 deletes the target only if it was empty; one that held bytes, or couldn't be read, is never deleted.

The phone needs free space for the backup once in the cache (plus the database snapshot, as before), and once more while an earlier backup in the target is kept aside. When the cache runs out of room the backup fails with `BackupTempSpaceException`, and the screen says so ("not enough free space for the temporary copy") with the link to Storage. A full disk while copying into the target is the older "ran out of space" message; the target is put back as it was either way. A cancel that arrives during the copy lets the copy finish; `BackupViewModel.cancelBackup` waits for the job to end before it says "cancelled" (and keeps the progress shown until then, so a second backup can't start against the same file), and a backup that finished first keeps its own result.

The target operations are behind `ManualBackupTarget` (`held`, read, open for write, delete; `SafBackupTarget` on Android), so `ManualBackupTest` injects a full disk part-way, a cancel (also while the old bytes are copied aside), a provider that ignores truncation or has no truncating mode, a put-back that fails, a crash, and a cut-off file. Automatic backups (`backup(openOut = …)`) write as before: they create a new file in the chosen folder and discard it on failure.

A process killed during step 4 leaves the picked file cut off, and nothing can write to it before the user picks it again. The earlier backup isn't lost (#874): a marker (`copying`) lies beside the kept bytes in the scratch folder while the picked file is written over, and the sweep at the next start moves the bytes to `filesDir/backup-recovery` when it finds one (`ManualBackup.rescue`), before it deletes the folder. The user finds the copy where one from step 5 is. If the process dies in the moment between the finished copy and the marker's deletion, a copy is kept that wasn't needed. An earlier backup in a file that couldn't be read (*unknown*) has no kept bytes.

### Kept copies of earlier backups (#768)

While `filesDir/backup-recovery` holds a copy (step 5), Settings → Backup & restore starts with a section, "Earlier backup kept by Locus", with one row per copy, newest first. Each row shows when the copy was kept and its size, and has two buttons: **Save to…** and **Delete**. The section isn't shown when there is no copy. It opens with the earlier backup's own password, since it is that file's bytes, unchanged.

- **The list.** `RecoveryCopies` (core/backup) lists the plain `*.locusbackup` files directly in the folder. The time kept comes from the file name (`<millis>.locusbackup`, as `ManualBackup` names it), or from the file's modification time otherwise. `BackupManager.recoveryCopies()` reads the folder when it is collected, and again after each manual backup ends (a failed one may have kept a copy), each save and each delete.
- **Save to….** The system save dialog (`CreateDocument("application/octet-stream")`) suggests `locus-recovered-<day kept>.locusbackup`. `saveRecoveryCopy(name, uri)` only writes to a new, empty file: when the picked file holds something, or can't be read to tell (`Held.BYTES` or `Held.UNKNOWN`), it throws `RecoveryCopyTargetNotEmptyException` before opening it, and the file is neither changed nor deleted; the message says to save to a new file. Otherwise it writes the copy on IO and reads the file back. The save only counts if the file holds exactly as many bytes as the copy (a length check, not a byte-by-byte compare). Once writing has started, any failure, a different length or a file that can't be read back throws `RecoveryCopyNotSavedException`; a provider that refuses to open the file fails before anything is written, and the message says so. On a failed save the new file is deleted again if it can be; the message asks the user to delete it if it is still there. If the process dies mid-save, a partial file is left at the picked place; the kept copy is untouched. The kept copy is never deleted by a save, whatever the outcome; only Delete removes it.
- **Save by name.** The route remembers which copy the dialog is for by file name, in saved state. If Locus is closed while the dialog is open, the answer arrives in a new process before the list has been read, so it goes to the view model by name and is not looked up in the list. A name that matches no kept copy fails with `RecoveryCopyMissingException`, the empty file is deleted, and the screen says the copy is no longer there.
- **Delete.** Delete opens a `ConfirmSheet` with the red confirm button. Only the confirm deletes the file, and the folder too once it is empty. A copy that is already gone counts as deleted. Backing out keeps the copy.
- **Path safety.** Save and delete take a file name and act only on a plain file whose canonical parent is the recovery folder. A separator, `..`, an absolute path or a link that leads outside the folder matches nothing, and such a link isn't listed.
- **Every planned file is in the backup, or it fails (#855).** `BackupArchive.write` throws `BackupFilesChangedException` for a file that was moved, deleted or cut short since the plan, and when files grew past what a restore accepts. A manual backup then plans again, three times at most (`retryChangedFiles`); an automatic one is retried by WorkManager. A folder that can't be listed or whose files can't be opened, a name a restore refuses (a backslash), too many files and too large a vault fail the plan, with the reason. Not caught: a file moved while the plan itself is being made, from a folder not read yet to one already read.
- **A kept copy is whole or absent.** When `ManualBackup` can't move the kept bytes into the folder by renaming, it copies them to `<millis>.locusbackup.part` (not listed) and renames that into place only once complete; a copy that fails part-way deletes the part file. The listing is read and published under one lock, so an older listing can't replace a newer one.
- **While one works.** While a save or delete runs, both buttons on every row are off, and the row says "Saving…" or "Deleting…". The outcome shows in a banner under the section until it is dismissed. A deleted last copy hides the rows, and the banner stays until dismissed.

Tests: `RecoveryCopiesTest` (list order, save check, a short or failed save, a file that isn't empty refused untouched, a provider that won't open the file, a missing copy, delete, names and links outside the folder), `ManualBackupTest` (a kept copy cut short isn't left listed), `BackupViewModelRecoveryTest`, `BackupRecoveryUiTest` (the section hidden or shown, buttons off while a save runs) and `BackupRecoveryScreenshots`.

## Restore

1. **Pick a file.** The header is read first; anything without the magic is "not a Locus backup" before a password is asked.
2. **Password.** PBKDF2, then the check value: a mismatch is "wrong password".
3. **Verify everything.** The zip is decrypted and unpacked into `noBackupFilesDir/restore/staged`:
   - The manifest must be the first entry.
   - Paths must be relative with no `..` (zip-slip).
   - The plaintext is read to the very end so the final segment is authenticated.
   - The database file's SQLite header must carry the manifest's `user_version`.
   - The staged database holds what Room makes for Locus and nothing else (`RestoredSchema`), before anything reads or writes its rows: Locus's tables with plain columns (a type, NOT NULL, a literal default, a key, the links from a chat's rows to the chat and from a task's events to the task), its indexes on whole columns, and the two search indexes with exactly their own SQL. Anything else refuses the backup: a view, another table, a generated column, a CHECK, a partial index or one over an expression. The triggers are then Locus's own, with Locus's own SQL: the ones that keep the search indexes in step, renewed when the file's differ. `RestoredSchemaTest` goes through every exported schema, so a new table or index form has to be added there.
   - Last, `PRAGMA quick_check` runs on the staged database (`RestoredDatabaseCheck`), with the same bundled SQLite Room uses. Any problem refuses the backup with its own message: "The database inside this backup … is damaged, so Locus won't restore it. Nothing on this phone has changed. Try an older backup." The encryption proves the file is the one that was written; it can't prove the database was sound when it was written, and a damaged one would otherwise show only after the swap, as missing chats or a crash. See "Checking the database" below.
   - Any failure deletes the stage; nothing current has been touched. The vault, if present, is held in memory only until the user confirms.
   - Closing the preview or leaving the screen throws the stage away from the main thread, so it's only renamed there (`PendingRestore.setAside`, to `restore-discarded-<n>`) and deleted on IO; one a process death left behind is deleted at the next start (`BackupManager.cleanUpAfterDeath`). An earlier swap's `JOURNAL` or `COMMITTED` is never thrown away with it (#530): see "Applying a restore".
4. **Versions.**
   - A newer file format, a database newer than the app's (`PRAGMA user_version` of the open database), or newer content (`manifest.contentVersion` above `BackupArchive.CONTENT_VERSION`: the settings or agent-home layout changed while the database didn't) is refused: "update Locus first". Content is refused rather than restored with a warning because this version would drop whatever fields it doesn't know, and the restore replaces the phone's own copy.
   - An older database is restored as-is. Room's migrations (v1 → current; v20 → v21 is a manual one that rebuilds `audit_log` and builds its search index, docs/design/search.md) upgrade it when it next opens, as for any app update. The search indexes' shadow tables are ordinary tables in the snapshot, and their rowids point at INTEGER PRIMARY KEY columns (`messages.seq`, `audit_log.seq`), which `VACUUM INTO` keeps, so a restored index still matches its rows.
   - This phone's proxy passwords are tied to their addresses (docs/design/network.md, "A proxy's password belongs to its address"). When they can't be, because the vault or the settings' seal can't be opened just now, the backup's proxies come back without their sign-in and the preview says so: "Proxy sign-ins won't be restored".
5. **Preview and confirm.** Created date, app version, database version and each part with its size. The text says what is replaced (database, settings, agent-home; the workspace only if included; keys only if included) and what is kept. What the backup allows without asking is listed, with one switch, off ("Permissions in a backup"). Confirming is disabled while a chat, helper or scheduled run is active.
6. **Apply.**
   - The vault (if included) is staged as `staged/vault.enc` by `SecretStore.writeVaultFile`: the vault's own file format (the same Tink keyset and the same associated data, the file name `secrets.enc`), read back once to check. The current vault isn't touched; the staged one is swapped in with everything else. (Until this was fixed the vault was written straight away, before the restart, so a restore that then rolled back had already replaced the keys.)
   - The staged settings, tasks and connectors are written as the user chose ("Permissions in a backup").
   - On the staged database, waiting proposals are retired (docs/design/needs-you.md, "Backups") and each event trigger starts over from now (`RestoredTriggers`, #537): ntfy's cursor becomes the restore's time, the mailbox takes its newest message as the starting point at its next check, and the calendar skips entries due before the restore (`TriggerState.notBefore`). The backup's cursors are where the tasks stood when it was made; kept, the first check would run every message and mail handled since then again. A backup from before triggers has no such columns and is left byte for byte.
   - The staged database's reach-me outbox is emptied (`RestoredOutbox`; reach-me-channels.md, "Outbox"): results waiting on the phone the backup came from aren't sent, late or twice, from this one. A backup from before the outbox has no such table and is left byte for byte.
   - `noBackupFilesDir/restore-reschedule` is written, scheduled-task work is cancelled (`TaskWork.cancelAllWork`; each task's time of day in `TaskTimes` stays, #740), a `CONFIRMED` marker is written, and the app restarts (`Intent.makeRestartActivityTask` and process exit). The marker is written whole or not at all (a temporary file, then a rename). If anything here fails or is cancelled, the marker is deleted first and then the staged vault (a confirmed stage without its keys would restore a mix, #874), and the tasks are scheduled again straight away. A cancel, from leaving the screen, also throws the stage away. All of that runs inside the one non-cancellable block: a cancelled caller gets no further than its end.
   - On the next start, `LocusApplication.attachBaseContext` calls `PendingRestore.apply()` before any ContentProvider, Room or DataStore opens the files. The swap is all-or-nothing; see "Applying a restore" below.
   - A stage without `CONFIRMED` is a cancelled preview and is deleted (so is a `READY` stage left by 0.1.2–0.1.3, which could never apply it and may be long out of date).
   - After Hilt starts, while `restore-reschedule` exists, enabled scheduled tasks are re-registered with WorkManager from whichever database is in place: the restored one, or the old one after a rollback (its tasks were cancelled too). A task keeps the time of day `TaskTimes` has for its id (a backup doesn't carry that file, and a rollback leaves it as it was), so a daily task at 07:00 is enqueued for 07:00 again (`TaskTiming.dailyRun` with the stored time) and a paused task keeps its time for when it is turned on; entries for ids the database doesn't have are forgotten once the schedules are set up (`TaskWork.cancelAllWork(forgetTimesExcept = …)`). The file is deleted once that works. If it fails, the reason is written into it, the app says so once ("Scheduled tasks are off", with the reason), and the next start tries again.

## Permissions in a backup

Some settings let Locus do things without asking first. A restore doesn't switch those on by itself: the preview names them in one card, **This backup allows without asking**, one line for each kind with how many there are, and one switch, **Also restore these permissions**, off each time a preview opens. The card isn't there when the backup has nothing of the kind.

- **Off.** Those items get Locus's defaults, and every scheduled and event task comes back switched off. The note under the switch covers every kind in the table below: what is left out, what stays off, what waits for a review, and what folders and certificates may still do. The questions Locus asks once are asked again on this phone: installing Linux, comparing models, running a plan on another model, and what an external agent is.
- **On.** They come back as they were in the backup.
- **Always restored.** What is stricter than the defaults: Ask and Deny for a tool, everywhere or in a project; an app set to never start tasks; a project's list of connectors (of a list this version can't read in full, the ones it can; none if it can't read any); a rule that blocks a command; Always ask before saving to memory.

| Kind | In the backup | Off |
|---|---|---|
| Tools set to Allow | `toolPolicies` | The tool's default |
| Remembered answers ([remembered approvals](remembered-approvals.md)) | `rememberedApprovals` | None |
| Projects with looser permissions | `projectPolicies`, the widened tools | Ask and Deny stay, nothing is widened |
| The safety reviewer | `reviewerMode`, `reviewerApprovesOutward` | Off |
| Tasks that are on | `scheduled_tasks.enabled` in the database | Every task off |
| Project rules that run a command | `projectRules`, after an edit or before finishing | Kept, waiting for the user to resume them |
| Projects that run on an SSH machine | `projectRemotes` | Not linked |
| Coding agents the user added | `customAgents` | None |
| Connectors that run a command on this phone | `agent-home/connectors/`, the local MCP servers | Drafts, which Library → Connectors offers for approval; nothing starts them before. One this phone runs already, just the same, stays active when the backup leaves the workspace out. A draft that already waited under the same id waits on under a free one (`files-2`) |
| Projects that send their instructions to a coding agent | `agentInstructions` | None |
| Approved connector tools, and connectors' skills | `mcpToolPins` | Each waits for review |
| The default proxy | `network.proxy` | The one this phone has now, if any |
| A provider's own proxy | `providers[].network`, while it is in use | The way its requests take on this phone now. For a provider new to this phone: the default proxy, if there is one, otherwise straight to it |
| Certificates trusted for all providers | `network.certificates` | Kept. Trusted for all where this phone trusts the same one for all, otherwise by no one until chosen |
| A provider's own choice of certificates | `providers[].network.certificateIds` | Those this phone trusts for it at the same address, one certificate for each id |
| Connected folders the agent may change, or that project chats see | `connectedFolders` | Read-only and out of projects |
| Other apps may start tasks | `automationEnabled`, `automationCallers` | Off |
| Telegram may approve or start tasks | `telegramRemote` | Off |

`BackupPermissions.of` counts them and `BackupPermissions.held` is the settings without them, built on `PolicySeal.restricted`, which already defines "only what restricts" for sealed settings. `RestoredTasks` switches tasks off in the staged database, and `StagedConnectors` moves local connectors to the drafts. `HeldNetwork` keeps requests on the way they take on this phone. `RestoredPermissions` reads the stage once, when the backup is verified, so a restore that failed can be tried again with the other choice. A new setting has to be put in the list of permissions or in the list of the rest: `BackupPermissionsTest` fails until it is.

**Connector tools wait for the user either way.** Each restored MCP connector without a record of its approved tools gets an empty one, whatever the switch says, so its first list of tools isn't trusted by itself ([mcp-connectors.md](mcp-connectors.md), "Tool pinning"). When the backup's settings aren't restored, this phone's records say nothing about the backup's connectors, so those start empty too. What waits says that it came with a backup, in Library → Connectors and in a project's Rules (`McpToolPins.restored`, `ProjectRule.restored`, both sealed), and an approval counts for every chat, the restored ones included.

**What this version can't read isn't restored, and the card says so.** `BackedUpSettings` reads the settings one by one. A setting this version doesn't know, or a value it can't read, is left out: "Some settings won't be restored". In the settings above, a detail it doesn't know leaves out the whole item, since the detail may be a limit: one rule, one remembered answer, one folder, or all of Telegram's, the connector tools' or the network's settings. Of a project's permissions, what blocks or asks is kept. When none of the settings can be read, this phone's settings stay: "The backup's settings won't be restored". Neither has a switch.

Custom instructions, the persona, skills, helpers and memory are restored as they are: they say how the agent works, and what it may do is still decided by the permissions. Online connectors are restored too, and used once their tools are approved. Nothing restores without the preview: automatic backups only write files.

## Keys and logins stay with their address

Locus compares a restored address with this phone's when the backup has no keys and this phone keeps its own (`ThisPhone`, read as the restore is confirmed). `RestoredPermissions.apply` does it before the stage is sealed, whatever the switch says. An address this phone already uses goes on working; one that is new to it is checked by the user first.

- **Providers.** One this phone has a key, backup key, header or request field for is used when this phone has the same address for it, confirmed here. Otherwise it is `addressUnconfirmed`, as after a change outside Locus ([linux-isolation.md](linux-isolation.md), "Endpoints"): Settings → Models says "Check address" until the user has saved it. The whole address counts, not only the host, since one gateway can serve several accounts.
- **ChatGPT sign-ins** have one address (`ProviderConfig.CHATGPT_BASE_URL`), which a restore and a save both set.
- **SSH machines.** A login on this phone is used with the same host, port, user and trusted host key. Otherwise Settings → SSH machines says "Check host key" until the user trusts it. When the backup has no host key for a machine this phone has confirmed, this phone's is used.
- **Local servers** name their keys (`Connector.EnvVar.secret`). One this phone has, with the same command and arguments, uses the key names it has here, and goes on without a review when its variables are the same too: this phone's own connector stays active, its tools stay approved, and a part the backup left out comes from this phone. When the backup brings the workspace the server runs in, or the values of its variables, it waits for a review. "Also restore these permissions" lets the backup's servers go on, except that with a backup's workspace one whose variables use a key saved on this phone still waits. Any other gets key names of its own (`RestoredConnectorKeys`), so its card says "Key not added yet" and the user enters them. A draft's card names each saved key the server would get.
- **Online connectors.** A key goes to the address saved with it ([mcp-connectors.md](mcp-connectors.md), "Keys belong to an address"). Each key without one gets it as the restore is confirmed (`ConnectorKeyOrigins.migrate`).
- **Event tasks.** An ntfy topic's access token is used when this phone has the task on the same server. Otherwise the task says "Check the access token" and sends nothing until the user has saved it (`TriggerState.tokenUnconfirmed`, in the task's own JSON). Switching the task on or off, or restoring again, doesn't answer for the user.
- **Nothing to compare.** With no key here for an id (a new phone), everything is restored as it was. A backup with keys replaces the whole vault, so its addresses and keys belong together. While the vault can't be opened, any id may have a key: addresses this phone already has are used, and the rest are checked.

Proxy passwords and site logins have their address saved with them ([network.md](network.md), [browser.md](browser.md)). All of this works without a network.

**Connectors with something left out.** The notice after a restore names the active connectors a backup without keys left something out of, and those the restore holds as drafts. Such a draft can't be approved: its card asks for the server to be added again with the same name and the whole command, and adding it removes the draft, found by its id or its name.

## Checking the database

Checked 2026-11-05.

- **quick_check, not integrity_check.** quick_check "does not verify UNIQUE constraints and does not verify that index content matches table content", so it "runs in O(N) time whereas PRAGMA integrity_check requires O(NlogN) time where N is the total number of rows" ([pragma](https://www.sqlite.org/pragma.html#pragma_quick_check)). Verifying already reads every byte of the backup, so a linear pass over the database adds little. What it skips (an index entry that doesn't match its row) is repaired by `REINDEX`, without data loss; a damaged page or record is not, and quick_check finds those.
- **The search index too.** Since SQLite 3.44, both pragmas call each virtual table's `xIntegrity` ([virtual tables](https://sqlite.org/vtab.html)), so FTS5's own check runs on `message_fts` and (v21) `audit_fts`: a damaged index fails with "malformed inverted index for FTS5 table". The bundled SQLite is 3.50.1.
- **On a copy, read-write, never created.** It opens the staged file (`SQLITE_OPEN_READWRITE` without `CREATE`), sets `trusted_schema = OFF`, and removes any `-wal`, `-shm` or `-journal` afterwards, so only the database is swapped in. A sound database is left byte for byte as it was.
- **Damage, not attacks.** A database built to exploit an SQLite bug can be made to pass, and checking it runs the code it targets: CVE-2025-7709 (a corrupt FTS5 index) is fixed only in SQLite 3.50.3. Restoring a crafted backup also needs its password. The fix for that is a newer `sqlite-bundled` (docs/research/reliability-security-audit-2026-11.md).
- **Before the preview, not at the swap.** A failure leaves nothing to roll back: the stage is deleted (as for any failed check) and nothing current has been touched. The swap at the next start moves the same file that was checked.

## Applying a restore

From the user's point of view a restore either happened completely or not at all. Before this, a rename failing part-way left some parts restored and some not, kept `CONFIRMED`, and retried (and failed) on every start without telling anyone.

**Targets.** The database (with its `-wal`, `-shm` and `-journal`, which belong to the old database: left beside the new one, SQLite would replay them into it), the settings file, `agent-home/` and, if the backup has them, `workspace/` and the vault file (`files/datastore/secrets.enc`). When the workspace is replaced, `files/remote-sync` goes aside with it (#741): it is what Locus last synced with a linked SSH machine, so after the swap it would describe a workspace that is gone, and the next run would upload the restored (older) files over newer ones on the machine and delete ones it made since. Nothing comes in its place, so it is absent after the swap; a rollback puts it back, and once the restore is final it is gone (step 7 deletes its `.restore-old`). A restore without the workspace leaves it. A restored database takes `no_backup/staged-deletes.json` aside with it the same way (#748): it lists the chat list's deletes still in their undo window, chats of the old database, and the next start would delete a chat the backup brought back. Nothing comes in its place; a rollback puts it back, but only once the old database is back, and once the restore is final it is gone. `no_backup/run-chats-checked` (#856, scheduled-runs.md, "Run chats") goes and comes back the same way: it says the old database's run chats were checked. `PendingRestore.STAGED_DELETES_FILE` is the one name both the swap and `StagedDeleteStore` use. A part the backup doesn't contain isn't touched, so a backup without the vault keeps this phone's keys. Every target's old copy goes to `<target>.restore-old`, next to it: the same filesystem as the target (`/data/data/<package>`), so every move is an atomic `rename`.

**Markers** in `noBackupFilesDir/restore/`, each written as a temporary file renamed into place, so it's whole or absent:

| Marker | Meaning |
|---|---|
| `CONFIRMED` | The user confirmed; nothing has been tried yet. |
| `STARTED` | `CONFIRMED` renamed as the swap's first step: an attempt began. |
| `JOURNAL` | Written before any target moves. One line per target: its name and whether it existed then. |
| `COMMITTED` | Every staged part is in place. |
| `DATABASE_UNCONFIRMED` | Written just before `COMMITTED` when the backup replaces an existing database (#744). Room hasn't opened the restored database yet. Line 1 counts the starts that tried to open it; line 2, if present, is why the last try failed. |

**Steps.**

1. Rename `CONFIRMED` to `STARTED`.
2. Write `JOURNAL`.
3. Move every target that exists to `.restore-old` (all of them, before anything moves in).
4. Move every staged part into place. If a rename fails, it's copied instead; a half-made copy is removed by the rollback.
5. Write `DATABASE_UNCONFIRMED` (only if an old database was moved aside), then `COMMITTED`. From here the restore is in place, but it can still be rolled back until step 6.
6. Delete the staging folder's contents, but keep `JOURNAL`, `COMMITTED`, `DATABASE_UNCONFIRMED` and every `.restore-old` copy (database, sidecars, settings, agent-home, workspace, vault, remote sync) until Room has opened the restored database. Once Hilt is up, `LocusStartup.afterInjection` calls `BackupManager.confirmRestoredDatabase()` on IO, which runs `PendingRestore.confirmDatabase`: it adds one to the count in `DATABASE_UNCONFIRMED`, then reads `PRAGMA user_version` through Room's connection pool (`DatabaseBackup.schemaVersion`), so Room's open runs its migrations and its schema identity check. It tries up to 3 times, 2 seconds apart, so a passing error (the disk full for a moment) doesn't undo a restore that then works. If an attempt works, `DATABASE_UNCONFIRMED` is deleted and step 7 runs. If all of them throw, the reason goes into `DATABASE_UNCONFIRMED` and nothing else changes in that process, except that `PendingRestore.keepConfirming` goes on trying in the background, 30 seconds later and then twice as long each time, up to 10 minutes, one try at a time with the startup's. These tries aren't counted. If one works, `DATABASE_UNCONFIRMED` is deleted and step 7 runs, so the next start keeps the restore; if the process ends first, the next start rolls back as below.
7. Delete the `.restore-old` copies, then `JOURNAL`, then the staging folder.

Before #744, step 7 ran right after `COMMITTED`, in `attachBaseContext`, before Room had opened anything. A backup Room couldn't open (a dev build's backup with the same version but a different schema identity, say) then crashed every start, and the previous database was already gone.

**At startup**, the markers are read in this order:

| Found | Meaning | Action |
|---|---|---|
| `COMMITTED` and `DATABASE_UNCONFIRMED` with a reason, or counted 3 times | Room couldn't open the restored database | Roll the whole restore back, record the failure with that reason, reschedule tasks |
| `COMMITTED` and `DATABASE_UNCONFIRMED`, fewer than 3 starts, no reason | Waiting for Room to open it | Nothing; startup tries the open again (step 6) |
| `COMMITTED` | The restore is in place | Step 7 (again, if it stopped); clear any earlier failure; reschedule tasks |
| `JOURNAL`, no `COMMITTED` | A swap stopped part-way | Roll back, record the failure |
| `STARTED` only | An attempt began, nothing moved | Delete the stage, record the failure |
| `CONFIRMED` only | Confirmed, not tried | Steps 1–6 |
| None | Cancelled preview, or a legacy `READY` stage | Delete the stage |

**Rollback**, per journal line, which makes it safe to repeat after a crash in the middle of it:
- `.restore-old` exists: what's at the target came from the backup (perhaps half of it). Delete it and move the old copy back.
- No `.restore-old` and the target didn't exist: anything there now came from the backup. Delete it.
- No `.restore-old` and the target existed: it was never moved aside. Leave it.

The database and its `-wal`, `-shm` and `-journal` are rolled back first, in an order that never leaves one database's sidecar files beside the other's (SQLite would replay them into it), wherever it stops: the restored sidecars are deleted, then the old `locus.db.restore-old` is renamed over the restored `locus.db` in one step (so there's never a moment without a database, which Room would create empty), then the old sidecars are renamed back. The other targets follow, each by the rules above.

A crash before `COMMITTED` always rolls back rather than finishing: a part may have been half-copied, and the stage may be part-moved, so going back is the only direction that's certain to be correct. After `COMMITTED`, only deletions remain once Room has opened the restored database (step 7, finished if it stops). Until then a restore Room can't open is rolled back.

**A restored database Room can't open** is rolled back at the next start, in `attachBaseContext` before anything opens the files. The previous start only records it (Room may already hold the file open). Rolling back means removing `COMMITTED`: what's left is a swap that stopped part-way, and the journal rollback above puts back everything it moved aside. So the settings, agent-home, workspace, vault and remote sync state go back with the database, all together; nothing from the backup stays. Scheduled tasks are owed again (`restore-reschedule`), so they come back from the old database. The failure is recorded as for any rollback (`restore-failed`, "rolled-back", with Room's error as the reason), so the same "Restore didn't finish" notice shows. A rollback that stops part-way is finished by the next start, since `JOURNAL` stays until it's done.

An accepted limit: Locus is usable while Room is tried (a few seconds, longer if a start dies opening it). Anything changed in the settings, agent-home or workspace during a start whose open then fails is rolled back with the rest of the restore, because the journal puts back the copies from before the swap.

The count in `DATABASE_UNCONFIRMED` goes up only at the start of `confirmDatabase`, so a process that dies while Room opens (a native crash, say) counts, and after 3 such starts the restore is rolled back too. A start that never gets that far (a widget or a worker killed early, or a crash elsewhere first) isn't counted. Nothing is rolled back without an old database and a journal: a restore onto a phone with no database writes no `DATABASE_UNCONFIRMED`, and is final at `COMMITTED` as before.

**A failure** (an exception in steps 1–5, or a stopped swap found at startup) is rolled back straight away. Then:
- The whole staging folder is deleted, `CONFIRMED` with it, so nothing is retried. The stage isn't kept for a retry: the vault and the verified manifest were only in the old process's memory, so trying again means picking the file and entering the password again, which stages it afresh.
- `noBackupFilesDir/restore-failed` records the time, the reason and whether the rollback completed. It's outside the staging folder, so starting a new restore doesn't erase it.
- If a target can't be put back, only `JOURNAL` is kept: the next start tries the rollback again (never the restore). If Room created an empty database there in the meantime, the rollback replaces it with the old one.
- Nothing but the start that finishes it removes that `JOURNAL` (or a `COMMITTED` whose old copies aren't deleted yet). Throwing a stage away (`PendingRestore.discard`, `setAside`) leaves them, and a new restore is refused while they're there (`BackupError.RollbackPending`: "An earlier restore hasn't finished. Restart Locus so it can finish it, then restore."). Old copies kept after `COMMITTED`, waiting for Room or not yet deleted, count too: a stage made meanwhile would be deleted with the folder when that start finishes. Before #530, leaving the Backup screen deleted the whole folder, journal included: the old files stayed aside as `.restore-old` for good, and the next restore deleted them as leftovers.

Errors (as opposed to exceptions) aren't caught by `PendingRestore`: they're treated like the process dying, and the next start recovers from the markers.

**Telling the user.** `RestoreNoticeViewModel` (app) reads the record through `BackupManager.restoreFailure()` when the app opens and shows a sheet titled "Restore didn't finish": "Restoring the backup didn't finish; your data and saved keys are as they were before. Try again from Settings → Backup & restore." That's true for the keys because the vault is one of the swap's targets. If the rollback hasn't completed yet, it says so and that Locus will try again at the next start. OK deletes the record. A successful restore deletes it too.

**Connectors to set up again** (#833). Before the restart, `BackupManager.confirmRestore` notes in the stage which of the backup's active connectors (`agent-home/connectors/*.json`, not drafts or history) have `REMOVED` in their address, command or an argument (`PendingRestore.noteMissingConnectors`, `RestoredConnectors`; an older backup's marker is the same word). The note (`CONNECTORS_MISSING`) stays with the stage, kept like the swap's markers while Room hasn't opened the restored database, so a restore that rolls back (at the swap, or because Room can't open its database) takes it away and says nothing. When the restore is final (`finish`, once nothing can roll it back) the note becomes `noBackupFilesDir/restore-connectors`, one name per line, replacing an earlier restore's; when there is nothing to name, the earlier record is deleted. It survives process death until the user dismisses the notice. `RestoreNoticeViewModel` reads it through `BackupRestoreNotices.missingConnectors()`, again once this start's restore becomes final, and adds a paragraph to the same sheet (titled "Some connectors need details again" when it's the only one): "Some details of these connectors weren't in the backup: “Brave”, “Zap”. Open Library → Connectors and type them in again." After three names it says "“A”, “B”, “C” and 2 more". Library isn't a Settings page, so there's no link, as for the integrity notice's connectors. OK deletes the record.

**Connectors that wait for a review.** The same record names the local servers the restore holds as drafts and that miss nothing, after an empty line (`ConnectorNames`, `RestoredConnectors.waiting`), and the sheet says why they are off: "These connectors run a command on this phone: “Files”, “Notes”. The commands, or the files or keys they use, came from the backup, so they stay off until you check them. Open Library → Connectors to review and approve them." On its own the sheet is titled "Some connectors wait for your review". Every name in the sheet is quoted, on one line, without hidden characters and cut to 40 (`outsideLabel`); Library, chats and approvals clean it the same way (`Connector.shownName`).

In Library → Connectors, a local server whose command still has `REMOVED` says so under its command, on the caution colour: "Part of this command wasn't in the backup and shows as REMOVED. Add the server again with the same name and the whole command.", with a button that opens the form (adding a server under the same name replaces it). A draft's review adds that it can't be approved, and names each saved key the server would get. A remote server's row shows only its host, which is never removed.

## Tests

`BackupPermissionsTest.kt` counts every kind and takes it away, checks that each setting is in one of the two lists, and reads settings with parts this version doesn't know. `RestoredPermissionsStageTest.kt` covers the choice on a staged backup, a second try with the other choice, and settings that can't be read. `RestoredPermissionsTest.kt` restores on another phone, start included, with the switch off and on, and with a proxy that isn't this phone's. `BackupUnlockRouteTest.kt` (feature/settings) covers the unlock before a backup with a locked chat ([app lock](app-lock.md), "Backups").

`core/backup/src/test/.../BackupTest.kt` covers:
- a round trip (backup, then restore, gives the same files, settings, database bytes, vault and timestamps);
- the vault and workspace left out by default;
- a wrong password, and passwords with composed or decomposed accents;
- a changed ciphertext byte, a cut-short file and a re-encoded header are rejected;
- a newer schema is refused and an older one accepted; a newer format is refused; a newer content version is refused (`BackupError.NewerContent`) even with a current database; the manifest must match the database;
- unsafe zip paths, and an unconfirmed stage that is discarded.

`RestoredTriggersTest.kt` restarts ntfy, mail and calendar triggers in a real staged database and leaves one from before triggers byte for byte. `RestoredOutboxTest.kt` empties a staged outbox and leaves a backup from before it byte for byte.

**Scratch.** A backup's `VACUUM INTO` snapshot is plaintext, in `cacheDir/backup-<n>`, deleted when the backup ends. One a process death left behind is deleted at the next start, and before each backup (only folders older than the running process, so a backup in progress keeps its own).

`SnapshotWhileWritingTest.kt` takes a snapshot of a WAL database while its writer holds a write transaction open (and while a 30,000-row copy runs against a writer inserting) and checks that nothing waits or fails and the copy holds the committed rows only. `RestoredDatabaseCheckTest.kt` makes real databases with the bundled SQLite (a table with an index and an external-content FTS5 index, in WAL mode, copied with `VACUUM INTO`) and damages them at test time, so no binary fixtures are stored:
- a sound database passes and is left byte for byte as it was, with no `-wal` or `-shm` beside it;
- a page overwritten with junk, a damaged FTS5 index (every b-tree still valid), a file that only has the SQLite magic, and a missing file (not created) all fail;
- a backup with a damaged database is refused as `DatabaseDamaged`, the stage is gone and the phone's database is unchanged; one with a sound database restores it byte for byte.

The other backup tests use header-only fake databases, so they pass a check that accepts anything (`NO_DATABASE_CHECK`). Local unit tests load the desktop build of `sqlite-bundled` in place of the Android one (`core/backup/build.gradle.kts`).

`ManualBackupTest.kt` covers saving to a picked file (see "Saving a backup to a file you pick"): a full disk while writing, and part-way through the copy, a cancel (also one during the copy), a new empty target deleted on failure, a cut-off or damaged temporary file caught, a crash before the copy, and a good backup that restores and leaves the cache empty. `RestoreRemoteSyncTest.kt` checks that a committed workspace restore removes the sync state, a rollback at any step and a restore without the workspace keep it, and a crash at any step ends right. `RestoreKeepsTimesTest.kt` (core/data/tasks) runs the real `WorkManagerTaskWork` over an in-memory `TaskQueue` and checks a daily task's time of day through the restore's cancel and the reschedule.

`PendingRestoreTest.kt` covers the real paths from `forApp` and a legacy `READY` stage. `RestoreSwapTest.kt` covers the swap, with a fault-injecting `RestoreFs`, on a phone with every target (and a WAL and shared memory) and on one without settings or a workspace:
- a failure at each step before `COMMITTED` leaves exactly the files from before, deletes the stage and records the failure; one after it still ends restored;
- a simulated process death at each step recovers at the next start (rolled back before `COMMITTED`, finished after), and the start after that changes nothing;
- a process death at each step of a rollback is rolled back again;
- a rollback that can't finish keeps only the journal, and the next start completes it; leaving the Backup screen meanwhile (`discard`, `setAside`) keeps it too;
- an unconfirmed stage set aside with one rename, and one left by a process death swept;
- the vault swapped in on commit, put back (or removed, if the phone had none) on a rollback, and left alone by a backup without it;
- the reschedule record staying until tasks are scheduled, whether the restore applied or rolled back, and its reason cleared when seen;
- the copy fallback, and the failure record being set, cleared when seen and cleared by a later successful restore.

`RestoreMissingConnectorsTest.kt` covers the connectors record: named once a restore is final, across a new process, until dismissed; nothing for a restore with nothing left out, one rolled back at the swap, or one whose database never opens (an earlier restore's record stays); final once the database opens; replaced by the next restore. `app/src/test/.../RestoreNoticeViewModelTest.kt` checks the sheet's words, one name, a long list cut to three, a record that arrives later, the connectors that wait for a review, and dismissing. `LibraryScreenshots.localMcpLeftOutOfBackup` shows the Library row.

`CommandLineKeysTest.kt` is a table of every form in #827 (on the command line and as arguments), quoting and backslashes, headers, `--env`, JSON with a space after the colon and with escaped quotes, nested `sh -c`, addresses (path, fragment, percent-encoded names, nested addresses, known formats), `SecretScrubber` finds inside a word and across words, numbers and defaults under credential names, what can't be read, and harmless lines that must come back byte for byte. `NoKeysBackupFileTest.kt` builds an agent-home with connectors in `connectors/`, `connectors-drafts/` and `history/connectors/` using all those forms, makes a backup with the real writer without the vault, plain and through `BackupCrypto` and back, and checks that no made-up key, nor any word of a multi-word password, is in any entry's name or contents, read raw, JSON-unescaped, percent-decoded and base64-decoded; that the seal is left out; that a real restore loads every connector with its harmless options and names the right ones; and the fail-closed cases.

`core/datastore/src/test/.../VaultFileTest.kt` checks, with a real Tink AES256-GCM keyset, that a vault file written by `writeVaultFile` is read by a DataStore with the vault's serializer once it's moved into place, and that it can't be read under another file name or keyset.

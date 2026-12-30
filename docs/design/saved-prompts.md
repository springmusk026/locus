# Saved prompts

Status: built 2026-11-21. Roadmap: "Saved prompts with variables" under "From the feature-opportunities research". Idea #2 in [feature opportunities](../research/feature-opportunities-2026-11.md), after Open WebUI's `/` prompts (read through search summaries only, so the syntax below is Locus's own, not a copy). Code: `core/model/SavedPrompt.kt`, `core/agent/prompt/` (`PromptTemplate`, `PromptStore`, `PromptSearch`, `SlashQuery`), `core/data/repository/PromptRepository.kt`, `core/ui/PromptSheets.kt`, `feature/chat/ComposerPrompts.kt` and `LocusComposer.kt`, `feature/library/LibraryPrompts.kt`. The composer's built-in `/` commands and `@` mentions (#458, below): `feature/chat/ComposerCommands.kt`, `ComposerMentions.kt`, `core/agent/prompt/FileMention.kt` (`MentionQuery`, `FileMentionSearch`) and `core/agent/tools/FileMentions.kt`.

A saved prompt is text the user sends often, kept under a name and put into the composer when picked. It never sends itself: the user reads the text, changes it if they like, and taps Send.

A prompt is not a skill (a how-to the agent may read) and not a workflow (a task with tools, approvals and checks). It is only the words of a message.

## Where they are

- **Library → Prompts**, its own kind in Library's bar since the joined look (chosen by the owner from pictures, 2026-12-30); until then it was a section of Skills. The list in the user's order, New prompt under it, and per prompt (tap to open its sheet) its full text, what it asks for, Move up, Move down, Remove and Edit.
- **The composer**, in a chat and on home, and in a coding agent's chat ([below](#in-a-coding-agents-chat)):
  - Typing `/` into an empty box shows a short list over the text box: up to 4 saved prompts matching what follows the `/`, best first, `/btw` in a chat, then the chat's built-in commands that match ([below](#built-in-commands)). With no prompts saved, a bare `/` offers "Saved prompts: none yet", which opens the picker where one can be made. A list taller than five rows (`ComposerSizes.suggestions`, 320 dp) scrolls rather than pushing the box up.
  - **+ → Insert a prompt** opens the picker: a search box, every prompt, and New prompt. Its empty state explains prompts and offers New prompt. A prompt made there is saved and the picker comes back with it.

## The `/` list and `/btw`

A prompt's row shows its name and its first line as a person reads it, never as template syntax (`promptPreview` in core/ui, `PromptTemplate.readable`): each field is its label in brackets and each variable its name, in the app's language ("Translate into [Language], keeping a [Tone] tone:", "Write my standup for [Date] from these notes:"). A broken variable stays as written, as the editor shows it. The picker and Library's list use the same preview; Library's expanded row and the editor still show the text itself.

The `/` list only offers. It shows while the box holds `/` and then at most 40 characters with no space or line break (`SlashQuery`), and it never changes the text unless a row is tapped. So:

- `/btw question` still asks a side question, and `/btw` alone still reopens the last one (`SideCommand`); `/btw` is listed in the `/` list in a chat, and tapping it puts `/btw ` in the box.
- A message that starts with `/` (`/etc/hosts has a typo`) shows the list only until the first space, and sends as typed.
- Send with `/tra` in the box sends `/tra`. Picking is always a tap.

Search ignores case and accents and ranks names that start with the query, then names with a word that does, then names or texts containing it (`PromptSearch`).

### In a coding agent's chat

Status: built 2026-12-28 (#901). The same prompts, picker, form and variables as in a Locus chat (`ComposerPrompts.kt`; the agent's box only calls them), in the chats that Claude Code, Codex and the others drive ([unified agent chats](unified-agent-chats.md)).

- **`/` list.** The agent's own matching commands come first, then Locus's `/context` and `/usage`, then up to 4 matching prompts under the heading "Saved prompts", then "Switch to". With no prompts saved, a bare `/` offers to make one, as in a Locus chat.
- **Name clash.** The agent's command wins: a prompt with the name of one of its commands, as typed or with `-` for its spaces ("Security review" and `/security-review`), isn't in the `/` list. It is still in + → Insert a prompt.
- **+ → Insert a prompt** is offered for every agent, also one that takes no files. While the agent works, the + sheet has Voice mode only (in a Locus chat + is off then); the `/` list still offers prompts, and what is sent then waits in the queue.
- **Nothing is translated.** A prompt that names a Locus tool or skill goes in as written. The agent may not have what it names; the user sees the text before sending it.
- **Projects.** Prompts don't belong to projects, so every chat offers the same ones.

### Text already in the box

The prompt goes before what was typed; a `/` search and the text used as `{{selection}}` are replaced. The box can also change while the picker or the form is open: dictation adds words, or a queued message that was being edited goes and the text set aside comes back. What came in meanwhile stays after the prompt (`PromptInsertion.over`), in every composer.

## Built-in commands

Status: built 2026-12-05 (#458). From the coding research behind #458: typing paths and long prompts on a phone keyboard is the top friction for coding on a phone.

After the saved prompts and `/btw`, the `/` list offers the built-in commands whose word (or another name for it) starts with what follows the `/`. The words stay English, like `/btw`; what each row says is translated. Each one is listed only where it does something (`SlashCommands.available`):

| Command | Offered | Does |
|---|---|---|
| `/diff` (`/changes`) | In a chat whose shown branch has a changes card | Opens **This chat's changes**: every turn's changes card, newest first, with its diffs, edit history and Undo exactly as in the transcript ([change tracking](change-tracking.md)) |
| `/rewind` | In a chat, while the agent isn't working, when Rewind here is offered on the last message the user sent (not the chat's first message, not an imported archive) | Opens Rewind here's confirm sheet on that message ([rewind](rewind.md)); confirming puts its text back in the box |
| `/context` | In every chat, from the first moment (the header's context meter is hidden until something has been counted, so this is the way in before then) | Opens **Context and tokens**, the header meter's sheet: what the last request held, part by part (below) |
| `/usage` (`/limits`) | In every Locus chat | Opens [Usage & limits](usage-limits.md#ways-in) with the chat's provider first; back returns to the chat |
| `/summarise` (`/summarize`, `/compact`) | In a chat, while the agent isn't working, once there are four or more transcript items: the same condition as + → Summarise | Summarises the conversation now, as + → Summarise does ([compaction](compaction.md)) |
| `/review` | In a project chat | Fills the box: review the uncommitted changes with `git_inspect` and list the problems, most serious first, without changing anything |
| `/test` (`/tests`) | In a project chat | Fills the box: find the tests with `project_info`, run them, fix failures and run them again |
| `/init` | In a project chat | Fills the box: read the repository (`project_info`, `code_outline`, its files) and write or update `AGENTS.md` at the top of the project folder |

- **Acting commands clear the box.** `/di` was a search, not a message, so picking `/diff` leaves the box empty.
- **Prompt commands never send.** Like a saved prompt, the text goes in the box with the cursor at its end and the keyboard up, in the language Locus is shown in. It's an ordinary user message, so the system prompt and the tool list are untouched.
- **Why the prompt commands need a project.** A review, a test run and a project's instructions are about one codebase; a chat outside projects has the whole workspace. Home starts chats outside projects, so it offers none of the commands.
- **Why `/init` writes the folder's `AGENTS.md`.** A project's own instructions (`agent-home/projects/<id>/AGENTS.md`, [projects](projects.md)) sit outside the workspace on purpose: the agent can't change them. The repository's `AGENTS.md` is what `project_info` names and the system prompt tells the agent to follow, so that's the file a later chat in the project reads. The user can copy anything that should be frozen into every new chat into the project's instructions.
- **Not offered:** "Summarise from here" on a chosen message stays in the message menus; a command can't say which message.

### Context breakdown

Status: built 2026-12-19 (roadmap December 2026 #10). The context sheet (`ContextSheet.kt`, from the header's meter or `/context`) shows, under how full the window is, what the chat's latest request held:

- **Source.** The exact request the agent loop last sent for the chat (`SentRequestLog`, memory only) and the usage its reply reported, through `SentRequests.breakdown`; no request is rebuilt and nothing extra is sent. The math is `ContextBreakdown` in core/agent, worked out on a background thread.
- **Parts.** The system prompt is cut by the blocks it is built with (`SystemSections`): the persona files and "The user's instructions:" are **Your instructions and persona**; `<memory_index>`, `<project_memory_index>`, `<learned_profile>` and `<recent_chats>` are **Memory and recent chats**; `<available_skills>`, `<available_connectors>` and `<available_agents>` are **Skills and connectors**; `<project>` is **Project**; everything else, the notes appended after the instructions included, is **System prompt**. **Tools** are the definitions sent up front (on device, those the engine is given); tools left for provider-native search are named in a line but not counted. Tool results are **Tool results**; every other message part is **History**. Empty parts are hidden.
- **Counts.** Each part is estimated as compaction estimates (`Compaction.estimateTokens`). When the reply reported usage, the total is the provider's prompt count (`TokenUsage.input`, which every adapter reports as the whole prompt, cached parts included) and the estimates are scaled to sum to it exactly (largest remainder), labelled as an estimated split of the provider's count; the cached share is `cacheRead` over that total (on device, llama.cpp's reused KV cache: "Reused from the last turn"). With no usage reported, every number is labelled an estimate. A bar split by part (`SplitBar`) sits over one row per part with its tokens and share; TalkBack reads each row as "History, 9,655 tokens, 20 percent".
- **States.** Nothing sent yet: the sheet says so and shows nothing else. Request no longer kept (the app restarted, or other chats pushed it out): the chat's totals and a line that the split shows after the next message. Unknown window: the total and the link to set it in Models, no percentage. Coding-agent chats: see [unified agent chats](unified-agent-chats.md), "Slash commands".

## @ mentions

Status: built 2026-12-05 (#458). Typing `@` at the start of the box or after a space or line break, with the cursor in that word, opens a list over the box styled like the `/` list (`MentionQuery`). An `@` after a letter (`me@example.com`), a selection, or a `/` search doesn't open it, and a space ends it.

- **What it searches.** The chat's folder, as its file tools see it: the project's folder in a project chat, the workspace in other chats and on home. Paths are relative to that folder, so in a project chat `src/app.py` is the path `read_file` takes there. The walk is `find_files`' own (`CodeFiles.walk`): no dependency, build or tool folders (`node_modules`, `build`, `.git`, `.locus`, …), nothing `.gitignore`d, no links. Connected folders aren't listed (they aren't files on disk).
- **Off the main thread, capped.** The folder is listed once when an `@` search opens (on the IO dispatcher, `WorkspaceRepository.mentionFiles`), newest first, stopping after 5,000 files or 20,000 files and folders looked at (`FileMentions`). Each change to the query is ranked on a background thread after a 120 ms pause. Closing the list drops the listing, so the next `@` sees new files.
- **Ranking** (`FileMentionSearch`), ignoring case and accents: a file name starting with the query, a name containing it, a path containing it, then a path holding its letters in order, closest together first (`chkretry` finds `src/checkout/retry.ts`); ties go to the shallower, shorter path. A query with a `/` is matched against the whole path. A bare `@` shows the most recently changed files. Five rows; typing more narrows them.
- **Picking** replaces the `@` word with the path in backticks (`` `src/app.py` ``) and a space, with the cursor after it. The `@` isn't kept: the backticked path is exactly what the model passes to its tools.
- **States.** Looking for files (with a spinner, only while the first listing runs); No files here yet (the project's folder or the workspace is empty); No file matches (and, when the walk was capped, that only the first 5,000 files were searched, so type more of the path); Couldn't list the files (type the path; the agent can still read it).
- **Nothing is attached.** Only file names are read. The message is ordinary text: the agent reads the file with its own tools, so the tool list, the frozen prompt and the cached prefix don't change, and the file is read under the chat's permissions like any other read. A locked chat needs no special case: its composer only shows once the chat is open, and the list shows paths, never content.

## Syntax

Variables are written in double braces. Spaces inside the braces and the case of a name don't matter.

| Write | Becomes |
|---|---|
| `{{clipboard}}` | The clipboard's text |
| `{{date}}` | Today's date, written out ("Saturday, November 21, 2026") |
| `{{time}}` | The time now ("14:05" or "2:05 PM") |
| `{{selection}}` | The text that was in the box when the prompt was picked: text shared to Locus, a selection sent with Ask in a new chat from the text-selection menu, or what the user typed |
| `{{field:Label}}` | A box in a form, titled Label, that must be filled |
| `{{field:Label\|default}}` | The same, filled with default and allowed to stay as it is (an empty default makes it optional) |
| `\{{` | A literal `{{` |
| `\\{{` | A backslash, then a variable |

- A field's label ends at the first `|`; spaces around the label and the default are dropped. A label is 1 to 40 characters with no braces; a default is up to 500 characters.
- The same label (ignoring case and outer spaces) is one box, filled into every place it appears. If only one occurrence gives a default, the box takes it; two different defaults are an error.
- At most 12 different fields.
- A `}}` with no `{{`, single braces and backslashes anywhere else are plain text.
- Values are inserted as they are and never read as variables: a clipboard holding `{{date}}` stays that text.

Errors (`PromptIssue.Kind`), each shown under the text in the editor with the variable it's about, and Save stays off until there are none:

| Kind | Example |
|---|---|
| Unknown variable | `{{user}}`, `{{fields:x}}`, `{{{date}}}` |
| Unclosed | `{{date` with no `}}` on the same line |
| Empty | `{{}}` |
| Bad field | `{{field}}`, `{{field:}}`, a label with a brace |
| Too long | a label over 40 or a default over 500 characters |
| Conflicting defaults | `{{field:A\|1}} … {{field:a\|2}}` |
| Too many fields | a 13th field |

The store checks the same before writing (`PromptStore.validate`), so a prompt that can't be filled in is never saved. The editor's chips (Clipboard, Date, Time, Shared text, Field) insert a variable at the cursor; Field inserts `{{field:Label}}` with "Label" (translated) selected to type over.

## Picking one

`ComposerPromptsViewModel.pick` reads only what the prompt uses, then:

1. **No fields, and nothing it needs is empty:** the text goes straight into the box, with the cursor at its end and the keyboard up.
2. **Otherwise** a form opens (`PromptFormSheet`, built from the workflow run sheet's inputs, `WorkflowInputFields`): one box per field, plus a "Clipboard text" box when the prompt uses the clipboard and it was empty or held no text, and a "Text to use" box when it uses `{{selection}}` and nothing was shared or typed. Insert stays off until every box without a default is filled.

What the box holds afterwards (`composerTextAfter`): the prompt replaces a `/` search and the text it took as `{{selection}}`. Any other text already in the box stays, after the prompt and a blank line, so nothing typed is lost.

Each insertion carries a serial and lands once, so it isn't applied again when the screen comes back.

### Clipboard

The clipboard is read only when the user picks a prompt that uses `{{clipboard}}`, at that tap, never while listing or searching. Android 12+ shows its "Locus pasted from your clipboard" toast then; that is expected and is the user's cue. The first item's text is used (HTML is reduced to text); anything else counts as empty. It is cut at 20,000 characters, like selected text shared to Locus.

### Date and time

`{{date}}` and `{{time}}` are text the user inserts into their own message, so they read the way the user does, not the English that model-facing text keeps (docs/design/localization.md, "What stays English"):

- the date is Java's full localized date in the language Locus is shown in (the phone's, unless Settings → Appearance and language picks another): "Saturday, November 21, 2026", "sábado, 21 de noviembre de 2026", "2026年11月21日星期六";
- the time follows the phone's 12- or 24-hour setting (`DateFormat.getTimeFormat`);
- both use the phone's time zone.

## Storage

One file, `prompts.json`, in agent-home: `{"schema": 1, "prompts": [{"id", "name", "text", "createdAt", "updatedAt"}]}`, in the user's order. No Room table and no settings key.

- **Why not Room:** a short ordered list read whole and written whole, with no queries and no relations. A schema change would also block other work (one PR at a time may change it).
- **Why not the settings DataStore:** settings are read on every turn; prompts aren't settings.
- **Backup:** agent-home is in every backup, so prompts are too (`PromptsBackupTest`).
- Writes go to a temporary file renamed into place. A file that can't be read is set aside as `prompts.json.unreadable` instead of being overwritten. Unknown fields are ignored and new ones get defaults, so a file from a newer Locus still loads.
- At most 200 prompts, names up to 60 characters, text up to 20,000.
- No agent tool reads or writes the file.

## Prompt cache

A picked prompt only fills the composer; what is sent is an ordinary user message the user typed or edited. The system prompt, the tool list and the cached prefix don't change, and nothing about prompts is sent to the model.

## Starter prompts

Status: built 2026-12-08. Roadmap: "Starter prompts by role" under "From the coding and everyday-use research" ([research](../research/coding-and-everyday-2026-12.md)). Code: `core/ui/StarterPrompts.kt` (`StarterRole`, `StarterPrompts`, `StarterPromptsSheet`, `starterPreview`), `PromptStore.addAll` and `alreadySaved`, `PromptRepository.addAll`. Tests: `StarterPromptsTest` (core/ui), `SavedPromptsTest` (core/agent), `UiScreenshots.starterPrompts*`, `HomeScreenshots.homeNoChatsStarters`, `ChatScreenshots.emptyWithStarters`.

A new user sees what Locus is for by what they do. 24 short prompts in six roles: students (flashcards from notes as an artifact, quiz me on a PDF, explain a topic, a study plan with a reminder per session), writers (tighten a draft, reply to an email, headlines, an outline), small business (receipt photos into `expenses.csv` with a monthly total, reply to a customer, competitors' prices from the web, social posts), researchers (find and compare 3 sources, summarise a PDF, recent papers, notes into a CSV table), developers (explain code, write and run a script, fix an error, a commit message) and everyday life (meal plan and shopping list, a weekly reminder, split a bill exactly, a packing list from the forecast). Each one uses something Locus can do (attachments, the workspace, web search, artifacts, `remind_me`, `calculate`) and the prompt syntax above: `{{selection}}` for the text it works on, `{{field:…}}` with defaults for the blanks.

- **Where.** The empty Home (a card above "no chats yet", while there are no chats), a new chat's suggestions (Browse starter prompts under them), the prompt picker (a row under New prompt, and a button in its empty state), and Library → Prompts (a row, also while there are none).
- **The sheet.** Role chips, then that role's prompts, each with its name, a one-line preview (blanks as `[Label]`, the shared text as `…`) and Add, or a check once added; **Add all N** beside the role's name adds the ones not yet added. The sheet stays open, so several roles can be added in a row; a failure shows a banner in it.
- **Written once, in the user's language.** Names and texts are string resources, translated (es, pt, zh-Hans, ar, field labels too); adding reads them in the language Locus shows then and saves ordinary prompts. Nothing ties them back to the catalog: they are edited, reordered and removed like any other, and a language change doesn't rewrite them.
- **No copies.** A starter counts as added when a saved prompt has its name (ignoring case) or its exact text, so a renamed or reworded one is the user's and adding the set again doesn't bring back a second copy. `addAll` checks every prompt first and writes once; it stops at 200 prompts.
- **Prompt cache.** Unchanged: adding prompts only writes `prompts.json`; picking one still only fills the composer.

## Limits

- Field boxes are text only; the workflow input types (number, choice, boolean) aren't offered for prompts yet.
- Reordering is Move up and Move down, not drag and drop.
- Not yet tried on the phone (nor the built-in commands and `@` mentions).

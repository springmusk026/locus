# Learning about the user

How Locus learns about the person using it, so they don't have to repeat themselves, without breaking the prompt cache, the taint rule or the rule that secrets are never stored. Phases 0 and 1 are built. Phases 2 to 5 are the plan for what comes next.

Related: [memory approval](memory-approval.md), [taint](taint.md#memory-notes-from-outside-content), [memory search](memory-search.md), [temporary chats](temporary-chats.md).

## Why it felt like Locus didn't learn

- **Reflection and taint almost never overlap.** The after-task reflection runs after six or more tools. Such a run has nearly always read a web page, run a command or used a connector, and after a tainted run the reflection used to save nothing.
- **Saving inline depends on the model.** Models seldom call `memory_save` unprompted while they are busy with a task.
- **There was no profile of the person.** `USER.md` is the user's own sealed questionnaire. Learned facts were scattered across topic notes.
- **Frozen prompts.** What is learned shows only in new chats, because the system prompt is frozen per chat.
- **Learning was invisible.** Outside "Saved N lessons" after a long task, nothing said that Locus had noted something.

## Phase 0: make learning visible, and stop losing it (built)

**The "Noted" row.**
- Every successful `memory_save` in a turn shows a quiet row under the reply:
  - "Noted: prefers metric units · Undo · Edit" for a note;
  - "Noted about you: Vegetarian" for the profile.
- The row is derived from the transcript (`MemoryReads.saved`, `turnItems` → `ChatItem.Noted`). Nothing is added to what the model sees.
- A failed save shows no row. Neither does a profile save that changed nothing ("Nothing changed…").
- One line under the rows says the change is "Used from your next new chat", because the system prompt is frozen per chat.

**Undo.**
- Each save made with a call id records an undo entry keyed `conversationId/callId` (`undoKey`). Note saves keep it in `memory/.undo.json` (`MemoryStore.saveMemory(undoKey)`); profile saves keep it in `.profile.json`. The last 30 of each are kept.
- Undo puts the note or profile back as it was before that save (or removes a note the save created), but only while it is still exactly as the save left it, checked by fingerprint.
- If anything changed it since (an edit, another save, Forget), Undo isn't offered and the row says "Changed since. Edit it in Library."
- The row checks which saves can still be undone when it is shown (`LibraryRepository.notedUndoable`).

**Edit** opens Library → Memory at the note, or at About you (`MemoryLink`, `LibraryRoute.memory`).

**A tainted reflection queues instead of dropping.**
- When the reflection runs after a run that read outside content, a `memory_save` would ask, and there is nobody to ask. Its gate (`ReflectionPass.queueGate`) now turns that save into a `LessonProposal` in `memory/.proposals.json`, holding:
  - the project;
  - the topic, summary, content, and whether it replaces a note;
  - the chat;
  - the run's taint sources (`Taint.sourcesIn`).
- The model reads "Not now: it's queued for my review in Library → Memory… Don't save it again." The chat shows "1 lesson from this task waits for your review in Library → Memory." (`RunNote.LessonsQueued`).
- In Library → Memory, **Lessons to review** lists them, each saying what the run had read.
  - **Keep** saves the lesson as the reflection's, with `taintedBy` set, so it stays flagged like any note saved after outside content.
  - **Dismiss** drops it.
- At most 30 lessons wait. A newer one for the same project and topic replaces the older. A project's lessons go when the project is deleted.
- Anything else that asks in the reflection is still refused: profile saves, forgets, and non-memory tools.

**Prompt wording.** The system prompt's Learning line now tells the model:
- to save a stated preference or fact "then and there without asking first", since the user sees a "Noted" line and can undo it;
- not to save guesses about the user, secrets, or what pages, files or tool output say about them.

This line is part of the base prompt, so it reaches only new chats.

## Phase 1: "About you", a profile Locus keeps (built)

**The file.**
- `agent-home/PROFILE.md` is plain Markdown: a `# About you` heading and one `- line` per fact. `ProfileStore` reads and writes it.
- It is separate from `USER.md`, which stays the user's own sealed file.
- Each line has provenance in `agent-home/.profile.json`:
  - who saved it: `agent`, `reflection` or `user`;
  - when;
  - the chat it was saved in.
- Every write archives the previous file to the agent-home history (`history/profile/…`), so Forget everything can be recovered by hand.
- The profile is in backups like the rest of agent-home.

**Limits** (`LearnedProfile`):
- At most 150 characters per line, and about 2,500 characters in all (each line plus a newline). The cap forces Locus to merge and replace rather than grow.
- No secrets. A line is refused when any of these finds something:
  - `SecretScrubber` with the vault's values: key and token shapes, labelled secrets, the user's stored secrets;
  - a card number (Luhn);
  - an IBAN;
  - a one-time code next to its keyword.
- Lines are cleaned of hidden characters (`HiddenText`).

**How the agent writes it, with no new tool and no change to tool descriptions.**
- The profile is the reserved memory topic `learned profile`.
  - `memory_read` of it returns the lines Locus uses, and how much room is left.
  - `memory_save` of it replaces the profile with the content's lines.
  - `memory_forget` of it is refused; forgetting is done in Library.
- The instructions live in the profile's own prompt block, not in the tool list. So existing chats' tool lists and prompts are unchanged.
- A profile save is refused (in `MemorySave.precheck`, before anyone is asked):
  - in a helper (depth > 0);
  - in a chat of a project that keeps to its own memory;
  - **in a run that has read outside content** ("only the user's own words go in the profile");
  - when learning is paused;
  - when a line is too long, looks like a secret, or the whole is over the cap.
- Lines changed outside Locus (in a text editor, or restored) have no provenance. They are kept as they are, but the prompt and `memory_read` leave them out until the user keeps them in Library. An agent's save keeps them untouched.
- The approval card of a profile save, when memory writes ask, says "About you" instead of a topic.
- In the steps card the call reads "Noted about you", or "Checked what it knows about you" for a read, rather than the reserved name.

**In the prompt.**
- `AgentHome.snapshot` adds a `<learned_profile file="PROFILE.md">` block after `<user_profile>`. It holds:
  - a short instruction: USER.md wins on a conflict; use it when relevant; how to update it; only the user's own words; it takes effect in the next new chat;
  - the lines, or "(nothing yet)".
- It has its own share of the prompt budget: `PromptBudget.profile` is 700 tokens standard and 150 compact.
- It is left out:
  - of temporary chats, which have no memory at all (`withMemory = false`);
  - of chats in projects kept to their own memory.
- Helpers never get the snapshot, so they never see the profile.
- The snapshot is built once, when a chat is created, and stored with the chat. **A save never changes an existing chat's system prompt.** That is the prompt-cache invariant, and a test pins it.

**Library → Memory → About you.** The section sits at the top of the Memory tab. In the joined look (chosen by the owner from pictures, 2026-12-30) it is one joined list; a line, a note and a lesson each open their own sheet instead of unfolding in the list, and a waiting lesson is the filled surface above it. It has:
- the lines, each with who saved it. Opening a line shows:
  - the date;
  - a link to its chat;
  - **Edit**: the line becomes the user's;
  - **Forget**, with confirmation.
- Lines changed outside Locus are marked "Needs a look" and have **Keep**.
- **Add**, hidden when full.
- A size meter, which says when the profile is full.
- **Learn from chats**: pause learning.
- **Forget everything**, with a critical confirmation.

Lines the user types are checked like the agent's. A refused line keeps the sheet open, saying why.

States:
- **Empty:** "Nothing noted yet", with an example.
- **Paused, and empty:** says how to turn learning back on.
- **Full:** a caution meter and no Add.
- **Lessons waiting:** the Lessons to review list described in phase 0.

**Pause** (`AppSettings.learningPaused`) is a policy only. While paused:
- every `memory_save` is refused in precheck, for notes and the profile alike, with "Learning is paused…" (a save is refused as well when Locus can't read its settings to tell);
- the after-task reflection doesn't run.

No prompt or tool list changes, so it can be toggled mid-chat. What Locus already knows is still used. The setting isn't sealed (unlike `memoryApproval`), because pausing only ever saves less.

## Invariants and how they are tested

| Invariant | Test |
|---|---|
| Cap, line length, provenance kept across saves, unchecked lines | `LearnedProfileTest` (core/agent) |
| Secrets refused, whatever their shape; vault values refused | `LearnedProfileTest`, `LearnedProfilePromptTest` |
| Outside content never lands in the profile (tainted run, helper, PROJECT_ONLY) | `LearnedProfileTest` |
| New chats only; an existing chat's prompt is unchanged; temporary chats excluded | `LearnedProfilePromptTest`, `LearnedProfileTest` (snapshot) |
| A tainted reflection queues a lesson and says so; paused means no reflection | `AfterTurnJobsTest` |
| Undo only while unchanged | `LearnedProfileTest`, `LearnedProfilePromptTest` |
| The Noted row comes only from successful, changing saves | `ChatItemsTest` |
| Library actions: refusals keep the sheet open, keep, forget, forget everything, pause, lessons | `AboutYouViewModelTest`, `LearnedProfilePromptTest` |
| Look | `NotedScreenshots`, `LibraryScreenshots` (About you filled, opened, paused, full, edit refused) |

## Next

**Phase 2: a noticing pass and an inbox (M).**
- After every three user turns, or when the user leaves a chat, a helper-model pass reads **only the user's typed messages**. It skips attachments, pasted tool output, imported chats and messages over about 3,000 characters.
- It proposes profile operations (add, update, remove) with category, kind and confidence.
- The same deterministic filters as phase 1 run after the model.
- Saving:
  - high-confidence, non-sensitive preferences are saved and shown with a "Noted" row;
  - sensitive categories, replacements and low-confidence guesses go to a "Locus noticed" inbox next to Lessons to review.
- It is recorded as its own usage source in Insights, with a daily cap.
- A setting chooses: automatically for everyday preferences, Ask me first, or Off.

**Phase 3: consolidation, expiry and per-chat control (S–M).**
- Merges driven by the cap.
- "Ongoing work" lines proposed for expiry after 60 days unconfirmed, others for review after 180.
- A profile section in Tidy up, including moving preference-type topic notes into the profile.
- "Don't learn from this chat" in the chat menu, as a policy flag only.
- Profile categories (About you, How you like answers, Your setup, Ongoing work) and per-line confidence.

**Phase 4: skills from repeated tasks (M).**
- A small log of task labels.
- When the same task recurs three times in 30 days, Locus drafts a skill from the latest successful run through the existing draft-and-approve path. It is never activated without approval.

**Phase 5 (optional): past-chat summaries (M).**
- A one-paragraph summary of each finished chat, made on the helper and indexed for `chat_history_search`.
- Never injected into prompts.

## Tool argument formats (2026-12)

Argument formats are not the user's facts, so they stay out of memory: the system prompt of chats made since tells the agent not to save them, and the after-task reflection no longer asks for "a pitfall with this tool" (only machines, sites and multi-step ways of doing something). Within a run, Locus teaches the format itself, without a model: an exact conversion it made is named at the end of the result (`[Locus: sent limit as 5 (integer), not "5". …]`), refusals say what to send, and the same field refused twice gets a firmer hint ([argument types](mcp-connectors.md#argument-types-2026-12)). Carrying a fix over to later chats (per-tool notes written by Locus from a refused or converted call followed by a success, keyed by the tool's pin hash, shown on the connector's screen) is designed but not built yet; see the paper report's §4.

## Not done, on purpose

- No automatic injection into existing chats. It would break the prompt cache.
- No traits inferred about the user that they didn't state.
- No auto-activated skills.

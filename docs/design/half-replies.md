# Half-written replies

Status: built 2026-12-27. Not yet tried on the phone. Code: `HalfReplies.kt` (core/data, agent), `RunState.half`, `HalfReplyUi.kt` (feature/chat).

A reply is stored in the chat only when it is complete. (One case is different: a reply stopped, or failed for good, after a picture arrived is stored with its words so far, [reply-pictures.md](reply-pictures.md).) Until then its text was only in memory, so it was gone when the user tapped Stop, the connection failed for good, Android closed Locus, or a retry started the reply over. Now that text stays on the screen, marked as unfinished or replaced, and nothing else treats it as a reply.

## What is saved, when and where

- **What:** the text of the chat's one reply in progress (no reasoning, no half tool call), and the message it was written after. If several attempts got somewhere, the longest one.
- **Where:** `no_backup/half-replies/<chat id>.json`, one file per chat, since a chat has one run at a time. Written as parked approvals are: a temporary file, synced, renamed. No database row, so history, search, titles, exports, statistics and backups never see it, and neither does the model: requests are built from the stored messages only.
- **When:** at most every 3 seconds while text streams, and once when the run ends without the reply. The writes go to one background thread of their own; the stream only leaves a note that there is something to save. Nothing waits for a write, not even the run's end, so the service and the wake lock are never held for one. Between texts nothing wakes up. If Android kills Locus, up to about 3 seconds of text are lost.
- **A temporary chat** keeps it in memory only, like its draft.

## What the chat shows

- **Unfinished reply**, after Stop, an error or a restart: the text where the reply would be, with Copy, and a line saying that the model doesn't see it. The banners with Continue, Try again and Run again stay as they were; "No reply to your last message" becomes "The last reply wasn't finished."
- **Replaced**, while the same reply is written again (a retry, a backup model, Continue or Try again): the earlier text stays above the new one, smaller and muted. It goes when the new reply is stored. If that one stops too, the longer of the two stays.
- **Never the same words twice.** While the new text only repeats the start of the earlier one, just the earlier one shows; once it has all of it, just the new one. Text of earlier steps is stored with their messages and isn't part of this.
- **Only where it belongs:** at the end of the branch it was written on, right after its message. Notes that Locus itself adds after it (a helper's report, an undo) don't push it out. A new message, a rewind, a summary or another branch does.
- **A locked chat's** text shows only in the chat's own screen, behind its lock. No notification, widget or list has it, and Diagnostics never gets a word of it.

## Every way it is deleted

| When | What happens |
|---|---|
| The reply is stored (or any other message of the run is) | File and text go. An empty answer that holds only reasoning is no reply: the text stays, after it |
| A new run starts somewhere else in the chat (a new message, an edit, a branch) | They go as that run starts |
| Regenerate stops or fails before it stored anything, and the old reply shows again | The new text goes: it has no place beside the old reply. Text the old branch itself ended with stays, unless the new run got as far as asking the model |
| A Stop that lands just as the reply is stored | They go once the run sees that the chat has the reply |
| Compare models: the first model's answer ended unfinished, and the chat's own model starts | They go |
| The chat is deleted, in any way (`ChatDeleter`), helpers, run chats and temporary chats included | The file goes after the rows, with its temporary copy; a run that ends later can't write it again. A delete cut short is finished at the next start |
| The next start | A file goes if its chat is gone, the chat went on, or it can't be read. Left-over temporary files too |

## Every way a run ends

`AgentRunner.streamTurn` has one `finally` that keeps the text, and all of these pass through it: Stop (also at a budget pause or from a notification), a helper's or scheduled run's stop, a scheduled run's time limit or its worker being cancelled, an error after the last retry, any exception, and deleting the chat (its text then goes with the chat). Only the process dying doesn't; the file is for that. A run stopped before it asks the model, or whose place a parked approval takes at the start, has no text of its own; what an earlier run left stays. Parking on an approval, the step limit, a budget stop, a refusal and a cut-off reply all come after the reply was stored.

## Which chats

Every reply that `AgentRunner` streams: all API providers, **on-device models** (they run in the same agent loop), scheduled and triggered runs, comparisons and approved plans. Not covered: **coding agents' chats** (`ExternalAgents` streams those, and saves their transcript itself while it grows), helpers' own chats, side questions, and summaries.

## Tests

`HalfRepliesTest` (the store), `HalfReplyRunTest` (runs: Stop, an error, a retry, a backup, a restart, the next request, a delete), the "stopped at every step" tests, `RegenerateStoppedTest`, `HalfReplyUiTest`, `ChatViewModelTest` (only at its own place), `ChatScreenshots` (`chat-half-unfinished`, `chat-half-replaced`) and `ArabicScreenshots` (`arabic-half-replies`).

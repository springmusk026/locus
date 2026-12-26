# Move a draft to another chat

Status: built 2026-12-17; search, unlock-first and Undo added 2026-12-19. Not yet tried on the phone. Code:
`DraftMove.kt` (`DraftMoves`, `DraftMover`), `DraftMoveSheet.kt` and `DraftUndo.kt` (feature/chat),
`ChatViewModel.moveDraft` / `undoDraftMove`, `ChatDrafts.hand` / `take` and `ChatDrafts.moves` (`DraftMoveRecord`,
core/data); quotes: `QuoteDrafts`, `DraftMoveRecord.quotes`, `PendingQuotes.movedBack`.

## The problem

People start typing in the wrong chat: a question for a project chat typed into the one that happens to be open, or
a long prompt that deserves a fresh chat. Copying the text over works, but attachments don't copy, and the old chat
keeps a draft nobody meant to leave. OpenMinis 1.16 added moving a draft between chats; this is Locus's version.

## What the user gets

- **+ → Move draft to…** in a chat's composer, under the attachment rows, while the box holds text or files. Not on
  home (its draft already becomes a new chat), not on an imported archive (it takes no messages), and not while a
  sent message is being edited (the box then holds the edit).
- **The sheet** ("Move draft to…"): **New chat** first ("Starts with this draft, in this chat's project if it has
  one"), then a **Search chats** field and **Recent chats**: up to 30 other chats, newest first, with their project and "Has a draft: this goes
  after it" when they have one (rows wrap to two lines). Loading says "Loading chats…"; with no other chats, "No other chats yet. Start a
  new one with this draft."
- **Search** narrows the list to chats whose title or project contains what's typed, in any case, newest first, at
  most 30, under **Matching chats** (`DraftMoves.filter`). It reaches every eligible chat, not only the 30 newest.
  A locked chat listed unnamed never matches a query (its title isn't known to the sheet); it shows only with the
  field empty. Nothing matching says "No chats match "…"." The query survives a rotation.
- **Picking a chat** closes the sheet, moves the text and attached files, empties this composer and opens the chat
  it went to, with the draft in its box and the files above it. Back returns to the chat it came from. When that
  chat is already open further back (home → A → B, B's draft moved to A), Locus goes back to it instead of opening
  it a second time (`AppNavigation.returnToChat`), closing the chat the draft left and keeping any other screens between them behind it: two screens of one chat share a view model and a draft, and the
  one behind would write its older text over the moved one.
- **A chat already open** adds what arrives after what its box holds (`ChatDrafts.hand` → `DraftEvent.Arrived`); a
  chat opened later reads it from its saved draft. Either way the files join its composer.
- **Quotes move with the draft** (docs/design/quote-reply.md): passages quoted from replies (`QuoteDrafts`) go with the
  text and files, also as a draft of quotes alone (the + sheet's row shows for it), and join after the target's own
  quotes, all of them, even past the composer's limit of 10, so none is lost. The target holds them (written on the quote
  drafts' own writer) before the source lets go of them; one quoted in the source meanwhile stays there. Undo takes
  exactly the moved ones back, as the target has them now (a comment written there stays), or as they moved if one was
  removed there, so they're in both chats or one, never in neither. A chat holding only quotes holds a draft: home lists
  it, the sheet says "Has a draft", and Undo's new chat made for the move is kept while it holds quotes of its own.
- **A new chat holding a moved draft** is listed on home until it's sent or emptied, though nobody wrote in it yet
  (home otherwise hides empty chats).
- **Undo.** The chat the draft went to says "Draft moved here from <chat>" ("from another chat" when that chat is
  untitled or locked and unnamed) with **Undo**, for as long as the message shows. Undo puts the box back as it was:
  the target's own draft from before when the box is just that plus the moved text, else the box without the moved
  text and the blank line joining it while the moved text is still a whole block there (it starts the box or follows
  a blank line, and ends the box or a blank line follows it; where the move put it first, else the last such block),
  else the box as it is: the moved text was edited, or typed straight on from ("Call Ana" became "Call Ana
  tomorrow"), and a short moved text inside a word ("a" in "banana") is never cut out (`DraftMoves.withoutMoved`).
  The moved files leave its composer; the text and the files as they were in the source go back to the source as a
  move does (saved draft, in memory only for a temporary source, then `ChatDrafts.hand`), and the source opens (back
  to it, normally further down). That hand-back offers no Undo of its own; joined with a real move into the source
  that hasn't shown yet, the real move's Undo is still offered. A new chat made for the move is deleted once the source
  shows the draft again (the target has been left by then) when the source was open further back, the normal case,
  and the new chat holds nothing beyond what moved: no messages, no draft, no other files, no text left in its box
  after Undo. Otherwise it's kept; left empty, it's hidden from home like any empty chat. A second Undo, or one after
  the message went or the draft was sent (even before the message showed), does nothing.
- **If it fails** (a chat deleted meanwhile, a file that can't be copied into a project's folder), nothing moves, a
  new chat made for it is deleted again, and the chat says "That chat was deleted, so the draft is still here." or
  "Couldn't move the draft. It's still here, with its files."

## Decisions

- **Which chats.** Locus chats only, not this chat:
  - not a coding agent's: its composer sends to the agent, which refuses attachments with credential-like names
    and limits their size (`attachmentFor`'s `limit`), so Locus's drafts and files don't map onto it;
  - not an imported archive: it's read-only and takes no messages;
  - not a temporary chat: it's gone when left, and the draft with it.
  A chat that's running a turn is offered: the draft just waits in its box, as typed text would (`targets` never
  looks at running state). `DraftMoves.targets` returns every eligible chat, newest first; the sheet lists
  `DraftMoves.MAX_TARGETS` = 30 at a time, and search reaches the rest.
- **Locked chats follow the app lock.** A locked chat this session hasn't opened is listed as "Locked chat" with a
  padlock, without its title, as home lists it (`AppLockStatus.redactInApp`). Until the lock's state is known the
  sheet says "Loading chats…" rather than listing anything. Picking it asks for the phone's lock first
  (`rememberUnlock`, "Unlock to move the draft into this chat"), with the sheet still open; the draft moves only once
  it's unlocked, and backing out of the prompt leaves everything as it was. A note under the list says so. Its draft
  isn't hinted at.
- **Undo is kept in memory, per target.** `DraftMover.move` records the last move into each chat
  (`ChatDrafts.moves`, a `DraftMoveRecord`: source, target, text, the files as placed in the target and as they were
  in the source, the target's draft before, whether the chat was made for it, and whether the source is temporary). It's forgotten when the message
  goes without Undo, when the target's draft is sent, and when Undo takes it (once). A target opened later (its
  draft read from disk) still offers Undo once, from the record. A rotation while the message shows ends the offer.
- **Undo never loses text.** When the box can't be put back exactly, the moved text stays there and goes back to
  the source too: in both chats, never in neither. A source deleted meanwhile leaves the draft in the target ("That
  chat was deleted…").
- **Nothing deletes files.** Moving copies a file into a project's `inbox/` when the target needs it there
  (`attachmentFor` only copies); removing an attachment, Undo, and deleting a chat made for the move never touch the
  workspace. A copy made in a project's inbox stays after Undo; the source gets its original file back.
- **Nothing is overwritten.** A target that has its own draft keeps it; the moved text goes after it, separated by a
  blank line (`DraftMoves.merged`).
- **The source is cleared only after the target holds it.** `DraftMover.move` creates the chat if needed, makes each
  file fit the target's folder (`WorkspaceRepository.attachmentFor`: a project chat's tools are rooted in its
  project, so a file outside it is copied into the project's `inbox/`), writes the target's draft and hands over the
  files. Only when that returns does the view model clear this chat's saved draft and attachments, and the
  screen empties the box (`DraftEvent.MovedAway`, a view-model event, so a rotation meanwhile doesn't lose it). If
  the box was typed in meanwhile, it keeps what it holds: the text is then in both chats, never in neither. A
  second move can't start while one is under way. Drafts are written on
  one writer thread, in order, so a process killed in between leaves the draft in both chats, never in neither.
- **Attachments travel in memory.** A composer's unsent attachments were never saved across a restart (only the
  text is), so the moved ones are handed over in memory (`ChatDrafts.handAttachments`) and the target's view model
  takes them when it starts. The files themselves are in the workspace either way.
- **A new chat** starts on the default model in this chat's project (none for a temporary chat), like New chat.
- **No model involvement.** Nothing is sent, and no prompt or tool changes, so prompt caches are untouched.

## Tests

`DraftMoveTest` (feature/chat: which chats are offered, all of them, newest first, locked ones unnamed until the
session is unlocked; search: blank shows the newest 30, title and project match in any case, an unnamed locked chat
never matches, matches capped at 30; the move record, a temporary source marked in it; Undo's box text, only a whole
block taken out (text typed straight on, a short text inside a word, the block where the move put it); merging; text and files to an existing chat; a new chat in the project; nothing moves on failure and a
chat made for it is deleted; a chat that's gone or the same chat refused), `ChatViewModelTest` (the source is
cleared and told to open the target; a target open further back gets the text; a deleted target leaves the draft; Undo puts the box, the files and the source's draft back (a file
from outside the workspace: the inbox copy leaves the target, the original goes back), a second Undo does nothing and
the hand-back offers none; Undo of a move into a new chat deletes it, and keeps it when a file was added there; a
moved draft sent at once can't be undone; the message going keeps the move),
`ChatQuotesTest` (a draft of quotes alone moves after the target's own, and Undo takes them back with a comment edited
there), `ConversationsViewModelTest` (an empty chat with a draft is listed), `AppNavigationTest` (back to a chat open
further down), `ChatDraftsTest` (core/data: what's handed is taken once; the move record is
kept per target and taken once; a hand-back says it's one, joined with another it still is, joined with a real
move it isn't, and the chats to delete add up), and the `chat-sheet-move-draft*` screenshots (the sheet
with chats, a locked one, loading, none, a matching search, a search matching nothing; the + sheet's row).

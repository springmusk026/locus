# Move a draft to another chat

Status: built 2026-12-17. Not yet tried on the phone. Code: `DraftMove.kt` (`DraftMoves`, `DraftMover`) and
`DraftMoveSheet.kt` (feature/chat), `ChatViewModel.moveDraft`, `ChatDrafts.handAttachments` / `takeAttachments`
(core/data).

## The problem

People start typing in the wrong chat: a question for a project chat typed into the one that happens to be open, or
a long prompt that deserves a fresh chat. Copying the text over works, but attachments don't copy, and the old chat
keeps a draft nobody meant to leave. OpenMinis 1.16 added moving a draft between chats; this is Locus's version.

## What the user gets

- **+ → Move draft to…** in a chat's composer, under the attachment rows, while the box holds text or files. Not on
  home (its draft already becomes a new chat), not on an imported archive (it takes no messages), and not while a
  sent message is being edited (the box then holds the edit).
- **The sheet** ("Move draft to…"): **New chat** first ("Starts with this draft, in this chat's project if it has
  one"), then **Recent chats**: up to 30 other chats, newest first, with their project and "Has a draft: this goes
  after it" when they have one (rows wrap to two lines). Loading says "Loading chats…"; with no other chats, "No other chats yet. Start a
  new one with this draft."
- **Picking a chat** closes the sheet, moves the text and attached files, empties this composer and opens the chat
  it went to, with the draft in its box and the files above it. Back returns to the chat it came from. When that
  chat is already open further back (home → A → B, B's draft moved to A), Locus goes back to it instead of opening
  it a second time (`AppNavigation.returnToChat`): two screens of one chat share a view model and a draft, and the
  one behind would write its older text over the moved one.
- **A chat already open** adds what arrives after what its box holds (`ChatDrafts.hand` → `DraftEvent.Arrived`); a
  chat opened later reads it from its saved draft. Either way the files join its composer.
- **A new chat holding a moved draft** is listed on home until it's sent or emptied, though nobody wrote in it yet
  (home otherwise hides empty chats).
- **If it fails** (a chat deleted meanwhile, a file that can't be copied into a project's folder), nothing moves, a
  new chat made for it is deleted again, and the chat says "That chat was deleted, so the draft is still here." or
  "Couldn't move the draft. It's still here, with its files."

## Decisions

- **Which chats.** Locus chats only: not a coding agent's (its composer sends to the agent, with its own attachment
  rules), not an imported archive, not a temporary chat (it's gone when left), not this chat. Newest first, at most
  `DraftMoves.MAX_TARGETS` = 30; older chats are reached by opening them and pasting.
- **Locked chats follow the app lock.** A locked chat this session hasn't opened is listed as "Locked chat" with a
  padlock, without its title, as home lists it (`AppLockStatus.redactInApp`). Until the lock's state is known the
  sheet says "Loading chats…" rather than listing anything. Picking it opens it through
  `ChatLockGate`, which asks for the phone's lock first; a note under the list says so. Its draft isn't hinted at.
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

`DraftMoveTest` (feature/chat: which chats are offered, newest first, locked ones unnamed until the session is
unlocked; merging; text and files to an existing chat; a new chat in the project; nothing moves on failure and a
chat made for it is deleted; a chat that's gone or the same chat refused), `ChatViewModelTest` (the source is
cleared and told to open the target; a target open further back gets the text; a deleted target leaves the draft),
`ConversationsViewModelTest` (an empty chat with a draft is listed), `AppNavigationTest` (back to a chat open
further down), `ChatDraftsTest` (core/data: what's handed is taken once), and the
`chat-sheet-move-draft*` screenshots (the sheet with chats, a locked one, loading, none; the + sheet's row).

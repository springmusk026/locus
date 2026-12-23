# Quote part of a reply

Status: unreleased (#777). Not yet tried on the phone.

## The problem

To ask about one paragraph of a long answer, or correct three points of a plan, the user copied it, scrolled down,
pasted and typed, once per point. Reply text could be selected, but nothing in the chat used the selection.

## What the user gets

- **Select part of a reply, tap Quote** in the selection toolbar, beside Copy. The passage becomes a small card above
  the text box and the cursor goes to the box, ready for the comment. Works in Locus's own chats and in
  coding-agent chats, in saved replies and in one still being written.
- **More → Quote reply** under a reply quotes all of it. TalkBack offers the same in the reply's Actions menu, so
  quoting never needs a drag selection.
- **Several quotes** wait together, at most 10. Each card has Remove. Tapping a card opens the whole passage with a
  field for a comment on that passage alone; the card then shows the comment.
- **Long passages** keep their start and end, 4,000 characters in all, with a line saying how much was left out. The
  card and its sheet say so.
- **Sent**, the message shows its quotes above the user's words.

## Decisions

### Selection

Compose Foundation's own pieces, with no dependency, AppCompat or theme change: `SelectionContainer(state, …)` with
`SelectionState.selectedTexts`, and `Modifier.appendTextContextMenuComponents` for the toolbar entry. The clipboard
isn't touched.

`selectedTexts` holds one text per block. `QuoteText` joins them into plain text:

- paragraphs, headings and list items: one line each; a list marker, which is a text of its own, joins its item;
- table cells: one line per row, cells separated by ` | `;
- code: its lines as they are, indentation kept;
- inline maths: its LaTeX source, as Copy gives. A display formula or a diagram is a drawing that can't be selected;
  Quote reply includes its source, because it quotes the reply's Markdown.

### What the model receives

- **Locus chats.** The passages ride on the user's message as a Locus result part (`ModeNote.result`), as an element
  picked in the browser does, each between markers and numbered. The user's own words stay the message's text. A
  comment on one of several passages is written `[2] comment` there, so it still reads right in the queue, an edit,
  a search and a summary. With one passage there is no number.
- **Coding-agent chats.** Plain Markdown, which every agent reads: each passage as a `>` block followed by its comment,
  then the rest of the message. No ACP feature is needed.

### Trust

A quote is the reply's text, never the user's words.

- **Named hosts and files.** The result part is outside `Message.userText`, so a host, address or file name in a quote
  names nothing for taint, remembered approvals or the safety reviewer. In an agent chat only the user's words are
  searched for `@` files to send. A host the user types in a comment counts, as anything typed does.
- **Taint.** Quoting in the same chat leaves the run's taint as it was: the reply's sources are already in the history.
  The quote also records what its chat had read when it was taken (nothing, only local command output, or outside
  content), because a quote can leave that history: moved to another chat with its draft, or kept through a rewind.
  `Taint.sourcesIn` counts a recorded quote as a source of the same strength, never a stronger one.
- **Markers can't be forged.** A passage that contains the closing markers has them broken up.

### Drafts

Quotes are part of the draft. `QuoteDrafts` keeps them in one small JSON file per chat in no-backup storage, beside
`ChatDrafts`, with no database change, so they survive rotation, leaving the chat and the process being killed. (A
composer's attachments live in memory only; quotes do better, because a quote can't be picked again as easily.) A
temporary chat's quotes stay in memory. Deleting a chat deletes them.

- **Move draft to…** takes the quotes along, and **Undo** brings them back; the target's own quotes stay.
- **Switching to a coding agent**, and back, keeps them.
- **Edit** of a sent message keeps the quotes it was sent with. **Rewind** to it puts them back above the box,
  before any waiting there, so the numbers in its words still fit. If that makes more than ten, the newest waiting ones go,
  and the chat says so.
- An answer to the agent's open question leaves the quotes waiting, as it leaves attachments.
- A message spoken in voice mode (a Locus chat's or a coding agent's) leaves the quotes waiting in the composer, as a
  coding agent's voice leaves its files: nothing on the voice screen shows them.
- A quote is added the moment it's taken, recorded as outside content; what its chat had read is put right a moment
  later. A Send tapped straight after takes it, never stronger than it may be.

### Not offered

Imported archives and helpers' transcripts (nothing can be sent there), and text in tool output and diffs.

## Code

- **Engine.** `QuotedPassage` and `QuoteOrigin` (core/model `QuotedPassage.kt`; an unknown origin reads as `OUTSIDE`);
  `ModeNote.QUOTED_REPLIES_OPEN`, `isQuotes`, `hasQuotes` (`Message.kt`; `isAgentNote` is false for a message with
  quotes). `QuotedReplies` (core/agent): `passage` (clean, break up markers, `shortened` to `MAX_CHARS` 4,000),
  `MAX_QUOTES` 10, `forModel`, `parse`/`of` (ids are the quote's number, so a transcript read again is equal),
  `originOf`, `neutralise`. `QuoteWords`: `userWords` (`[n] comment` lines, numbered on from an edited message's own)
  and `markdown` (`>` blocks for coding agents and exports).
- **Trust.** `Taint.sourcesIn` adds `QuotedReplies.SOURCE` ("a quoted reply") for a quote that recorded outside
  content, or local output unless `skipLocal`; receipts word it as "quoted replies" (`TaskReceipts.OutsideSource`).
  The passages are a result part, so `trustedUserMessages`, `Taint.hostsIn`, `LinkGuard.namedHosts` and remembered
  approvals never read them. `Compaction.fromPrompt` shows them as "[quoted reply text n]"; a quoting message's words
  stay in the checkpoint's kept user messages, its passages don't.
- **Runner.** `AgentRunner.send`, `sendCompare`, `edit` (the message's own quotes, then the composer's) and the queue
  (`QueuedMessage.quotes`, `toChatMessage`) take `quotes`.
- **Drafts.** `QuoteDrafts` (core/data, `noBackupFilesDir/quote-drafts/<chat>.json`); `PendingQuotes` (feature/chat)
  is a chat's composer's, for both view models. `ChatDeleter`, `RunRetention.hasDraft`, `StagedChatDeletes`
  (`QuoteDrafts.draftKey`), home's list and "Move draft to…" (`draftTexts`) count a chat holding only quotes as holding a
  draft. `DraftMover` and `DraftMoveRecord.quotes` move them and Undo takes them back (`PendingQuotes.movedBack`).
- **UI.** `QuotableSelection` (Quote in the selection toolbar, `appendTextContextMenuComponents` on a box around the
  `SelectionContainer`), `QuoteText` (joins `SelectionState.selectedTexts`; table cells are tagged by
  `QuoteText.cellAnnotator` in `ChatTable`, code by `LocusCodeCard`, whose label row is left out of selections),
  `LocalQuoteHandler` and `QuoteHandler` (`QuoteUi.kt`), `ComposerQuoteCards`, `QuoteCard`, `QuoteSheet` and
  `QuoteReplyMenuItem` (`QuoteCards.kt`), `SentQuotes` (user and queued bubbles), `LocusIcons.Quote`.

## Tests

`QuotedRepliesTest` (core/agent: the cap keeps start and end within 4,000 and never splits a surrogate pair; the block's
sentence and numbering; local and outside marked apart; forged markers in any spacing, case or fullwidth form; an exact
round trip, shortened count and origin included; an unknown origin is outside; both compositions; a quotes message isn't
an agent note; the summary request and the kept user messages), `TaintQuotesTest` (outside, local with and without
`skipLocal`, none; the same chat's taint unchanged; a quoted host and file name nothing, a comment's host does),
`QuoteDraftsTest` (core/data: a fresh instance on the same folder, temporary, a damaged file, the draft key),
`MessageQueueQuotesTest` (round trip through a restart, an old queue without the field), `QuoteSendTest` (send, quotes
alone, queued, edit, compare), `AgentTitleQuotesTest`, `ChatQuotesTest` (feature/chat: send and its words, Send right
after Quote, the limit, a held comparison dismissed, a question's answer, voice, a normal chat left at once, a temporary
chat, move and Undo of quotes alone with an edited comment, rewind, edit, fork), `ExternalQuotesTest` (Markdown to the
agent, `@` files only from the user's words, kept on disk, voice, switching agents), `QuoteUiTest` (the toolbar's Quote,
found through the real toolbar provider, passes the selection and clears it; none without a quoting screen; TalkBack's
Quote reply after Copy; the limit and shortening said; a rendered reply's paragraphs, list, table, code and maths; the
joining rules), and the `quote-*` screenshots (composer with one quote and with several, the cards, the sheet, a sent
message, a coding agent's chat; each light, dark and at 200% font).

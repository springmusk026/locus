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
- **Edit** of a sent message keeps the quotes it was sent with. **Rewind** to it puts them back above the box.
- An answer to the agent's open question leaves the quotes waiting, as it leaves attachments.

### Not offered

Imported archives and helpers' transcripts (nothing can be sent there), and text in tool output and diffs.

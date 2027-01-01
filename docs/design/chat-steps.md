# A turn's work, and what moves

Chosen by the owner from pictures, 2026-12-30 (the joined look, [design system](design-system.md#look-c-parts)). In Locus's chats and the coding agents'.

## The work line

A turn with more than two calls folds to one line, as wide as its words: "Read 1 file, changed 3 files, ran 2 commands". A tap opens the steps as they always were, in a card under it. Shorter turns show their steps in full. Before, the card said "6 steps" with a tile per kind of tool. Each step's icon is a neutral `ShapedIcon`: orange, purple and teal tiles said nothing the icon doesn't, and colour here is a state.

- **What it counts** (`workOf`, `workLine` in `WorkLine.kt`): files read and files changed, each once however often; commands; web searches and pages; the browser. At most three kinds by name, what changed something first, and the rest as "3 other steps". Looking for files (list, find, search) isn't said beside what was read and changed. A step that was declined, failed or hasn't ended isn't said to be done; a command that ended with an error still ran. With nothing to name it's "3 steps". A coding agent's calls count by the kind it gives them (`externalWork`).
- **What stays in view while it's folded:** how many steps failed, the latest narration, and a kind of check whose last run didn't pass, with its first failing lines. A pass is told by the run's result ([task receipt](task-receipt.md)), its row is among the steps.
- **TalkBack:** one button that reads the line, the failures and whether something runs, with its state (folded or open).

## One working place

While an agent works, one thing in the chat moves: the live line at the end, in plain words with the run's time ("Running the tests · 1m 20s", `RunningLine`), or the reply being written.

- A command Locus knows as a check is named by what it checks. The time shows after ten seconds and counts from the run's start (`RunState.startedAt`, a coding agent's `ExternalPhase.Working.since`). TalkBack hears the words without the time.
- A connector that reports how far it is says so here ("Notion: 40% done, “Reading pages”", [slow calls](mcp-connectors.md#slow-calls-984)).
- Everything else that is under way has a still ring (`CurrentMark`): a step, a check, the checklist's current item, a helper. The machine's chip under the title and the terminal button's dot stand still too.
- **While the user is asked, nothing moves:** the card above the composer says it, or for a question, and for anything a coding agent asks, a still caution line ("Waiting for your answer").
- With "Remove animations" the line itself stands still (`WorkingStatusLine`).

Tests: `WorkLineTest`, `WorkSectionTest`, `StepsFailedChipTest`, `ChatScreenTextTest`, `RunResultUiTest`, `ExternalRowsTest`.

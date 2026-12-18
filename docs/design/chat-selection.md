# Selecting several chats

Status: built 2026-12-17 (market research 2026-12-17, item 9: bulk delete is a top-voted request in comparable apps, rikkahub #2298 and #1938, ChatterUI #664). Not yet tried on the phone. Code: `ChatSelection.kt` (the rules, pure), `ChatSelectionUi.kt` (the selection bar, the selected mark, the delete sheet), `ChatsExport.kt` (the export sheet), `ConversationsScreen.kt` (All chats and home's menu), `ConversationsViewModel.deleteAll`, `setPinned(ids)` and `exportChats` (feature/chat), `ChatNotices` (core/data/attention), `ExternalAgents.transcript`.

Select several chats in **All chats** and delete, pin or unpin, or export them at once. Locus's own chats and coding-agent chats work the same way.

## The platform pattern

- **Material's contextual app bar.** When items are selected, the top app bar turns into a contextual bar: the navigation icon becomes Close, the title becomes the selection's count, and the actions apply to the selection. Closing it brings the normal bar back ([Material: top app bars, contextual action bar](https://m2.material.io/components/app-bars-top#contextual-action-bar); Compose: [dynamic top app bar](https://developer.android.com/develop/ui/compose/components/app-bars-dynamic), whose sample shows the count and a Share action only while items are selected).
- **Long-press starts it, then taps toggle.** Android's selection pattern: a long press on an item selects it and starts selection mode; while in it, a tap adds or removes an item instead of opening it; Back or Done ends it ([Android design: Selection](https://stuff.mit.edu/afs/sipb/project/android/docs/design/patterns/selection.html), the archived Android design guide; the View era's `CHOICE_MODE_MULTIPLE_MODAL` does the same). The bar's actions change with the selection.
- **Gmail and Google Messages** work this way on Android. Their check replaces the avatar of a selected item, and "Select all" sits in the overflow menu. Gmail's star stars every selected mail unless all are starred already, which is what Pin does here.

## Where selection is offered

| List | Selection | Why |
|---|---|---|
| **All chats** (with search results and the project filter) | Yes: long-press | The full list, so a selection can reach every chat. Search and the project chips narrow what "Select all" takes. |
| **Home's Pinned and Recent** | Through the row's menu: **Select** opens All chats with that chat selected | Home shows at most 8 chats and keeps long-press for its menu. Home rows have no menu button, so long-press is the only way to rename, lock or delete there. |
| **A project's page** | No | Its rows have no actions at all today, only open. Its chats are one tap away in All chats under the project's chip. |
| **Agents screen, recent agent chats** | No | The same chats are listed in All chats with Locus's own chats. |

## Actions

- **Delete.** A sheet in the style of the existing single delete: "Delete 3 chats?", what goes and that workspace files stay. It shows the count only, never titles, so a locked chat's title can't show. If some selected chats are working (running, or waiting for an approval), the sheet says how many and that they're stopped first. If some are coding-agent chats, it says their agents' sessions are closed. Locus never deletes a running chat silently. Each chat is deleted as a single delete does it (#338): its run and helpers stopped (`AgentRunner.forget`, which waits up to five seconds for the run and then up to five for its background helpers, `SubagentEngine.stopChildrenAndWait`, so a helper stopped in a call stores that call's answer before the rows go; a scheduled or triggered run is cancelled and waited for the same way rather than left to its next step boundary; a write that still comes after the delete is dropped rather than failing the messages' foreign key, and the run or helper that made it stops there as cancelled (`TranscriptStore.gone`, `ChatDeleted`) before any of its calls runs or an approval is asked), browser state, draft and lock entry forgotten, an agent chat through `ExternalAgents.delete` (which stops its agent and clears its queued messages). The chats go at once, not one after another, because stopping a run may wait up to five seconds. Only chats on the list can be deleted: an id that isn't one is ignored. A chat whose delete fails (a database error) doesn't stop the others; it stays listed, and the message says how many couldn't be deleted. An agent chat's delete holds `ExternalAgents`' session lock, so opening that chat mid-delete (a notification's tap) can't start its agent again, and a pending "stop when idle" for it is cancelled.
  - Confirm rather than Undo: the existing delete confirms, and a deferred delete would leave a running chat working while it waits for the undo window to close.
- **Pin / Unpin.** Pin pins every selected chat unless all are pinned already, and then it unpins them.
- **Export.** One Markdown or PDF file per chat, the same file the chat's own Share makes (a coding agent's chat names its agent as the replier). The files can be shared together (`ACTION_SEND_MULTIPLE`) or saved into the workspace's `exports` folder. Names are made distinct within one export. Locked chats this session hasn't unlocked are left out, and the sheet says how many. The view model checks the lock again, whatever the screen asks for, and once more after the files are made, before they're shared or saved (Locus may have locked itself meanwhile), because an export is the chat's content in a file anyone can then read.
- **Select all** (under More) adds every chat shown now: all of them, or the search's matches, or one project's.
- **Not offered:**
  - Move to a project. A chat can only move before its first message, because its cached prompt and workspace paths are fixed at the start (docs/design/projects.md). Home and All chats list only chats with messages, so there would be nothing it could move.
  - Archive and Mark read. Locus chats have neither state.
  - Lock. Locking asks for the screen lock one chat at a time (app-lock.md).

## Behaviour

- **Taps** change the selection as it stands, so two quick taps both count.
- **Back** clears the selection first, then leaves All chats. The Close icon does the same as Back.
- **The selection follows the list.** A chat deleted elsewhere, filtered out by a chip, or no longer matching the search leaves the selection. That way an action never reaches a chat you can't see selected. While a search's results are loading, the selection stays as it is.
- **Rotation and process death:** the selection is saved with the screen's state (`rememberSaveable`, as a list of ids).
- **Locked chats** can be selected, deleted and pinned, just as a single delete or pin works on a locked chat. Their rows still read "Locked chat". Export leaves them out until the session is unlocked.
- **Notifications.** A deleted chat's approvals and questions leave the "needs you" list once its run or agent stops, and their notifications go with them. Its "finished" and "tap to continue" notifications aren't on that list, so `ChatNotices` cancels them. A single delete now does this too.
- **TalkBack.** Out of selection, each row's long-press action is labelled "Select", and the menu button stays. In selection, each row is a checkbox with "Selected" or "Not selected". The bar's title is a polite live region, so the count is announced as it changes. Every action has a label.
- **Large fonts and themes.** At a large font Pin and Export move under More, so the count keeps its room; Delete stays in sight. The bar uses `LocusTopBar` with icon buttons, the selected row uses the brand container colour and an accent check tile. Only design-system tokens, in dark and light.

- **One chat from its menu (#555)** goes through the same plan and delete as a selection (`deletePlan`, `onDeleteChats`): the sheet names the chat, says a running task is stopped first or an agent's session is closed, and the message afterwards says it was deleted or that it couldn't be. `DeleteChatSheetUiTest`.

## Tests

- `ChatSelectionTest`: toggling, keeping the selection to what's shown, Select all, the order of selected rows, Pin vs Unpin, the delete plan's counts, the export plan leaving locked chats out, distinct file names, and the saver's round trip.
- `BulkChatsTest` (real runner and agents over TestGraph): one delete stops a running chat, closes a coding agent's, takes a still-locked chat, and keeps the rest, with drafts, lock entries and notices cleared. Ids that aren't listed chats are ignored. Pin and unpin. Export takes each chat's words, gives an agent chat its agent's name, and never a locked chat's words until the session is unlocked.
- `HomeScreenshots`: All chats with a selection (bar, selected and unselected rows, a locked row) in every variant, the delete sheet, and the export sheet (at 200% font opened from More). The screenshot steps gained a long-press.

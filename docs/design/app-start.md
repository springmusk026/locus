# How and where Locus starts

Locus starts on home. Settings → Appearance → Start in the last chat (`AppearanceSettings.startInLastChat`, off by
default, #778) starts it in the chat that was open last instead, with home under it, so Back goes home.

## When

`startScreens` (app, `LastChat.kt`) makes the first back stack. It is only used for a new one: after a rotation, the lock
screen or a stopped process, the saved back stack comes back as it was.

| Locus is opened by | Starts on |
|---|---|
| Its icon, or Recents after it was closed | the last chat when the setting is on, else home |
| A share, selected text, a shortcut, a widget, the tile, the assist gesture, a chat's notification | home, then what it opens over it |
| A notification without a chat (Needs you, backups, Linux setup, Telegram) | home, where Needs you is |
| The restart after a restore | home |
| Any of these while setup isn't done | setup |

The icon is recognised by the launcher's own intent (`ACTION_MAIN`, `CATEGORY_LAUNCHER`; `AppIntents.fromIcon`). Locus's
notifications use the same launch intent, so one without a chat is marked (`OpenChatLink.markHome`). A new notification
without a chat needs that mark too. Something else opened while the lock screen is still in front wins over the icon.

## Which chat

- The chat nearest the top of the back stack, remembered as it opens, or as the setting is turned on.
- A coding agent's chat counts like any other. Temporary, helper and locked chats aren't remembered: the one before them stays.
- Checked again at the start. If the chat was deleted or locked since, Locus starts on home. It doesn't ask for a locked
  chat's unlock by itself.
- With Lock Locus on, the lock screen comes first as always; nothing of the chat is drawn before the unlock
  ([app-lock.md](app-lock.md)).

Only the chat's id is kept, in a preferences file of its own (`last_chat`), and only while the setting is on. The setting
is in backups; the id isn't.

## What the first screen waits for

Home shows its chats and the ask bar from the database and the settings alone. An open chat waits for its own messages
and the settings. Neither waits for the vault, or for the library (notes, skills, connectors, helpers), which needs it:

- `LibraryRepository.library` reads all of it, once for everyone who collects, and emits every read, so a reader can use
  it as the sign to read its own part again (About you). A screen that shows only a little of it
  (Home's counts, a chat's connectors, the setup checklist) takes `libraryAtOnce`, which starts with what was read last
  and follows. Only numbers and dots change when it arrives; no row moves.
- Until a chat knows its connectors, a link to one's address counts as unknown, so the link check asks more, not less.
- Recent files are read as soon as the chats are there, and stay when Home comes back (`recentFilesOn`).

Startup recovery reads in full only the chats that don't end on a finished reply, and each of those only when its end changed
([transcript-reads.md](transcript-reads.md)).

## What starts when

`AppStart` (app) starts everything that isn't tied to a screen, in this order:

1. **Before any file is opened**, in `attachBaseContext`: the process is closed to the Linux programs beside it, the
   crash recorder, then a confirmed restore ([backup.md](backup.md)). Nothing here may move later.
2. **On the main thread** (`onMain`): Lock Locus first ([app-lock.md](app-lock.md)). It has to see the app come to the
   foreground, and the first screen has to know whether it's locked. Then the workspace's lock in the Files app and
   the theme.
3. **At once, on a background thread, with or without a screen** (`PromptStarts`): shared copies, the restored
   database's confirmation, the seals' check, Telegram, the notifiers, staged deletes, the widget and reminders. A process Android starts for a notification's button, a scheduled task or a widget has them as soon as
   one with a screen.
4. **After the first screen has drawn** (`LaterStarts`), two seconds at most, or at once in a process started in the
   background: shortcuts, Linux services, the daily schedules, the memory index.
5. **Ten seconds in**: the sweeps, so a chat screen Android restores registers first.

One step that fails goes to Diagnostics, and those after it still start.

What is left on the main thread, in order, read from the code on 2027-01-01 (#557). Nothing here is measured: each
needs a start trace on a phone before it's moved.

| Step | What it does there | Could it wait? |
|---|---|---|
| `ProcIsolation`, `NoFollowFiles.opener` | One system call, one assignment | No: it has to come before any file is opened |
| `CrashRecorder.install` | Asks Android for Locus's version, sets the handler | The handler can't. The version could be asked for when a crash is written, though a crashing process may not get an answer |
| `LocusStartup.beforeProviders` | Checks whether a restore waits (a few file checks); swaps it in if so | No: providers, Room and DataStore open those files next |
| Hilt's graph, `HiltWorkerFactory` | Builds the component; singletons only as asked for | No |
| `AppLock.start` | Builds the settings, vault and integrity classes it needs, adds an observer, starts reading the settings | No: the first screen has to know whether Locus is locked |
| `WorkspaceDocumentsProvider.followLock` | Starts a coroutine | Yes, but it costs next to nothing |
| `StartTheme.start` | Opens a small preferences file (read on Android's thread) | No: the first frame is drawn with it |

The likely candidate is what `AppLock` pulls in (20 singletons, listed in `AppStartTest`), not the steps themselves. The
deadlock risk #557 names is about building those from two threads at once, so moving them needs its own change.

What keeps settings safe doesn't depend on this order. Every read of the settings, permissions and connectors checks
its seal itself (`SealedSettingsStore`, `AgentHome`), whoever reads first; `PolicyIntegrity.checkAtStart` finds and
reports a change early. The lock is different: its place, first and on the main thread, is what makes it hold.

Adding something: nothing goes into `onMain` that isn't needed for the first frame. `AppStartTest` lists every
singleton the main thread may build there and fails on one more. The activity's own view models are there from the first
frame too: what needs the agent is injected as `dagger.Lazy` (read aloud's staged deletes), and the same test checks it.

## The theme

The settings are read, and their seal checked, after the first frame is due. So the theme choice alone (light or dark,
pure black, Material You) is also kept in a small preferences file (`start_theme`, `StartTheme`) and drawn until the
settings are there. The copy isn't sealed: it is only drawn with, never written back, and never decides anything else. At the very
first start there is none, and Locus waits up to 150 ms for the settings, as before.

The start window itself is Android's and follows the phone's theme, not Locus's.
[`UiModeManager.setApplicationNightMode`](https://developer.android.com/reference/android/app/UiModeManager#setApplicationNightMode(int))
(Android 12) would change that, and isn't used. So a dark Locus on a light phone still goes from a light start window
to a dark first screen. The reason: its documentation (read 2026-12-28) says that setting it results in a
configuration change and potentially an activity lifecycle event, and it has no documented value for "follow the phone".

## The start window

The settings, the lock and the first screen are each read on their own, and the parts that don't depend on each other
are read together: the activity makes the setup gate's and the last chat's view models as it's created. With Lock Locus on,
which chat to start in is still decided at the unlock: it may have been deleted since.

Android's start window stays in front until the first screen has something to show, one second at most
(`FirstScreen`), so the empty steps in between aren't seen. This is Android's own way to
[keep the splash screen longer](https://developer.android.com/develop/ui/views/launch/splash-screen#suspend-drawing).
Home says when its chats are there and a chat when its messages are, a coding agent's too, with `ReportDrawnWhen`;
`UnifiedChatRoute` holds it while the chat is looked up. The lock screen and any
other screen count as soon as they are composed. The same report is Android's full-draw time
(`reportFullyDrawn`, "Fully drawn" in the log).

## Tests

app `AppStartTest` (what the main thread builds, that the rest starts while the main thread is busy, and what waits for the
first frame), `FirstScreenTest` (the start window's hold and limit, the theme's copy), feature:chat's `StartInChatTest`
(the gate while it looks the chat up, and a coding agent's chat until it's read) and `HomeStartTest`
(Home and a chat with a vault that doesn't open, one library read for Home, a read that fails), core:data `StartupRecoveryTest`. Only a
phone shows how long a start takes and how the start window hands over.

app `LastChatTest`: each way in, and deleted, locked, temporary and missing chats. Not covered by a test: the real
launcher's intent on a phone.

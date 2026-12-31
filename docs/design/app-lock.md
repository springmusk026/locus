# App lock and locked chats

Status: built 2026-11-21. Not yet tried on the phone. Code: `AppLock.kt` and `LockedNotifications.kt` (core/data, `lock`), `AppLock.kt` (core/model), `DeviceAuth.kt`, `LockScreen.kt` and `LockGates.kt` (core/ui), `AppLockSettings.kt` (feature/settings), `ChatLock.kt` (feature/chat), `MainActivity` and `AutomationActivity` (app).

Idea #1 of the [November feature research](../research/feature-opportunities-2026-11.md): ChatGPT shipped locked chats on 2026-10-20. Locus holds chats, files, a vault and SSH keys; someone handed an unlocked phone shouldn't be able to read them.

## What the user gets

- **Settings → About & privacy → Lock → Lock Locus.** Off by default. While it's on, Locus shows its lock screen (the app's mark, "Locus is locked" as large as a page's title, a wide **Unlock**, and on amber why the last try didn't open it) instead of anything else, and asks with Android's own prompt: a fingerprint or face (Class 3), or the phone's PIN, pattern or password. Locus keeps no PIN of its own.
- **Lock after**: Now, 1 min, 5 min or 15 min in the background (default Now). Shown only while the lock is on.
- **Lock this chat**: in a chat's long-press menu on home and All chats, and the ⋮ menu in the chat's top bar (until 2026-12-30 a padlock button). Works with or without Lock Locus. A locked chat asks for authentication when it's opened, and its name and text are hidden elsewhere.
- **No screen lock**: the switch is disabled with "Needs a screen lock on this phone", and a caution banner explains why with **Open security settings** (`Settings.ACTION_SECURITY_SETTINGS`). Coming back re-checks.

## Decisions

- **Android's own lock, no app PIN.** Nothing to store, forget or brute-force inside Locus, and it works the same way as the phone's lock screen. The cost: it needs a secure screen lock.
- **No screen lock means the lock is suspended, not a lock-out.** If the user removes the phone's screen lock (which itself needs the old PIN), there is nothing left to authenticate with. Locus then opens without asking and Settings says so in a caution banner ("This phone has no screen lock now…"). The alternative, refusing to open, would only lock the owner out: anyone holding a phone without a screen lock can add one.
- **One unlock per session.** Authenticating at the lock screen, or at a locked chat, opens Locus and every locked chat until the session ends. The session ends when Locus has been in the background for the **Lock after** time, and when the process ends (it's never saved). With Lock Locus off, Lock after still sets how long locked chats stay open.
- **Locking a chat from inside it doesn't close it.** The chat screen remembers the session it was let into (`AppLockStatus.sessionKey`: a per-process id and the session's number), so it stays open until the session ends.
- **Turning the lock off asks first**; turning it on doesn't (and counts as this session's unlock, so the user isn't locked out the moment they switch it on). Removing a chat's lock from home while its name is hidden asks first too.
- **Class 3 biometrics only.** `BIOMETRIC_STRONG | DEVICE_CREDENTIAL`, not `BIOMETRIC_WEAK`: a phone whose only biometric is Class 2 face unlock asks for the PIN instead, as the Keystore would.
- **Stored in the settings DataStore**, as `AppSettings.appLock` (`enabled`, `lockAfterMinutes`, `lockedChats`: a set of chat ids). No Room change. Minutes rather than an enum, so an old or hand-edited value can't fail to parse. Locus backups include the settings file, so a restore brings the lock and the locked chats back; Android backup and device transfer carry nothing (`data_extraction_rules.xml`). Not sealed like permissions: the lock guards against a person holding the phone, not code running as Locus, and a tampered file falling back to the default ("off") would be no safer. A deleted chat leaves the set.
- **The model and tools are unchanged.** No prompt, tool list or tool behaviour changes, so prompt caches are untouched. A locked chat still appears in a new chat's `<recent_chats>` like any other: what the model reads is the model's business, the lock is about what the screen shows.

## Platform calls (no androidx.biometric)

Only framework APIs; no new dependency, no AppCompat or FragmentActivity. `DeviceAuthPath.forSdk` (core/model) picks the path, `PlatformDeviceAuthenticator` (core/ui) makes the call:

| Android | API | Call |
|---|---|---|
| 11 and later | 30+ | `BiometricPrompt.Builder.setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)`. No negative button: with the credential allowed, setting one is an error, and the prompt offers "Use PIN" itself. |
| 10 | 29 | `setDeviceCredentialAllowed(true)` (added in 29, deprecated in 30). Same rule about the negative button. |
| 8 to 9 | 26–28 | `KeyguardManager.createConfirmDeviceCredentialIntent(title, description)`, started for a result through an `ActivityResultLauncher`; `RESULT_OK` means confirmed, null means no secure lock screen. API 28's BiometricPrompt has no credential fallback and requires a negative button, so Android 9 uses the intent too. |

`KeyguardManager.isDeviceSecure()` (API 23) decides whether the lock is available; the app re-reads it each time Locus comes to the foreground and when Settings resumes. `USE_BIOMETRIC` is declared (a normal permission; it reads no biometric data).

Outcomes the lock screen shows (`DeviceAuthPlatform.outcomeForError`): a cancel, a timeout or `BIOMETRIC_ERROR_CANCELED` say nothing (the Unlock button is the way back); `BIOMETRIC_ERROR_LOCKOUT` (5 failed attempts, 30 seconds) says to wait or use the PIN; `BIOMETRIC_ERROR_LOCKOUT_PERMANENT` says biometrics are off until the PIN is used; `BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL` re-checks the screen lock (and suspends the lock); anything else says "Couldn't check that it's you". A single unrecognised finger is the prompt's own business (`onAuthenticationFailed`).

The prompt opens by itself once each time the lock screen appears (per session, or per chat in a session) when the activity is resumed; never again after a cancel, a rotation or a trip away.

Sources (read 2026-11-21):
- [BiometricPrompt.Builder](https://developer.android.com/reference/android/hardware/biometrics/BiometricPrompt.Builder): `setAllowedAuthenticators` API 30, "making it an error to also call setNegativeButton"; `setDeviceCredentialAllowed` added in 29, deprecated in 30; `setNegativeButton` "required" in API 36 and earlier unless the credential is allowed.
- [BiometricPrompt](https://developer.android.com/reference/android/hardware/biometrics/BiometricPrompt): API 28; `authenticate(CancellationSignal, Executor, AuthenticationCallback)`; the error codes above, `LOCKOUT` "after 5 failed attempts, and lasts for 30 seconds"; requires `USE_BIOMETRIC`.
- [BiometricManager.Authenticators](https://developer.android.com/reference/android/hardware/biometrics/BiometricManager.Authenticators): API 30; `BIOMETRIC_STRONG` 0x0f (Class 3), `BIOMETRIC_WEAK` 0xff (a superset), `DEVICE_CREDENTIAL` 0x8000.
- [KeyguardManager](https://developer.android.com/reference/android/app/KeyguardManager): `createConfirmDeviceCredentialIntent` added in 21, deprecated in 29, "null if no password is required"; `isDeviceSecure` API 23, PIN, pattern or password, "as opposed to swipe or none".
- [Notification.Action.Builder.setAuthenticationRequired](https://developer.android.com/reference/android/app/Notification.Action.Builder#setAuthenticationRequired(boolean)): API 31, "If this is true and the device is locked when the action is invoked, the OS will show the keyguard and require successful authentication before invoking the intent."
- [Notification](https://developer.android.com/reference/android/app/Notification#VISIBILITY_PRIVATE): `VISIBILITY_PRIVATE` "conceal sensitive or private information on secure lockscreens"; `publicVersion` is shown "atop a secure keyguard". [Create a notification, lock screen visibility](https://developer.android.com/develop/ui/views/notifications/build-notification).
- [Activity.setRecentsScreenshotEnabled](https://developer.android.com/reference/android/app/Activity#setRecentsScreenshotEnabled(boolean)): API 33; affects only the Recents picture, unlike FLAG_SECURE.

## Every way in goes through the lock

The lock wraps `MainActivity`'s content (`AppLockGate`), so everything that opens it is covered: the launcher, Share to Locus (text, links, files, Direct Share targets), Ask in a new chat from the text-selection sheet, the assistant gesture, launcher shortcuts (New chat, Voice, Workspace), the quick settings tiles (Ask Locus, Talk to Locus), widget taps, notification taps (a chat, a task result, a reminder, Updates), and the browser sign-in return. The intent waits (the activity's replayed `SharedFlow`) and is handled after the unlock, so a share still lands in its chat.

The text-selection sheet (`ProcessTextActivity`, [everyday tools](everyday-tools.md)) is an activity of its own over the other app, and wraps its sheet in `AppLockGate` too: with the lock on, the lock screen comes first, and Back leaves without anything sent. Its Ask then opens MainActivity, which is behind the lock as above.

While locked, nothing behind the lock screen is composed. Its saved state (the back stack, scroll positions, drafts) is kept by a `SaveableStateHolder` and comes back on unlock; screen view models may be rebuilt.

Locked chats are gated at the chat route (`ChatLockGate`), so a chat opened from home, search, a notification, a shortcut, a share, a project or Analytics asks. Activity opened on one chat (from a task receipt) is gated the same way.

**Automation intents** (`AutomationActivity`): a request that needs the user (confirm, "turn automation on", always/never) shows the lock screen first, because the sheet changes settings; its back button declines. A request that runs without asking (the caller is allowed) shows nothing and keeps working while Locus is locked, and its result still goes back through the caller's PendingIntent. A START_CHAT that asks to open the chat opens `MainActivity`, which shows the lock.

The lock protects what Locus shows on the phone, not background work the user configured: runs keep going (AgentService is unaffected), scheduled tasks and triggers run, Telegram remote keeps answering in the bot chat the user set up, and automation that runs without a screen keeps running.

## The workspace in other apps

The workspace's documents provider (`WorkspaceDocumentsProvider`) shows it in the system Files app and in every app's file picker. It used to ignore the lock, so with Locus locked the Files app still listed, opened, edited and deleted attachments (a locked chat's too), helper reports, downloads and exports (#541). Now, whenever Locus would ask for the unlock if it came to the screen (`AppLockStatus.lockedAt`), the system's document UI gets no "Locus workspace" root, and listing, opening, creating, renaming and deleting fail with "Locus is locked. Open Locus and unlock it to see the workspace."

- **"Would ask" includes time away.** The session itself only locks when Locus comes back to the screen, so the provider asks the same rule with the current time: Locus in the background longer than **Lock after** counts as locked, as does a new process before the first unlock. With **Now**, the workspace is closed in the Files app as soon as Locus leaves the screen; a longer Lock after leaves it open for that long. A trip Locus expects back from (its own Save as and file pickers) keeps its grace, so those still show the workspace.
- **Only a grant on that very file gets through.** Every call is refused while locked except from Locus itself and from an app holding a grant on the document's own URI: Locus's own **Open with** and **Share** (the viewer reads after Locus has left the screen, so refusing it would break them with "Now"), and one file the user picked into another app while Locus was unlocked. The system's document UI (`MANAGE_DOCUMENTS`, the provider's own permission) is refused whatever it holds, and an app that was given the whole workspace as a folder ("use this folder", a tree grant) has no grant on each document's own URI, so it gets nothing either. `getType`, which needs no permission at all, says nothing while locked.
- When the lock or Locus's place on screen changes, the provider notifies its roots and the workspace's top folder (`followLock`, started in `AppStart`), so a Files window left open on the workspace reloads and loses it.

## Recents and screenshots

While the lock screen shows, the window is secure (`SecretContent()`, the [secrets on screen](design-system.md#secrets-on-screen) mechanism): no screenshots, nothing in Recents.

The Recents picture is taken as Locus leaves the screen, before the lock engages, so with Lock Locus on:
- Android 13+: `setRecentsScreenshotEnabled(false)`. Recents shows the window background; the user's own screenshots still work.
- Android 8 to 12: no such call, so the whole window is FLAG_SECURE while the lock is on (screenshots inside Locus are blocked too). Turning the lock off restores them.

A trip out that Locus starts itself and expects back from (its own credential prompt, the photo, contact and file pickers, a permission prompt) doesn't lock it with "Now", if it's back within 2 minutes (`LockAfter.EXPECTED_RETURN_GRACE_MS`). Other trips (a browser sign-in, opening a file in another app, a share sheet) count as leaving.

## Notifications

`LockedNotifications` holds the rules, used by AgentService (status, approval and question notifications), TaskWorker (task results) and reminders:

- **With Lock Locus on**, each notification is `VISIBILITY_PRIVATE` with a public version that says only "Locus" and "Unlock your phone to see details". On a secure lock screen that is all that shows. The shade on an unlocked phone shows the full text: Locus's own lock covers its screens, not the phone's shade.
- **With Lock Locus on**, every action that is offered (Deny, Stop, Locus's own question answers and Reply) has `setAuthenticationRequired(true)` on Android 12+, so the keyguard comes first on a locked phone. Allow, Continue and a coding agent's answers aren't offered at all with the lock on (`LockedNotifications.actionOffered`): they would also need Locus's own session open, which with "Lock after: Now" it never is while Locus is away, so every press would be refused. The tap opens Locus, which shows its lock, and the card answers it. Below Android 12 `setAuthenticationRequired` does nothing, so with the lock on every action is left off.
- **Allow and Continue, lock on or off,** have `setAuthenticationRequired(true)`, and are offered only on Android 12+ (`LockedNotifications.actionOffered`). Below Android 12 nothing can make the system ask for the unlock first ([`NotificationCompat.Action.Builder.setAuthenticationRequired`](https://developer.android.com/reference/androidx/core/app/NotificationCompat.Action.Builder#setAuthenticationRequired(boolean)): "From API 31"), so anyone holding a locked phone could approve from the lock screen. There the approval keeps Deny, a budget pause keeps Stop, questions keep their answers (they aren't permissions), and the tap opens Locus to allow or continue.
- **Checked again when the answer arrives** (#686). `setAuthenticationRequired` is applied by the system only when the user taps the button. A notification action can be sent without the user's tap (by an app with notification access, or from a device the notifications are bridged to, such as a watch), also while the phone is locked, and an action posted earlier (before Lock Locus was turned on, or before the chat was locked) can still be sent, so the receivers check the ones that need the unlock again (`NotificationAnswerGate`, from `AskButton.needsUnlock`). Allow, Continue, and a coding agent's Allow, choices and Reply act only when `KeyguardManager.isDeviceLocked` is false, the request's chat isn't a locked chat (`AppLockSettings.lockedChats`; for Locus's approvals the chat comes from the approval key, `ApprovalKeys`, or for a bare call id from the waiting item, and a request with no known chat counts as locked), and, with Lock Locus on, its session would be open if Locus came to the screen now (`AppLockStatus.lockedAt`, so a session past "Lock after" counts as locked). Lock settings not read yet count as locked. The system may send the action just as the keyguard goes, while `isDeviceLocked` still reads true, so when that is the only reason the receiver keeps the broadcast (`goAsync`) and checks again every 250 ms for about 1.5 s before refusing (`gateNotificationAnswer`, `ReceiverAnswerCheck`). A refused press answers nothing, the request keeps waiting, and its notification is posted again with "Open Locus to answer" (`AttentionNotifier.remind`): the first refusal for a request alerts, later ones repost it quietly. Its tap opens the chat through `OpenChatLink`, so MainActivity's lock and the chat's own lock come first, and the card answers it there; a receiver can't open an activity from the background itself. Deny, Stop, a coding agent's Reject (only a reject-once option counts as one) and Locus's own question answers go through in every state. `NotificationAnswerGateTest`, `AttentionPosterTest`.
- **Reply on a finished message** (#975) follows a coding agent's answers: Android 12+ only, behind the unlock, checked again when it arrives, not for a locked chat nor with Lock Locus on ([needs you](needs-you.md#finished)). The notice names the chat only when the chat isn't locked and Lock Locus is off, and locking a chat takes its notice down.
- **Locking a chat also takes down its tasks' result notices** (`TaskRepository.hideResults`): each names the chat its words come from, so this also works when a newer run is the task's latest or the task was deleted; the result stays unread in Needs you, as "Locked chat". `TaskWorker` reads the lock when it posts a result, not before the run, so a chat locked while its run goes on gets the locked text too, also when the run is stopped.
- **Reply can't be pointed at another question** (#371). Every action's PendingIntent is immutable except the question's Reply, which must be mutable so the system can add the typed text (RemoteInput). Anyone holding that PendingIntent (an app with notification access) can add extras when it sends it. `Intent.fillIn` never replaces an extra the intent already has (the original's extras are put over the sender's) and never replaces the data without `FILL_IN_DATA`, which Locus doesn't grant, but the receiver also read an `option` extra the Reply intent didn't set, so a sender could turn a Reply into an option button of the same question. Now `QuestionReceiver` reads which question, and which option, only from the intent's data (`locus-notification://question/<call>/<i>` or `…/reply/<call>`, `QuestionIntents`); from the delivered intent it takes only the RemoteInput text, and only for Reply. The answer still goes only to an open question with that call id. `QuestionIntentsTest`.
- **Needs you's** one notification counts a locked chat's proposals but never describes them, and is written again when a chat is locked or unlocked; it has no actions ([needs you](needs-you.md)).
- **A locked chat's** approval, question, budget pause or scheduled result is never described, lock on or off: the notification says "A locked chat is waiting for you. Open Locus to see it." and offers no actions. A reminder set in a locked chat says "Reminder from a locked chat". Until the lock's settings have been read in a fresh process, a reminder from any chat errs on the side of saying less. So does the run's status notification and its Live Update (`AgentService`, through `AskLock`): every chat counts as locked and the lock as on, so no chat's step, plan or request is named early (#709).
- The status widget never names chats (counts and fixed phrases only). The **Needs you widget** names an item's chat or task (cleaned and scrubbed), but never a locked chat's, unlocked session or not ("Locked chat" with its state), and with Lock Locus on shows only the count; every tap opens Locus behind its lock ([needs you](needs-you.md#the-widget)). With Lock Locus on it also leaves out the latest task's answer (a model's words) and every task title (the user's own words), keeping only that a task ran, how it ended and when, and the next run's time ([the widget](android-bridge.md#the-widget)). The usage widget shows only amounts and token counts, the same with the lock on or off ([usage widget](android-bridge.md#the-usage-widget)).
- The "questions waiting" banner inside Locus counts a locked chat but never names it, even once the session is unlocked ([approvals waiting](approvals-waiting.md)).
- **Launcher and Direct Share shortcuts**: a locked chat is never one, and with Lock Locus on there are no chat shortcuts at all (the launcher's long-press menu and the share sheet would show chat names to anyone). The static ones (New chat, Voice, Workspace) stay; they open Locus, which asks. A chat the user put on the home screen stays there, labelled "Locus chat" while it's locked or Lock Locus is on (renamed within a second of the change), and disabled once the chat is deleted ([android-bridge.md](android-bridge.md#chats-on-the-home-screen)).

## Inside Locus

A locked chat this session hasn't unlocked:
- **Needs you** on home: a locked chat's approval, question, proposal or result keeps its place as "Locked chat" with a padlock and its state, nothing else; the tap opens the chat, which asks ([needs you](needs-you.md)).
- **Home, All chats, Recent chats, the active-chat card, projects**: keeps its place and state (working, waiting), shown as "Locked chat" with a padlock instead of its model's logo. The view model blanks the title, so nothing can show it by mistake. Rename is hidden; Delete says "Locked chat".
- **Agents**: a coding agent's chat and its session in the agent's earlier sessions show as "Locked chat" (`AgentsViewModel`, `withoutLockedTitles`).
- **Search**: left out entirely, even a match on its name, so a search can't reveal that a locked chat contains a word.
- **Activity**: its steps (and its helpers') are left out of the list and of the counts over it, and a view of that chat falls back to everything while it's locked (`hiddenChats`). **Analytics**: listed as "Locked chat".
- Once the session is unlocked it shows normally, still with the padlock.

## Backups

A backup holds every chat, locked ones included. While any chat is locked, these ask for the same unlock as opening a locked chat, whether or not Lock Locus is on:
- **Back up now**, and again at "Choose where to save" if the session has ended meanwhile, so before a file exists.
- **Automatic backups**: switching them on, changing or entering their password, changing their folder, and their own Back up now.

The rules are the locked chats' own (`AppLockStatus.lockedChatsNeedAuth`): one unlock covers the session, and a phone without a screen lock doesn't ask. Backing out changes nothing and leaves no file. When the unlock fails or is locked out, the reason shows under the row it was asked from. The code is `BackupUnlock` (feature/settings) over `rememberUnlock`.

Automatic backups that are already set up go on while Locus is locked, as scheduled tasks do. Turning them off, how often they run and how many are kept don't ask, and neither does restoring.

## Not covered

- What the agent itself can read: a run in another chat can still look up recent chats or memory as before (point 5 above: no tool changes).
- Telegram remote messages, set up by the user to go to their own bot chat.
- Scheduled tasks' own titles and their latest result in Tasks belong to the task, not to a chat (the home-screen widget hides both while the lock is on); a task's run chat can be locked, and then its result notification is hidden, and Home doesn't show it as the last result (since 2026-12-30).
- The shade on an unlocked phone (see Notifications), and Telegram approvals.
- Files already handed to another app one by one (Open with, Share, a file picked into it earlier): that app keeps its grant for those files and can still open them while Locus is locked ([the workspace in other apps](#the-workspace-in-other-apps)).
- A Files window that already listed the workspace keeps showing those names until it reloads when "Lock after" runs out in the background (nothing tells it then); opening one is refused. When Locus leaves or comes back, or the lock changes, it is told to reload.
- Locked chats without Lock Locus: the workspace isn't gated per chat, and a locked chat's attachments are workspace files like any other.

## Tests

- `AppLockTest` (core/model): Lock after timing (now, 1, 5, 15 min, a clock going backwards, an expected trip), what's locked and redacted, settings round trip, the authenticator path per API level.
- `WorkspaceLockGateTest` (core/data) and `AppLockTest` (core/model, `lockedAt`): the workspace in the Files app closing once Locus would ask, while it's away past Lock after, in a new process, and staying open to an app holding a grant.
- `AppLockTest` (core/data): saving through the settings store, a new process starting locked, background past the limit locking, an expected trip, no screen lock suspending and setting one re-enabling; notification action rules, the status notification's locked-chat redaction, shortcuts, the widget. `NeedsYouWidgetTest` (core/data): the Needs you widget's locked chats and Lock Locus on.
- `DeviceAuthTest` (core/ui): the authenticators constant and the error mapping. `LockScreenScreenshots`: app, prompting, lockout, permanent lockout, failure, cancelled, locked chat.
- `LockedChatsListTest` (feature/chat): redaction in the list, search leaving locked chats out, no screen lock, delete. `HomeScreenshots`: locked rows on home and in All chats (a row's menu is a popup the screenshot steps can't settle, so the Lock and Unlock items aren't drawn).
- `ChatLockViewModelTest` (feature/chat), `TaskWorkerNotificationTest` and `TaskRepositoryTest` (core/data): a locked chat's notices, a chat locked during its run, the result left unread.
- `BackupUnlockRouteTest` (feature/settings): the unlock before a backup and before switching on automatic ones, backing out, no locked chat, no screen lock.
- `LockedActivityTest` (feature/activity), `AppLockSettingsTest` (feature/settings: the switch disabled without a screen lock) and `SettingsScreenshots` (the Lock section off, on, without a screen lock, suspended, locked out).

On the phone, still to check: the Files app losing "Locus workspace" when Locus locks (and Open with still working with "Now"); the prompt on Android 10, 11+ and 8–9; Recents on 13+ and below; notification actions on a locked phone; a share and a notification tap while locked; the photo picker with "Now".

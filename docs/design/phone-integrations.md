# Phone integrations: calendar writes, reminders, contacts, Save as, clipboard

Status: unreleased, *not yet tried on the phone*. Builds on the read-only integrations in [android-bridge.md](android-bridge.md#phone-integrations-as-tools). Research: the November integrations research, items 1 (calendar write), 5 (reminders) and 8 (contacts, save, clipboard).

Code:
- Calendar: `core/data/.../device/CalendarWriteTools.kt` (tools, parsing, the one-calendar rule), `AndroidCalendar.kt` (CalendarContract), `AndroidPhone.calendarWriteAccess` and `PhoneRequest.Permissions` (the rationale and Android's prompt), `PhoneRequestHost` in `app/.../MainActivity.kt`.
- Reminders: `core/data/.../device/Reminders.kt` (store, tools), `AndroidReminders.kt` (AlarmManager, the notification, `ReminderReceiver`), `RemindersUi.kt` in feature/tasks.
- Timers and alarms: `core/data/.../device/ClockTools.kt` (tools, bounds, results), `PhoneIntents.clock` and `openClock`, `IntentLauncher.ask`; `ClockTools` in core/model (names); `ClockStepUi.kt` and `voice/VoiceClock.kt` in feature/chat.
- Music and navigation: `core/data/.../device/PlayAndNavigateTools.kt`, `PhoneIntents.playMedia` and `map`, `IntentLauncher.ask`; `MusicWords` in core/model.
- Hand-offs: `core/data/.../device/PhoneHandoffTools.kt`, `PhoneIntents.kt`.
- Settings → Phone and automation (one page since 2026-12-30): `feature/settings/.../PhoneSettings.kt`. Its Text selection section turns Locus's entry in other apps' text-selection menu on or off ([everyday tools](everyday-tools.md)).
- Approval card fields: `Tool.preview` and `ApprovalPreview` (core/agent), `ApprovalPreviewRows` in `feature/chat/.../ChatScreen.kt`. "This calendar": `Tool.rememberScope`, `ApprovalMemory.matchScope`, `ApprovalScopeKind.CALENDAR`.

Tests: `CalendarWriteToolsTest`, `RemindersTest`, `PhoneHandoffToolsTest` (JVM, fakes), `PhoneAndroidTest` (Robolectric, in core/ui where Robolectric already is, since its BouncyCastle breaks core/data's in-process SSH tests: the intents, the clip flag, the provider's ContentValues through a stand-in provider, the alarms). Renders: `settings-phone*`, `tasks-reminders*`, `chat-approval-calendar-*`.

## Sources (read 2026-11-06)

- **Calendar provider.** [Calendar provider guide](https://developer.android.com/guide/topics/providers/calendar-provider): "You must include CALENDAR_ID and DTSTART", "You must include an EVENT_TIMEZONE", "For non-recurring events, you must include DTEND", "For recurring events, you must include a DURATION in addition to RRULE or RDATE"; "An application delete sets the *deleted* column to 1 … this deletion should be propagated to the server". [CalendarContract.Events](https://developer.android.com/reference/android/provider/CalendarContract.Events): "If allDay is set to 1 eventTimezone must be "UTC" and the time must correspond to a midnight boundary"; "Updating an event must respect the same rules as inserting"; `CONTENT_EXCEPTION_URI` "Insertions require an appended event ID". [CalendarContract.Calendars](https://developer.android.com/reference/android/provider/CalendarContract.Calendars): `CAL_ACCESS_CONTRIBUTOR` "Full access to modify the calendar, but not the access control settings"; `CALENDAR_ACCESS_LEVEL` is "writable only by a sync adapter". [Attendees](https://developer.android.com/reference/android/provider/CalendarContract.Attendees) and the guide's Reminders table (EVENT_ID, MINUTES, METHOD).
- **Permissions.** [Manifest.permission](https://developer.android.com/reference/android/Manifest.permission): READ_CALENDAR and WRITE_CALENDAR are both "Protection level: dangerous". [Android 8.0 changes](https://developer.android.com/about/versions/oreo/android-8.0-changes): "The app is granted only the permissions it has explicitly requested". [Requesting permissions](https://developer.android.com/training/permissions/requesting): "Your app must not rely on permissions being within or outside of a specific permission group"; when `shouldShowRequestPermissionRationale()` is true "show an educational UI"; "if the user taps Deny for a specific permission more than once … the user will no longer see the system permissions dialog".
- **Exact alarms.** [Android 14: exact alarms denied by default](https://developer.android.com/about/versions/14/changes/schedule-exact-alarms): SCHEDULE_EXACT_ALARM "is no longer being pre-granted to most newly installed apps targeting Android 13 and higher"; USE_EXACT_ALARM is for calendar and alarm-clock apps and "Apps will not be able to publish a version of their app with this permission in the manifest unless they qualify". [Schedule alarms](https://developer.android.com/develop/background-work/services/alarms): "windowLengthMillis parameter values under 600000 are typically clipped to 600000"; inexact `set()`/`setAndAllowWhileIdle()` alarms may come "within one hour"; "When the SCHEDULE_EXACT_ALARM permission is revoked for your app, your app stops, and all future exact alarms are canceled"; "By default, all alarms are canceled when a device shuts down" (RECEIVE_BOOT_COMPLETED to set them again). [AlarmManager](https://developer.android.com/reference/android/app/AlarmManager): alarms "will be cleared if it is turned off and rebooted"; ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED is sent on a grant, not on a revoke. [Play policy](https://support.google.com/googleplay/android-developer/answer/16558241) (Permissions and APIs that Access Sensitive Information): exact-alarm permission only where "core functionality supports the need", for alarm/timer and calendar apps.
- **WorkManager**, considered: "WorkManager tasks don't run" in Doze ([Doze](https://developer.android.com/training/monitoring-device-state/doze-standby)), though work does persist across reboots ([persistent work](https://developer.android.com/develop/background-work/background-tasks/persistent)).
- **Contacts.** [Modify contacts with intents](https://developer.android.com/training/contacts-provider/modify-data): "Your app doesn't need permission to write to the Contacts Provider, because it delegates modifications to the contacts app"; "Set the MIME type to ContactsContract.RawContacts.CONTENT_TYPE"; the user can cancel. Extras: [ContactsContract.Intents.Insert](https://developer.android.com/reference/android/provider/ContactsContract.Intents.Insert).
- **Save as.** [Documents and other files](https://developer.android.com/training/data-storage/shared/documents-files): "this mechanism doesn't require any system permissions"; "ACTION_CREATE_DOCUMENT cannot overwrite an existing file … the system appends a number in parentheses".
- **Clipboard.** [Copy and paste](https://developer.android.com/develop/ui/views/touch-and-input/copy-paste): mark sensitive content with `ClipDescription.EXTRA_IS_SENSITIVE` ("All apps must do this, regardless of the targeted API level"; the plain key `android.content.extra.IS_SENSITIVE` below API 33); "we strongly recommend removing toasts or snackbars shown after an in-app copy for Android 13 and higher".
- **Notifications.** [Create a notification](https://developer.android.com/develop/ui/views/notifications/build-notification): action buttons through a `PendingIntent` to a `BroadcastReceiver` (Snooze is the example); PendingIntents need a mutability flag on Android 12+; a receiver can't start an activity after a notification tap (Android 12 trampolines).

Couldn't verify in official docs: the recipe for editing or cancelling one occurrence through `CONTENT_EXCEPTION_URI` (which values it needs), whether inserting attendees makes every sync adapter send invitations (Google's and Exchange's do in practice; the card says "may"), and whether `HAS_ALARM` is set by the provider (Locus sets it).

## Calendar writes

| Tool | What it does | Capability | Default |
|---|---|---|---|
| `calendar_create(title, start, end?, duration_minutes?, all_day?, location?, notes?, recurrence?, guests?, reminder_minutes?)` | Adds an event to the allowed calendar | OUTWARD | Ask |
| `calendar_update(event_id, series?, title?, start?, end?, duration_minutes?, all_day?, location?, notes?, recurrence?, add_guests?)` | Changes the given fields | OUTWARD | Ask |
| `calendar_delete(event_id, series?)` | Deletes an event (the whole series for a repeating one) | OUTWARD | Ask, always confirmed |

- **One calendar.** Settings → Phone and automation lists the calendars Locus could write to (contributor access or more, visible, synced) and the user picks one; until then the first write uses the primary calendar and saves it as the choice. Events in any other calendar are read-only to Locus: update and delete refuse them by name. A picked calendar that has gone (account removed, made read-only) is reported, never silently replaced. An id belongs to one phone's calendar database, so the pick is the id with its name and account (`pickedFrom`): after a restore on another phone, the one calendar with that name and account is used and its id saved; with none or several, or after a rename, the user picks again. `calendar_read` now shows each event's id and "(repeats)".
- **Access.** READ_CALENDAR and WRITE_CALENDAR are asked for together (Android 8+ grants only what is asked, and the docs say not to rely on groups), only while Locus is on screen, after Locus's own sheet ("Let Locus change your calendar?", Continue / Not now). The sheet says that read events go to the chat's model provider. Reading alone (`calendar_read`) has its own sheet ("Let Locus read your calendar?") before the READ_CALENDAR prompt, for the same reason (Play's prominent disclosure, #661); both go through `PhoneRequests.permissions`, show only when the permission isn't granted yet, and are localized in `core/data` strings (`data_calendar_rationale_*`). Reading granted first doesn't skip the write sheet, which asks again for WRITE_CALENDAR. When Android won't show its prompt any more, a second sheet says so and opens App info. From the background the tool says Locus isn't on screen. The prompt comes from `precheck`, before the approval card, so the card can show the event being changed or deleted.
- **Times.** ISO local date-times in the phone's zone (`2026-11-10T15:30`), or with an offset or `Z`. The event stores the phone's zone; all-day events are UTC midnights with an exclusive end, as the provider requires. End must be after start; at most 14 days (31 for all-day); a start over a year ago or ten years ahead is refused as a likely mistake, with today's date in the message. An update that moves only the start keeps the event's length, whatever it is: a five-day all-day event stays five days, an event with no length keeps none, and a length the event already has isn't held to the limits for new ones.
- **Repeating events.** `recurrence` takes simple RRULEs: FREQ (daily to yearly), INTERVAL, COUNT or UNTIL, BYDAY, BYMONTHDAY, BYMONTH; anything else is refused rather than half-understood. A series is stored with RRULE and DURATION (never DTEND). Changing or deleting a repeating event needs `series: true` and applies to every occurrence; without it the tool refuses and says to change a single occurrence in the calendar app. Locus doesn't make single-occurrence exceptions, because the exception API's required values aren't documented (see above) and a wrong exception corrupts a series on the server. A one-off can't be turned into a series by update.
- **The approval card** lists the fields being written (calendar, title, when, repeats, where, notes, reminder, invites) or, for update, the event and each new value, and for delete the event itself. It shows exactly what a tainted run writes.
- **Approvals.**
  - Create and update without guests: Ask, with "Don't ask again for events in *Personal*" (this chat or always; a new `CALENDAR` scope, its value the calendar's id and name, so a different calendar is never covered).
  - **Guests** (create's `guests`, update's `add_guests`) are outward: the calendar's server emails invitations. The call always confirms (`mustConfirm`), names every guest in the card's reason and in a caution-toned "Invites" row, and is never remembered.
  - Delete always confirms and shows the event; never remembered.
- **Taint.** The three are OUTWARD, so a run that has read outside content asks for each one even when the user set the tool to Allow or remembered the calendar (taint makes a remembered approval not apply), and a read-only background run refuses them.

## Reminders

| Tool | What it does | Capability | Default |
|---|---|---|---|
| `remind_me(text, at? \| in_minutes?, repeat?, every?, on_days?, times?, until?)` | A Locus notification at a time, once or repeating | LOCAL | Allow |
| `reminders_list()` | Reminders to come, with ids and how they repeat | READ | Allow |
| `reminder_cancel(id, only_next?)` | Cancels one (an 8-character id prefix is enough); a repeating one with every time to come, or only its next time | LOCAL | Ask |

- **No model run.** Firing posts a notification (title: the text; line: "Reminder from Locus · 17:00", or "Late: it was due at 17:00" when the phone was off or asleep), with **Snooze 10 min** and **Done**. Swiping it away doesn't delete it: the notification has no delete intent, because Android sends one for removals the user didn't make (clearing a bundle, Clear all, a regroup), and Android 16+ bundles a reminder with Locus's other notifications. A reminder whose notification went away stays under Scheduled tasks as shown for a day. Tapping it opens the chat it was set in. Nothing else runs. The reminder never reaches a model again.
- **Timing: AlarmManager, not WorkManager.** WorkManager doesn't run during Doze, which would hold a reminder for hours. Locus uses `setExactAndAllowWhileIdle` when the user has granted "Alarms & reminders" (SCHEDULE_EXACT_ALARM, user-granted, denied by default on Android 14+), and otherwise `setWindow` with a 10-minute window, the fallback Android's own sample uses (shorter windows are clipped to 10 minutes anyway). Locus doesn't declare USE_EXACT_ALARM: it's for alarm-clock and calendar apps, and Play blocks it otherwise. This is the F-Droid- and Play-friendly choice: nothing restricted is declared, and exact timing is one switch in Settings → Phone and automation. Without it, the note under the reminders in Tasks links to that page (#901).
- **Storage: the settings store, no Room change.** `AppSettings.reminders` (and `AppSettings.phone` for the calendar choice), in the DataStore Locus already has. At most 100; reminders shown and not answered leave after a day.
- **Surviving reboot.** Android clears alarms on reboot, and when a revoked exact-alarm permission stops the app. `ReminderReceiver` (not exported) sets every alarm again on `BOOT_COMPLETED` (RECEIVE_BOOT_COMPLETED), `MY_PACKAGE_REPLACED`, `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`, `ACTION_TIMEZONE_CHANGED` and `ACTION_TIME_CHANGED`, and the app does the same at start. A reminder whose time passed while the phone was off fires at once, marked late. `BOOT_COMPLETED` arrives after the first unlock, and the settings store (credential-encrypted storage) can't be read before it, so a reminder due between a reboot and the first unlock shows at the unlock, marked late; doing better would need the reminders in device-protected storage, which isn't done.
- **Wall-clock reminders follow the phone's zone (#315).** A reminder set with `at` and no offset ("2026-11-10T09:00") keeps that local date and time in `Reminder.localAt`. When the time zone or the clock changes, `Reminders.rescheduleAll` puts it at that wall-clock time in the zone the phone is in now, so "9:00 tomorrow" set in Lisbon fires at 9:00 in New York. A reminder set in minutes, or with an offset or `Z`, is an instant and stays one. A snooze drops `localAt` (it is ten minutes from now). A reminder that is already past in the new zone fires at once, marked late. Stored in the settings store with a default, so older reminders load as before.
- **Intents.** Every reminder alarm and button intent carries the reminder's id in its data (`ReminderIntents.dataUri`), so two reminders whose hash request codes collide still get different PendingIntents (Android matches on action, data and component, not request code or extras; `FLAG_UPDATE_CURRENT` would otherwise let the newer reminder replace the older's). The agent notifications' buttons (Allow/Deny, Stop/Continue, a question's options and Reply) now do the same through `NotificationIntents`, and so do the open-chat intents of notifications that name a chat (Android 10+, with an intent identifier). A notification with no chat opens the same thing as every other one and shares request code 0 on purpose.
- **Button labels** (Snooze 10 min, Done) are string resources, translated like the rest.
- **Where they show.** Scheduled tasks lists reminders under what needs the user, failed or runs, above the tasks coming up ([The list](scheduled-runs.md#the-list)): each one to come with Cancel ("Today 17:00 · in 2 h", "snoozed"), and ones shown in the last day with Clear. With reminders but no tasks, the list replaces the empty state.
- **Notifications off.** remind_me's result says the reminder won't show and points to Settings → Phone and automation, which shows "Reminders won't show" with Turn on.

- **Undo (#555).** Cancelling a one-off reminder still to come from Scheduled tasks shows "Reminder cancelled: …" with Undo, which puts the same reminder back (id, text, time) with its alarm (`Reminders.restore`; a time that passed meanwhile fires at once). A repeating one still asks first, since every time to come goes; clearing one already shown needs neither. `TasksViewModelTest`.

## Repeating reminders

Status: built 2026-12-08. Roadmap: "Repeating reminders" under "From the coding and everyday-use research". Code: `core/model/ReminderRepeat.kt` (`ReminderRepeat`, `Recurrence`), `Reminders` (`fire`, `skipNext`, `setRepeat`, `stopSeries`), `AndroidReminders.kt` (Stop repeating), `feature/tasks/ReminderRepeatUi.kt` (`ReminderSheet`, `RepeatDraft`, `repeatSummary`). Tests: `RecurrenceTest` (core/model), `RepeatingRemindersTest` (core/data), `ReminderRepeatUiTest` and `TasksScreenshots.repeatingReminders` (feature/tasks).

- **What can repeat.** Daily, weekdays (Monday to Friday), weekly on chosen days, monthly, hourly, each every N (days up to 365, weeks up to 52, months up to 24, hours up to 24). Ends never, after N times in all (up to 1,000), or on a date (inclusive). Weekly days are ISO weekdays; with none given, the first reminder's weekday.
- **The arithmetic** (`Recurrence`, pure java.time). Every time is worked out from the first one's wall-clock date and time (`ReminderRepeat.start`), never from the previous time:
  - **Month ends.** `plusMonths` clamps, and counting from the start means a reminder on the 31st falls on 28 (or 29) February and is back on 31 March; "every 3 months from 30 November" is 28 February, then 30 May.
  - **Clock changes.** Days, weeks and months keep the wall-clock time: a daily 9:00 is 23 real hours after the day before across the spring change and 25 across the autumn one. A time the clocks skip (01:30 on a Lisbon spring-forward night) moves on by the gap that day only (02:30) and is 01:30 again the next; a time that happens twice takes the earlier. **Hours are real hours** from the first time's instant, so "every 2 hours" stays two hours apart across a change.
  - **Time zones.** The series keeps its next time's wall-clock (`localAt`), so the existing zone handling (#315, above) moves it to that time in the new zone; hourly series are instants and don't move.
  - **First time.** A rule whose days don't include the asked-for day starts on the next one that does ("weekdays" asked on a Saturday starts Monday).
- **One stored reminder per series.** The series is an upcoming `Reminder` with `repeat`; its alarm is set like any other (exact when "Alarms & reminders" is granted, else the 10-minute window: nothing about timing or permissions changed, and **no permission was added**). When it fires, a shown copy (new id, `seriesId` pointing back, no `repeat`) carries the notification, with its own Snooze and Done, and the series moves to its next time and sets its alarm. Snooze and Done act on that one time only; the series is untouched. The notification shows the next time under its line and adds **Stop repeating** (`ACTION_STOP`), which ends the series and clears this time; a snoozed time still offers it while the series goes on.
- **Missed times.** After the phone was off, the series' alarm fires at once (marked late, as before) and the series moves to the first time after now: times that went by are skipped, not shown in a pile, and they count towards "after N times". So a series always fires at most once per alarm.
- **One time vs the series.** Skip next time (Scheduled tasks, or `reminder_cancel` with `only_next: true`) moves the series one time on, or ends it when that was its last. Cancel or Delete removes the series (every time to come); the UI asks first for a series. Editing the repeat (`Reminders.setRepeat`) applies from the next time on: that time becomes the new first one and "after N" counts from it. A series can be made a one-off again, at its next time.
- **Scheduled tasks.** A series' row says how it repeats after when ("Mon, Nov 9, 9:00 AM · Every weekday · 19 more times"). Tapping a reminder still to come opens its sheet: Repeat (Once, Daily, Weekdays, Weekly, Monthly, Hourly), Every N with the unit, the days for weekly, Ends (Never, After a number of times, On a date with a date picker, `DateSheet` in the design system), the next three times, and Skip next time and Delete. Save stays off until the choice is valid; a box that isn't, or no day picked, says why in place. Rotation keeps the draft.
- **Storage.** The settings store, as before: `Reminder.repeat` and `Reminder.seriesId` are new fields with defaults, so reminders from before load unchanged and fire as before. No Room change.
- **The tools and the prompt cache.** remind_me's and reminder_cancel's descriptions are byte-identical; only their input schemas gained optional properties (`repeat`, `every`, `on_days`, `times`, `until`; `only_next`), so a call without them does what it always did, and the extra arguments without `repeat` are refused rather than ignored. Both are discovery-only (`DeviceIntegrations.ALL`): no chat declares them up front, the frozen system prompt and the core tool list are unchanged, a find_tools result already in a chat's history stays as it was (history is append-only; a later search returns the new schema), and with native tool search the deferred definitions sit outside the cached prefix (above). reminder_cancel keeps its "Cancel a reminder" approval line for `only_next`. Results and reminders_list are English for the model ("repeats every 2 weeks on Tue, Fri, until 2027-03-31").

## Hand-offs

| Tool | What it does | Capability | Default |
|---|---|---|---|
| `device_contact_add(name, phones?, emails?, company?, note?)` | Opens Contacts' new-contact screen filled in; the user saves there | OUTWARD | Allow |
| `device_save_file(path, name?)` | The system Save-as picker for a workspace file; the user picks folder and name | OUTWARD | Allow |
| `device_copy(text)` | Copies text to the clipboard, scrubbed and marked sensitive | OUTWARD | Allow |

- **Contacts:** ContactsContract.Intents.Insert (`ACTION_INSERT`, `RawContacts.CONTENT_TYPE`), up to three numbers and addresses, checked first. No contacts permission (this also avoids Play's contacts-permission change of 2027-01-27).
- **Save as:** `ACTION_CREATE_DOCUMENT` through `PhoneRequests` (on screen only), then the file is copied to the picked document. It never overwrites; the result names the file the provider created. Default Allow because the system picker is the confirmation (as `device_*` hand-offs are), and taint still asks in a tainted run.
- **Clipboard:** the text goes through `SecretScrubber` with the vault's values (as chat history and long outputs do), so vault secrets and credential-looking tokens become `[secret]`, and the result tells the agent when something was removed. The clip is always flagged sensitive (`EXTRA_IS_SENSITIVE` on 33+, the plain key before), so Android's copy preview and keyboards don't show it; Locus shows no toast of its own. It's OUTWARD because any app can paste it, so a tainted run asks (a copied link is a paste-jacking vector). There is no clipboard read tool: that would read other apps' data. While the saved keys can't be read, nothing is copied and the agent is told why.

## Timers and alarms

Status: unreleased (#840), *not yet tried on a phone*. Tests: `ClockToolsTest` (the approval rule through the real agent loop, bounds, results), `ProposalApprovalTest`, `PhoneAndroidTest` (the intents), `VoiceSessionTest`. Renders: `clock-step-*`.

`device_timer(seconds, label?)` and `device_alarm(hour, minute, label?, days?)` used to open the Clock app filled in, and the user started it there. Now Clock is asked to start without its own screen (`EXTRA_SKIP_UI = true`), so that question moves into Locus.

**What Android promises** (read 2026-12-24)
- [AlarmClock](https://developer.android.com/reference/android/provider/AlarmClock): EXTRA_SKIP_UI, "If true, the application is asked to bypass any intermediate UI." EXTRA_LENGTH "ranges from 1 to 86400 (24 hours)", EXTRA_HOUR 0 to 23, EXTRA_MINUTES 0 to 59. The page names no result. [Common intents](https://developer.android.com/guide/components/intents-common) words it more strongly ("the app must bypass any confirmation UI") and asks for the `SET_ALARM` permission, which Locus already declares. It is a normal permission, with no prompt ([Manifest.permission](https://developer.android.com/reference/android/Manifest.permission#SET_ALARM)).
- [Android's own open-source Clock](https://android.googlesource.com/platform/packages/apps/DeskClock/+/refs/heads/main/src/com/android/deskclock/HandleApiCalls.kt) starts the timer or sets the alarm from an activity with no display and opens a screen only without the flag. An alarm that doesn't repeat is deleted after it rang when the flag is set. Google's and Samsung's Clock are closed source: what they do is for the phone checklist.
- [Background starts](https://developer.android.com/guide/components/activities/background-starts): since Android 10 an app needs a visible window (or a listed exception) to start another app's activity; a foreground service isn't among the exceptions. So Locus asks Clock only while it is on screen, and says so otherwise. Android 8 and 9 have no such limit, but the rule is the same there. The page lists changes for Android 14 to 17 to pending intents, not to a start from a visible app.
- Starting an activity needs no `<queries>` entry ([package visibility](https://developer.android.com/training/package-visibility/automatic)).

**Who is asked**

| Where the call comes from | What happens | By which mechanism |
|---|---|---|
| The user's own chat | Runs at once | Default Allow |
| A chat that has read outside content (web, mail, connectors, command output, another app's request) | Asks | [Taint](taint.md): both tools are `OUTWARD` |
| A helper | Asks, whatever the tool's setting short of Deny | `mustConfirmText`, from `ToolCallContext.depth` |
| A scheduled or event-triggered run | Becomes a proposal in [Needs you](needs-you.md) | `Proposals.TOOLS` |
| A helper of such a run | Refused | Read-only, as every change there |

The user's own Ask or Deny for the tool applies everywhere. Locus can't check that a call in a plain chat is what the user meant; it is what the model made of their words, with nothing else read. A proposed timer runs from the approval, and a proposed alarm is for the next time the clock shows that hour.

What counts as outside content is taint's list, unchanged. A file read with `read_file`, one in a connected folder included, is on it only when Locus knows the file came from outside ([taint](taint.md#files-from-outside)).

**What Locus says.** "Asked Clock for a timer of 10 minutes.", never that it is set or will ring, and the result tells the model the same. The step in the chat shows the length or time, that Android doesn't tell Locus whether Clock set it, and **Open Clock** (`ACTION_SHOW_TIMERS`, `ACTION_SHOW_ALARMS`).

**When it doesn't go quietly.** A Clock that shows its screen anyway is finished there, as before, and voice mode goes on once Locus is back in front ([voice mode](voice-mode.md#exiting-and-pausing)). With no clock app the call fails and says nothing was set. Values out of range (0 seconds, 40 hours, 24:00, "funday") are refused with why, before anyone is asked; they used to be bent into range.

**Prompt cache.** The two descriptions and `days` change what's declared. Chats from before tool discovery declare every tool, so each of those misses its cache once after the update; discovery chats find these tools on demand and don't.

**Phone checklist** (a Pixel and a Samsung)
- [ ] In a new chat, "set a timer for ten minutes": it starts with no Clock screen and no tap. Open Clock shows it.
- [ ] The same in voice mode: the reply is spoken and it listens again without a tap.
- [ ] "Wake me at 7 on weekdays": the alarm is in Clock with those days.
- [ ] If Clock shows its own screen: finish or leave it, go back to Locus; voice mode goes on by itself.
- [ ] Ask Locus to read a web page, then for a timer: an approval card in Locus, and nothing starts before Allow.
- [ ] Set Timer to Ask, then to Deny, in Settings → Permissions: both are respected.
- [ ] A scheduled task that asks for a timer: a proposal in Needs you; Approve starts it.
- [ ] "Set a timer for 40 hours": refused in plain words.

## Music and navigation

Status: unreleased (#984), *not yet tried on a phone*. Tests: `PlayAndNavigateToolsTest` (the approval rule through the real agent loop, results), `PhoneAndroidTest` (the intents), `DeviceLaunchTest` (what is really started on Robolectric: no app, off screen, the map instead of navigation).

- `device_play_media(title?, artist?, album?, genre?, query?)` asks the phone's music app to play something; with nothing given, whatever the app picks.
- `device_directions(place, navigate?)` opens the map at a place, as before. With `navigate: true` it asks for turn-by-turn directions there, by car.

**What Android promises** (read 2026-12-28)
- [Common intents, "Play music based on a search query"](https://developer.android.com/guide/components/intents-common#PlaySearch): `INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH`; the receiving app "performs a search within its inventory to match existing content to the given query and starts playing that content". EXTRA_MEDIA_FOCUS is required and says which kind is meant; QUERY is required too, "an empty string" for any music. [MediaStore](https://developer.android.com/reference/android/provider/MediaStore#INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) says "automatically play content from the result when possible". No result comes back. Playlists have a kind too, but Android playlists are deprecated, so there is no argument for one.
- Turn-by-turn directions have no intent that belongs to no app: Common intents only has `geo:`, which shows a place. [Google Maps intents](https://developer.android.com/guide/components/google-maps-intents) has `google.navigation:q=…`, "directions are always given from the user's current location", `mode` "d for driving (default)". Locus sets no package, so another app that takes that address can answer. "All strings passed to the Google Maps Intents must be URI encoded": the place is encoded whole, so nothing in it can add a parameter.
- [Package visibility](https://developer.android.com/training/package-visibility/automatic): "You can start another app's activity using either an implicit or explicit intent regardless of whether that app is visible to your app." Asking beforehand (`resolveActivity`) would need `<queries>` entries, and [the use cases page](https://developer.android.com/training/package-visibility/use-cases) calls starting it and handling `ActivityNotFoundException` "the most straightforward approach". So the manifest didn't change.

**Who is asked.** The table under [Timers and alarms](#timers-and-alarms) holds for both: at once in the user's own chat, asked after outside content and for a helper, a proposal from a scheduled or triggered run, and only while Locus is on screen. A map without `navigate` starts nothing, so a helper's call for one still isn't asked about; from a scheduled run it is a proposal too, since the list goes by tool.

**What Locus says.** "Asked the music app to play …" and "Asked the maps app for turn-by-turn directions to …", never that it plays or navigates, and the model is told the same. When no app takes `google.navigation`, Locus opens the map there and says that nothing is navigating. With no music or maps app at all the call fails and says so. The card, the chat step and the music app get the same words (`MusicWords`): a `query` beside a named title, artist, album or genre is left out rather than asked for unseen.

**Voice mode.** The music or maps app comes in front, so voice mode pauses as for any app the user goes to, and waits for a tap afterwards; unlike with Clock, it doesn't listen again by itself (it would hear the music).

**Prompt cache.** `device_play_media` is found on demand only, so no chat's list grows. `device_directions` gained an argument: chats from before tool discovery declare it, so each misses its cache once after the update.

**Phone checklist**
- [ ] "Play Hey Jude by the Beatles" with one music app, and with two (Android asks which).
- [ ] "Play some music": the app picks.
- [ ] "Navigate to the main station" with Google Maps; then without it: the map opens in another app and the reply says that nothing is navigating.
- [ ] After Locus read a web page, ask for either: an approval card first.
- [ ] A scheduled task that asks for music: a proposal in Needs you; Approve in Locus starts it.

## Tool lists and the prompt cache

All thirteen phone integrations are in `DeviceIntegrations.ALL`, which is `ToolDiscovery.DISCOVERY_ONLY`:

- **Chats from before tool discovery** (declaring every tool) don't get them: their declared list, and so their cached prefix, is unchanged.
- **Discovery chats (v1 and v2)** get them as deferred tools, found with `find_tools` and run with `call_tool`. They join the existing "phone apps" group, so find_tools' description (part of the cached prefix) is byte-identical, and the core sets didn't change, so there is no v3. On OpenAI Responses they join the `device` namespace, whose description is unchanged.
- **What does change:** on Anthropic and OpenAI with native tool search, the deferred definitions sent with each request grow by these nine tools. Anthropic keeps deferred tools out of the system-prompt prefix ("The prefix is untouched, so prompt caching is preserved"), and OpenAI injects discovered tools at the end of the context, so neither breaks the cached prefix. `calendar_read`'s description is unchanged; only its output gained ids.
- The frozen system prompt is untouched.

## Permissions added

| Permission | Why | Kind |
|---|---|---|
| WRITE_CALENDAR | calendar_create / update / delete | runtime, asked on first use with a rationale |
| RECEIVE_BOOT_COMPLETED | set reminder alarms again after a reboot | normal |
| SCHEDULE_EXACT_ALARM | on-the-minute reminders, only if the user grants "Alarms & reminders" | special access, denied by default on 14+ |

No Play services, no new library, no network. The F-Droid metadata and the privacy text should mention calendar writes and reminders when this ships.

## Not done

- Editing or deleting a single occurrence of a repeating event (exceptions); the user does that in the calendar app.
- Cancelling, changing or listing timers and alarms: Android has intents for some of it, and none gives an answer.
- Naming the music app ("on Spotify"), playlists, pausing or skipping, and walking or cycling directions.
- Repeating reminders: yearly repeats, "the last day of the month" or "the second Tuesday" as rules, editing one time's text or hour (Skip next time and Snooze cover one time), and changing a reminder's time from the sheet.
- A "created from outside content" line on reminders set in a tainted run.
- Choosing a calendar per call: Locus writes to the one in Settings → Phone and automation.

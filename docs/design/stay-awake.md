# Staying awake during runs

Locus's pitch is long runs that keep going when the user puts the phone down. Two things decide whether
they do: whether the CPU stays awake with the screen off, and whether Android's battery optimisation lets
Locus work in the background.

Code: `core/data/.../agent/RunWakeLock.kt` (the lock and `runNeedsCpu`), its use in `AgentService`;
`core/data/.../agent/WakeLockBudget.kt` (the day's budget); `feature/settings/.../BatteryOptimisationRow.kt`
and `BatterySettings.kt` (the Settings row); `DiagnosticsSettings.kt` (the last 24 hours' total).

## The wake lock

`AgentService` is a `specialUse` foreground service: it keeps the process alive and the "Locus is working"
notification up. It does not keep the CPU from suspending once the screen is off. Android's guide puts it
as a question: if the device suspending while the foreground service runs with the screen off would hurt
the user experience, use a wake lock (developer.android.com/develop/background-work/background-tasks/awake).
A run cut off mid-step does, so:

- **Held from the foreground service**, as Android's best practices ask ("get and hold the wakelock in a
  foreground service", .../awake/wakelock/best-practices): the user sees the notification the whole time.
- **Only while a run needs the CPU** (`runNeedsCpu`): a chat's own turn runs and doesn't wait on the user,
  or more of a chat's helpers run than wait on the user (a helper's approval or question carries its
  origin; background helpers of a chat whose turn ended count too), or a coding agent's turn is running
  (Locus can't see inside it, so it always counts, even while the agent waits on its own permission
  question). Work that shows in no chat (a summary starting) counts too. When everything waits on the user
  (an approval, a question, a budget pause), the lock is let go: nothing happens until the user answers,
  and answering wakes the phone anyway.
- **Always with a timeout, and a cap.** It is a `PARTIAL_WAKE_LOCK`, not reference-counted, tagged
  `Locus:AgentRun` (fixed, as the naming advice asks). Each `acquire` arms a 10-minute timeout. Every
  4 minutes the need is worked out again from the runner's current state (not the flow's last value: the
  runner's active count isn't a flow, and the flow may go quiet), and the lock is re-armed, let go, or
  taken again accordingly. One stretch of need stops being re-armed once another arm would pass an hour,
  so a run that never says "done" can't keep the phone awake for hours. Android vitals counts partial wake
  locks held for two hours or more in a day as excessive, foreground service or not
  (developer.android.com/google/play/vitals/excessive-wakelock), and Play acts on it when more than 5 % of
  sessions cross that over 28 days. A run longer than an hour with the screen off may slow down after the
  cap, as it would without the lock; the stretch starts again the next time the run waits on the user and
  resumes.
- **Always released:** when the run stops needing it, in a `finally` when the service's scope is cancelled
  (the service stops when the last run ends: with `stopSelfResult` and the newest start id, so a run that started that moment keeps it, and only once background helpers, counted as `SubagentEngine.active`, and coding-agent turns, counted per chat in `ExternalRuns`, are done too; #534), and when the state flow fails. A process that dies takes its
  wake locks with it. A `release` that throws is swallowed so it can't crash the service.
- **Scheduled and event-triggered runs** run inside a WorkManager job, which holds its own wake lock for the
  whole job. They take a quiet slot, so they don't count in the runner's active count and don't start this
  lock; `TaskWorker` records each run's wall-clock time in the day's budget instead (below). Their chats
  (`RunState.scheduled`) and their helpers don't keep it held either (#748): while the user's chat waits on an
  approval, a scheduled run working at the same time lets the phone sleep as far as this lock goes.
  Coding-agent turns count through `ExternalRuns.active`.
- Heat and battery saver don't drop the lock: the user started the run and the notification is up. Heat is
  handled where it was (runs pause when hot, on-device decoding stops at critical heat;
  docs/design/battery-thermal.md).

## The daily budget

The hour cap limits one stretch, and the lock restarts after every wait for the user, so on its own it
doesn't limit the day. Android vitals "reports partial wake lock use as excessive when all of the partial
wake locks, added together, run for 2 or more hours in a 24-hour period. Android vitals tracks wake lock
duration only if the wake lock is held when the app is in the background or is running a foreground
service. Currently, Android vitals exempts wake locks created by audio, location, and JobScheduler
user-initiated APIs" (developer.android.com/google/play/vitals/excessive-wakelock). The behaviour is bad
when it happens in more than 5 % of sessions over 28 days. The metric is a core vital, with an effect on
Play visibility from 1 March 2026 (developer.android.com/blog/posts/raising-the-bar-on-battery-performance-excessive-partial-wake-locks-metric-is-now-out-of-beta).

`WakeLockBudget` is a rolling 24-hour ledger of the wake-lock time Locus records, kept in preferences
(`wake_lock_budget`) so a process that dies doesn't forget it. Entries count for 24 hours (see "A wrong wall
clock" below for how their age is told), and it keeps at most 1000. `DAILY_BUDGET_MS` is **90 minutes**: Play's line is 2 hours of all partial
wake locks summed, and 90 minutes for what Locus records leaves 30 minutes for job wake locks it doesn't
count (downloads, backups, update checks).

What counts, per Android's page on identifying wake locks
(developer.android.com/develop/background-work/background-tasks/awake/wakelock/identify-wls): WorkManager
workers "acquire wake locks while executing tasks in the background. The wake locks are attributed to the
app that created the workers". They show as `*job*/<package>/androidx.work.impl.background.systemjob.SystemJobService`
(Android 15 and lower) or `*job*r/#<trace_tag>#/...` (regular) and `*job*e/...` (expedited) on Android 16
QPR2+. Only user-initiated jobs (`*job*u/...`) are exempt. So:

- **`Locus:AgentRun`**: `RunWakeLock` arms only while the budget has time left, with a timeout of
  `min(10 minutes, remaining)`, so it can't run past the budget. The time it was actually held (measured on
  a monotonic clock from each arm to the next re-arm, release or end) is recorded. The one-hour cap per
  stretch stays.
- **`TaskWorker`**: every scheduled, event-triggered and "Run now" run records its wall-clock time in a
  `finally`, so failed and stopped runs count too.
- **`TriggerWorker`**: each check records its time.
- **A process that is killed** (low memory, force stop, a crash) never reaches that re-arm or `finally`; see
  "Pending stretches" below.
- Not counted (the headroom): downloads, backups, update checks, and anything else WorkManager runs.
- A run that the service holds a lock for while a `TaskWorker` job runs at the same time overlaps it in time;
  when the job is recorded the part that overlaps the last entry counts once (#748, below).

**When it is spent.** `RunWakeLock` stops arming; the run goes on in the foreground service without the lock,
exactly as after the one-hour cap, so it may slow down while the screen is off. A scheduled run's
WorkManager lock isn't Locus's to drop, so those runs always finish; they just leave less for the next
ones. While a run needs the CPU and the budget has none left:

- each running chat that has no notice of its own gets `RunNote.WakeBudgetSpent`: "Locus used today's
  screen-off time. This run keeps going but may slow down while the screen is off." (shown in the chat like
  any other run notice);
- the status notification adds "Screen-off time used up today" to its text (also in the Live Update's expanded text);
- a chat that starts running while the budget is spent gets the notice when it starts, and the notice is taken
  off (only that one) when the budget has time again;
- once the user closes it, it stays closed in that chat, in its next turns too, until the budget has time again
  (`AgentRunner.wakeNoticeClosed`). "Time again" is a full ten-minute arm (`RunWakeLock.onBudgetRoom`), not the
  `onBudgetSpent(false)` that also comes when a run waits for an approval or ends, nor the few minutes that trickle back
  as entries age. Other chats still say it once. It is kept in memory, so after a restart a run may say it once more.

Time frees up as entries pass 24 hours, a millisecond at a time for one that began before the window. Less than
`MIN_ARM_MS` (30 seconds) left counts as spent, so the lock isn't armed and recorded every few milliseconds;
it looks again every 4 minutes.

The ledger merges a stretch that starts within a minute of the last one's end, and doesn't end before its start,
into it (the gap isn't counted), so a run's re-arms are one entry; it keeps at most 1000 entries (trigger checks
every 15 minutes don't merge: 96 a day per task). Only the part of the new stretch outside the last entry is added
(#748): a job recorded while the run lock's stretch covers the same time counts once, a trigger check inside it adds
nothing, and a re-arm that starts where the last arm ended adds all of it. Only stretches on the same clock merge:
both wall-only, or both anchored on this boot with the wall clock reading the same at both, within 10 minutes
(below). A stretch a dead process left is put in its place by end and joined to the entries next to it, since it
may end before entries recorded since.

**A wrong wall clock (#746).** The wall clock can be wrong for a while: a phone that boots before network time, a
bad network time, a manual change. So each entry also keeps its end on `SystemClock.elapsedRealtime()` and the
boot count, stored as `end:duration:elapsedEnd:boot` (an entry without them, as stored before, reads as
wall-only, `end:duration`). On the same boot (both counts known and equal) an entry's age is the elapsed clock's,
which can't jump: it counts for 24 real hours and then goes, whatever the wall clock said or says. Its stored
wall-clock end stays the clock's reading when it was recorded; the current clock places it only to work out its
age, so a record under a wrong clock changes no entry recorded under a right one, and after a reboot each entry
falls back to the wall-clock end it was recorded with. An entry from an earlier boot, or one kept while the
boot count couldn't be read, has only the wall clock: time after now doesn't count (#710) and time more than 24
hours back doesn't, but a record doesn't delete it for that. It stays, whole, until it lies more than a week either
side of now (`STALE_MS`), so a record taken while the clock is a day behind or ahead deletes none of the day's
real use, and a clock that is put right counts it again. The cost: a wall-only stretch recorded while the clock was
ahead counts again for a while once real time reaches it.

**Pending stretches (#717).** Each stretch is also noted in the store when it begins (`begin`), under a second
key (`pending`) next to the ledger: an id, the start on the wall clock and on `SystemClock.elapsedRealtime()`, the
boot count (`Settings.Global.BOOT_COUNT`, empty when it can't be read) and two caps. A process that dies takes its
wake locks with it (the system drops them when the process goes, and JobScheduler drops a job's lock with the
job), so a stretch lasted until the death at most. The cap is the longest it can have lasted at all; the fallback
cap is the longest it is counted for when the time of death isn't known. For the run lock that is one note per
arm: the cap is the arm's timeout (`min(10 minutes, remaining)`), the fallback cap `min(timeout, REFRESH_MS +
SETTLE_SLACK_MS)`, 4 minutes 30 seconds, since a live process settles every arm within its refresh. A re-arm
records the old arm and notes a new one, and a note whose lock wasn't taken (`acquire` threw) is dropped with no
time. For `TaskWorker` and `TriggerWorker` it is one note per job, capped at `JOB_CAP_MS`, 10 minutes: "A
ListenableWorker is given a maximum of ten minutes to finish its execution" (developer.android.com/reference/kotlin/androidx/work/ListenableWorker),
and neither worker calls `setForeground` or is expedited. From Android 12 JobScheduler may let a job run past 10
minutes when the system isn't busy (developer.android.com/reference/android/app/job/JobScheduler), so a killed job
that ran longer is undercounted; both caps are 10 minutes. A normal end records the real duration and drops the
note in the same write.

The ledger is still loaded lazily, on first use and never when the budget is built. That first load in a process
finds only notes from a dead process, since `begin` loads first, before it writes this process's note. Each note
becomes a stretch through the same rules as any record (merging, the 24-hour window, at most 1000 entries), and
the notes are cleared in the same write. How long it lasted:

- when Android recorded the dead process's exit (`ActivityManager.getHistoricalProcessExitReasons`, Android 11 and
  later; each `ApplicationExitInfo` has the death's wall-clock time): from the start to the first death after it,
  on the same boot no more than the elapsed clock has run since, at most the cap;
- otherwise, on the same boot (both boot counts known and equal): the elapsed-clock time since the start, which a
  wall-clock change doesn't move, at most the fallback cap;
- otherwise (after a reboot, or with either boot count unknown): the elapsed clock started again, so the wall-clock
  time since the start bounds it, at most the fallback cap, and 0 if the wall clock is now behind the start.

On the same boot it ends as long before now as the elapsed clock says, whatever the wall clock did since the
start (put back, or corrected forward), and is anchored on this boot like any other entry; otherwise it ends at
its start plus that time.

A note that doesn't read is dropped.

**Diagnostics.** Settings → Diagnostics → Battery shows "Screen-off time, last 24 hours: 42 min of 90 min", the
ledger's total for the last 24 hours (worked out off the main thread when the page opens, and updated as time is
recorded). Reading the total never touches storage (#748): until the ledger is loaded it shows 0, which on a cold
start straight into Settings lasts only until that first read finishes.

`WAKE_LOCK` is a normal permission, declared in `core/data`'s manifest (WorkManager already merged it in).

## Battery optimisation: a row, never a prompt

In Doze, Android ignores the wake locks of apps that aren't exempt from battery optimisation, and cuts their
network (developer.android.com/training/monitoring-device-state/doze-standby, "Doze restrictions"). So the
user may want to exempt Locus. Locus never asks for it in-app:

- It does **not** declare `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` or fire
  `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. Android's page says "Google Play policies prohibit apps from
  requesting direct exemption from Power Management features (Doze and App Standby) in Android 6.0 and above
  unless the core function of the app is adversely affected", and its acceptable-use table is about
  messaging, safety, task automation and device companions. Locus is in Play closed testing; an automatic
  prompt is the kind of thing review flags.
- Settings → Battery & heat → **In the background → Battery optimisation** shows the state
  (`PowerManager.isIgnoringBatteryOptimizations`): an "Optimised" caution chip with what it means ("Android
  may pause a long run while the screen is off…"), or "Unrestricted" ("Long runs keep going with the screen
  off"), or no chip before it is read. It is read again every time the page comes back to the front, so a
  change made in Android's page shows at once.
- A tap opens Android's own list, `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` ("Most apps can
  invoke an intent that contains ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS"), or Locus's App info where a
  phone lacks that screen. The user decides there.
- A note under the row says what Locus does (keeps the processor awake while a run works, with its
  notification; lets go when the run ends or waits) and that it never changes the setting itself.

RikkaHub puts a similar entry in its notification settings; TermFold calls it "Run without battery limits".
Neither pattern needs the restricted permission.

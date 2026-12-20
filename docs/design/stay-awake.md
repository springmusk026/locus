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
  lock; `TaskWorker` records each run's wall-clock time in the day's budget instead (below).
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
(`wake_lock_budget`) so a process that dies doesn't forget it. Entries that ended more than 24 hours ago are
dropped, and it keeps at most 1000. `DAILY_BUDGET_MS` is **90 minutes**: Play's line is 2 hours of all partial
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
- Not counted (the headroom): downloads, backups, update checks, and anything else WorkManager runs.
- A run that the service holds a lock for while a `TaskWorker` job runs at the same time is counted twice.
  That errs towards stopping early.

**When it is spent.** `RunWakeLock` stops arming; the run goes on in the foreground service without the lock,
exactly as after the one-hour cap, so it may slow down while the screen is off. A scheduled run's
WorkManager lock isn't Locus's to drop, so those runs always finish; they just leave less for the next
ones. While a run needs the CPU and the budget has none left:

- each running chat that has no notice of its own gets `RunNote.WakeBudgetSpent`: "Locus used today's
  screen-off time. This run keeps going but may slow down while the screen is off." (shown in the chat like
  any other run notice);
- the status notification adds "Screen-off time used up today" to its text (also in the Live Update's expanded text);
- a chat that starts running while the budget is spent gets the notice when it starts, and the notice is taken
  off (only that one) when the budget has time again.

Time frees up as entries pass 24 hours, a millisecond at a time for one that began before the window. Less than
`MIN_ARM_MS` (30 seconds) left counts as spent, so the lock isn't armed and recorded every few milliseconds;
it looks again every 4 minutes.

The ledger merges a stretch that starts within a minute of the last one's end into it (the gap isn't counted),
so a run's re-arms are one entry; it keeps at most 1000 entries (trigger checks every 15 minutes don't merge:
96 a day per task).

**Diagnostics.** Settings → Diagnostics → Battery shows "Screen-off time, last 24 hours: 42 min of 90 min", the
ledger's total for the last 24 hours (read when the page opens and updated as time is recorded).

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

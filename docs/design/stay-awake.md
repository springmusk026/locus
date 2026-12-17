# Staying awake during runs

Locus's pitch is long runs that keep going when the user puts the phone down. Two things decide whether
they do: whether the CPU stays awake with the screen off, and whether Android's battery optimisation lets
Locus work in the background.

Code: `core/data/.../agent/RunWakeLock.kt` (the lock and `runNeedsCpu`), its use in `AgentService`;
`feature/settings/.../BatteryOptimisationRow.kt` and `BatterySettings.kt` (the Settings row).

## The wake lock

`AgentService` is a `specialUse` foreground service: it keeps the process alive and the "Locus is working"
notification up. It does not keep the CPU from suspending once the screen is off. Android's guide puts it
as a question: if the device suspending while the foreground service runs with the screen off would hurt
the user experience, use a wake lock (developer.android.com/develop/background-work/background-tasks/awake).
A run cut off mid-step does, so:

- **Held from the foreground service**, as Android's best practices ask ("get and hold the wakelock in a
  foreground service", .../awake/wakelock/best-practices): the user sees the notification the whole time.
- **Only while a run needs the CPU** (`runNeedsCpu`): one of Locus's own runs is working, a helper is working,
  or a coding agent's turn is running (Locus can't see inside it, so it always counts). Work that shows no
  running chat yet (a scheduled run starting) counts too. When every run is waiting on the user (an
  approval, a question, a budget pause) with no helper working, the lock is let go: nothing happens until the
  user answers, and answering wakes the phone anyway.
- **Always with a timeout.** It is a `PARTIAL_WAKE_LOCK`, not reference-counted, tagged `Locus:AgentRun`
  (fixed, as the naming advice asks). Each `acquire` arms a 10-minute timeout and it is re-armed every
  4 minutes while still needed, so a bug that never says "done" costs at most one timeout.
- **Always released:** when the run stops needing it, in a `finally` when the service's scope is cancelled
  (the service stops when the last run ends), and when the state flow fails. A process that dies takes its
  wake locks with it. A `release` that throws is swallowed so it can't crash the service.
- **Scheduled runs** run inside a WorkManager job, which holds its own wake lock for the job
  (the "Actions that keep the device awake" list); their runs also count above while the service is up.
  Coding-agent turns count through `ExternalRuns.active`.
- Heat and battery saver don't drop the lock: the user started the run and the notification is up. Heat is
  handled where it was (runs pause when hot, on-device decoding stops at critical heat;
  docs/design/battery-thermal.md).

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

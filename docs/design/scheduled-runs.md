# Scheduled runs and background starts

How a scheduled task runs under Android's background limits, what happens when Android stops it, and
what Locus does when Android won't let a chat continue in the background. Roadmap items: "A failed
scheduled run says it failed", "never send a prompt twice" and "Guard background
`startForegroundService`" (research: [product B1, B2](../research/product-platform-2026.md#b-background-work),
[audit #8, #10](../research/reliability-security-audit-2026-11.md)).

## The limits

Sources were checked on 2026-11-01, against WorkManager 2.12.0 (the version Locus uses).

- **Ten minutes per worker.** "A ListenableWorker is given a maximum of ten minutes to finish its
  execution and return a Result. After this time has expired, the worker will be signalled to stop"
  ([`ListenableWorker` javadoc](https://raw.githubusercontent.com/androidx/androidx/androidx-main/work/work-runtime/src/main/java/androidx/work/ListenableWorker.java),
  [reference](https://developer.android.com/reference/androidx/work/ListenableWorker)).
- **Quotas.** On Android 16, regular and expedited jobs get a runtime quota by standby bucket, and it
  now also applies to jobs started while the app was visible and to jobs running alongside a
  foreground service. Google suggests logging `WorkInfo.getStopReason()`
  ([Android 16 behaviour changes](https://developer.android.com/about/versions/16/behavior-changes-all)).
  On Android 14+, an app whose jobs time out too often can be moved to the restricted bucket
  ([optimise battery use](https://developer.android.com/develop/background-work/background-tasks/optimize-battery)).
- **Stop reasons.** `ListenableWorker.getStopReason()` (API 31+) returns the platform's
  `JobParameters.STOP_REASON_*` values: timeout, quota, connectivity lost, device state, background
  restriction and so on (WorkManager 2.12.0's `WorkInfo` constants).
- **Long-running workers.** `setForeground(ForegroundInfo(id, notification, type))` turns a worker
  into a foreground service that can run longer than ten minutes; apps targeting Android 14+ must give
  a foreground service type and declare it on WorkManager's `SystemForegroundService`
  ([long-running workers](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running)).
  But "calling `setForegroundAsync` will fail with an `IllegalStateException` when the process is
  subject to foreground service restrictions. Consider using `setExpedited`" (the javadoc above), and
  since Android 12 an app in the background can't start a foreground service except in listed cases:
  a notification tap, an exact alarm, battery optimisation turned off for the app, and a few others.
  Running a job isn't one of them
  ([background start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)).
  The same page now warns that long-running workers can use up the job quota on Android 16.
- **Expedited work** suits "short tasks that start immediately and complete within a few minutes", and
  has its own quota in the background ([define work](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work)).
  Periodic work can't be expedited: `PeriodicWorkRequest.Builder` throws "PeriodicWorkRequests cannot
  be expedited" ([`PeriodicWorkRequest.kt`](https://raw.githubusercontent.com/androidx/androidx/androidx-main/work/work-runtime/src/main/java/androidx/work/PeriodicWorkRequest.kt)).
- **Retries.** When a worker is stopped, WorkManager puts the same work back in the queue for the same
  period and runs it again later. A periodic worker that returns success or failure moves to the next
  period ([`WorkerWrapper.kt`](https://raw.githubusercontent.com/androidx/androidx/androidx-main/work/work-runtime/src/main/java/androidx/work/impl/WorkerWrapper.kt):
  `resetWorkerStatus`, `resetPeriodic`). A retry has the same work id.

## The choice: a regular worker with an 8-minute budget

Scheduled runs stay regular (not expedited, not foreground) periodic workers, and each run has a
wall-clock budget of **8 minutes**, on top of its step limit.

- **Not expedited:** periodic work can't be. Re-enqueueing a one-time expedited request from each
  period would add a second scheduling path for a few minutes of quota that runs out in the background
  anyway.
- **Not long-running:** a scheduled run starts in the background almost every time, where
  `setForeground` throws on Android 12+ unless the user turned off battery optimisation for Locus
  (Settings → Battery & heat → Battery optimisation shows the state and opens Android's page;
  docs/design/stay-awake.md). A
  foreground run would then be the exception, and on Android 16 it still counts against the job quota.
  Two kinds of run with different limits would be harder to explain than one predictable one.
- **8 minutes:** it leaves two minutes before WorkManager's ten to record the outcome, notify and
  return, so the run normally ends on Locus's terms. When it does, the run is recorded as stopped
  ("it took longer than 8 minutes, the limit for a scheduled run"), the chat keeps what it found, and
  the user is told.

### Step limit

Nobody watches a scheduled or event run, so it also stops after a number of steps (a step is one request to the
model with the tools it calls). Settings → Agent → Step limit of scheduled tasks: 20, 40 (default), 60 or 100
(`AppSettings.scheduledMaxSteps`, held to those choices by `ScheduledStepLimit`), for every task (#901). It's read as the
run starts, so a change applies to later runs. 100 is the most because 8 minutes leave under 5 seconds a step there; the
note under the setting says that the 8 minutes apply too. The Telegram chat under its default rules is read-only as a
scheduled run is, but isn't one: it keeps the default 40.

A task that needs longer is a normal chat: those run in `AgentService` (`specialUse`, no time limit).

## How a run ends

`TaskWorker` is the Android side; the run itself is `ScheduledRun`, so it can be tested. Every ending
is recorded on the task (`lastOutcome`: done, failed or stopped, plus the summary) and notified:

| Ending | Recorded as | Notified |
|---|---|---|
| An answer | Done, the answer | The task's title |
| An error (no provider, a refused request, an exception) | Failed: the error | "Title: failed" |
| Past the 8-minute budget | Stopped: took longer than 8 minutes | "Title: stopped" |
| Stopped by Android | Stopped by Android (network lost / background work quota used up / ...) | "Title: stopped" |
| The process died mid-run | Stopped: Locus was closed before the run finished (found by the retry); for an event's run, the event is marked stopped too, without "It runs again at its next time" (#564) | "Title: stopped" |
| The user turned the task off or deleted it | Stopped: the task was turned off | No |
| The user deleted the run's chat | Stopped at once (`AgentRunner.forget` cancels the run and waits up to 5 s; "its chat was deleted"), not at its next step boundary: none of its calls runs after that and no approval is asked | No |

A stop is recorded under `NonCancellable` in the cancelled worker, then the cancellation is rethrown.

**Turned off or deleted (#531).** `TaskRepository.setEnabled(false)` and `delete` cancel the schedule, the trigger
watch and every run outside the schedule (`TaskWork.cancel(id, runs = true)`): the Run now work (`task-<id>-now`) and all work
tagged `task-events-<id>`, waiting or running. Events whose run was waiting are marked "Task paused"
(`TriggerEventDao.cancelWaiting`), since a cancelled run never starts to say so itself. Android gives a worker's
stop reason only from Android 12; before it the reason is always unknown, so `ScheduledRun` also counts a run as
turned off when its task is gone, or off now but on when the run started. A Run now of a task that was already off
is then told apart only by Android's reason or the task being gone.

**After the result is recorded.** Once the outcome is written (under `NonCancellable`, with the event's row), a stop
while the notification or reach-me channels (ntfy, Telegram, …) are going out changes nothing recorded: only the
claim is released when the task was turned off or deleted. Stopped by Android, the marker stays: WorkManager runs
the work again, and that retry finds the prompt sent and the run recorded (`RunRecords` has its result by work id, see
[the steps below](#between-the-answer-and-workmanagers-record)), so it ends without sending anything. Before, ReachMe's `runCatching` swallowed the
cancellation and the next call landed in the stop handler, which recorded a finished run as "Stopped by Android".
However it ends, the chat's run state stops saying it's a scheduled run's (`RunState.scheduled`), so the
widget, waiting chats and the chat itself treat it as the user's chat again (#341).
Tasks puts the task on its red surface with "Failed 20 minutes ago" or "Stopped …" and the reason ([The list](#the-list)).

**Reach-me channels.** The result goes to them through `TaskRepository.deliver`: every channel at once, as before, and a channel that fails gets it again later from the outbox, with backoff, a digest when results bunch up and the task's quiet hours honoured; Tasks shows "Not delivered · Retry" meanwhile ([reach-me-channels.md, "Outbox"](reach-me-channels.md#outbox)).

### Following a run

- **The notification opens the run's chat.** `TaskWorker` wraps the app's own launcher intent
  (`getLaunchIntentForPackage`, so it is `dev.locus` or `dev.locus.debug` as built) with
  `OpenChatLink`'s chat id and token, the same way `AgentService`'s notifications do; `MainActivity`
  opens the chat only when the token matches. Each task has one notification and one PendingIntent
  (request code from the task id, `FLAG_IMMUTABLE | FLAG_UPDATE_CURRENT`): a newer run replaces the
  older notification and points it at the newer chat, and two tasks never share an intent
  (`TaskResultLink`).
- **Tasks opens it too.** The task keeps `lastConversationId`; an opened row has "Open last run", and a failed task has
  "Open the run" without opening it.
- **Run now shows where it is.** The row says "Queued" (Run now waits for a network connection) or
  "Running now" from the unique run-now work's state. When a Run now started from the screen ends, a
  message says it ran (with Open chat), didn't run because another run was going (the worker returns
  `ScheduledRun.Result` as output data, so a skipped run isn't reported as done), or didn't finish.
  Open chat opens the chat of the run that just ended: the worker's output also carries that run's
  `RunReport` (outcome, summary, no news, chat), since a quiet run after an unread result leaves the
  task row on the older run (#673). Without a report (a cancelled worker keeps no output), the row's
  chat is offered only when the row was written after Run now was tapped. Tasks waits for its own
  request's work, never the finished run before it that WorkManager still lists until the new one is
  enqueued, and a run Android stopped and retried reports what it recorded, not "already running".
  The retry reads that from `RunRecords` (the run's result by work id, written just before the row and
  kept after the task is released), so a quiet run stopped after recording isn't recorded again as
  stopped over an unread result. A tap while the run is already followed doesn't enqueue again.
  Another app's `RUN_TASK` is answered the same way ([android bridge](android-bridge.md)).
- **Editing.** Name, prompt, interval and conditions can be changed from the same sheet that creates a
  task. A scheduled workflow's plan is hidden from the prompt field and kept on save. An enabled task is
  rescheduled with `ExistingPeriodicWorkPolicy.UPDATE`. The intervals are `ScheduleIntervals`, shared with
  Library → Workflows.
- **Not yet:** a per-task run history. `task_runs` records tasks per chat, not per scheduled task, so
  listing a task's earlier runs needs a schema change; the notification and "Open last run" cover the
  latest one.

## Never sending a prompt twice

Each task has a run marker: the work id, the chat and the start time, written to the task's row just
before the prompt goes out and cleared when the worker returns. The marker is gone too early for a retry that comes after that, so the run
also keeps a record by work id (`RunRecords`, #853). A retry of the same occurrence (the worker's run attempt is 1 or
more) looks at that record first, and sends nothing if the run got as far as its prompt
([the steps](#between-the-answer-and-workmanagers-record)). Otherwise, when a worker starts:

- **No marker:** send the prompt.
- **The marker is its own work id:** this is WorkManager retrying a run whose prompt already went out
  (Android stopped it, or the process died). It doesn't send it again. If the stop wasn't recorded
  (the process died), it records and notifies it now; then it clears the marker and returns success,
  so a periodic task moves on to its next period.
- **Another work's marker, under 15 minutes old:** Run now and the schedule overlap; this one is
  skipped.
- **Another work's marker, older:** no worker lives that long, so the run that left it died. It is
  recorded as stopped if it wasn't, and this run goes ahead.

A stop keeps the marker on purpose: the retry must find it. Turning a task off clears it, since nothing
retries cancelled work. A failure after the chat is named but before the prompt goes out (recording the
event's run, reading the vault to scrub the event's text) fails the run, says so and clears the marker,
as any other failure does; before, it escaped with the marker held, and the task's next run was skipped
as busy until the marker went stale 15 minutes later.

### One run at a time: the claim

Reading the marker and then writing it left a window in which the schedule's worker and a Run now
worker could both find the task free and both send the prompt. The rules above are now only a first
look; what decides is a claim made in the database before anything else happens (`CLAIM_RUN` in
Daos.kt): one `UPDATE … WHERE runWorkId IS NULL OR <stale> OR <its own claim without a chat>`, run in a
transaction that also reads the row it replaced. Exactly one of two racing workers changes the row; the
other changes nothing and is skipped. The claim has no chat until the run creates one and names it,
just before the prompt goes out, so a claim without a chat means nothing was sent and the same work may
take it again. Naming the chat and releasing the claim are also `… WHERE runWorkId = <this work>`, so a
run never releases one it doesn't hold. Edits, pausing and recording a run's outcome update their own
columns instead of writing the whole row back, so none of them can overwrite a claim made meanwhile.

## Between the answer and WorkManager's record

The answer has been paid for when it arrives, but WorkManager only knows the run is done once it has written the
worker's result down. If the process dies in between, WorkManager runs the same work again. Before #853 that retry
could find no marker and send the prompt a second time, or leave a daily task without a next run.

**One prompt per occurrence.** A run keeps a small file by work id (`RunRecords`, no-backup storage): the chat, written
just before the prompt goes out, then how the run ended. It stays after the worker returns. A periodic request keeps its
id from one period to the next, so the id alone doesn't name an occurrence; WorkManager's run attempt does. It is 0 on
the first attempt of each period and 1 or more on every retry of the same one
([`WorkerWrapper.kt`](https://raw.githubusercontent.com/androidx/androidx/androidx-main/work/work-runtime/src/main/java/androidx/work/impl/WorkerWrapper.kt):
`trySetRunning` counts up, `resetPeriodic` sets it back). A first attempt therefore drops whatever is recorded under its
id, before anything else. A retry that finds a record sends nothing and reports it (`RunEnds.retried`). It writes to the
task's row only while the marker is still its own, under the lock a run claims the task with, so it never covers a newer run. Records go after 30 days, since a phone
that was off can retry days later.

The steps in order, and what a process death right after each one leaves. "Reports" means the retry returns what the run
recorded and sends nothing.

| # | Step | One-time (Run now) | Daily, weekly (a time of day) | Periodic | Event |
|---|---|---|---|---|---|
| 1 | The marker names the chat | The retry finds its own marker: records the run as stopped, notifies. Nothing is sent, though the prompt may not have gone out | As Run now, then the next run is enqueued | As Run now; the next period runs | As Run now; the event is marked stopped too. It doesn't come again |
| 2 | The run's record says "sent" | Same, also when a Run now took the stale marker over meanwhile: then nothing is written over the newer run | Same, then the next run | Same | Same |
| 3 | The prompt goes out, the answer arrives | Same: recorded as stopped. The answer is in the chat as far as it was saved | Same, then the next run | Same | Same |
| 4 | The record says how it ended | Reports; the row is written from the record; marker released | Same, then the next run | Same | Same, and the event gets its outcome |
| 5 | The task's row | Reports; marker released | Same, then the next run | Same | Same, and the event gets its outcome |
| 6 | The event's row | - | - | - | Reports; marker released |
| 7 | Sent to the reach-me channels | Reports. A death during the sending can lose the message; a channel that had failed is tried again from the outbox | Same, then the next run | Same | Same |
| 8 | The marker is released | Reports. **Before: sent again** | Reports, then the next run. **Before: sent again** | Reports. **Before: sent again** | Reports. **Before: sent again** |
| 9 | Old run chats are pruned, the notification and Needs you are updated | Reports | Reports, then the next run | Reports | Reports |
| 10 | The next run's time is saved (`TaskTimes`, written through) | - | Reports, then enqueues exactly that run. **Before: the task stopped for good** | - | - |
| 11 | The next run is enqueued | - | Nothing is left to retry: `REPLACE` removes this run and adds the next in one transaction | - | - |
| 12 | WorkManager writes the result | Done | Done at step 11 | Done; the attempt count is 0 again | Done |

What is still lost:

- A death in steps 4 to 9 before the notification was posted: the retry doesn't post it. The result is on the task's row
  and in Needs you.
- A death in steps 1 and 2 ends an occurrence that may have cost nothing. Sending again could pay twice, so it isn't sent.
- A death between a new period's start and the drop of the last period's record (the worker's first line) makes that
  period's retry report the last one: one period is skipped, never sent twice.
- On a full disk: a record that can't be written leaves only the marker, as before, and a time that can't be saved holds
  until Locus restarts, when the older one is back.
- A run that failed before its prompt went out can be tried again by a retry: nothing was paid for.

### One lock per task

`TaskLocks` has one lock per task, held by `TaskRepository` around everything that reads the row and then changes the
schedule: create, edit, conditions, pause, delete, a restore's cancel and reschedule, a run's hand-off to its next one
and the start-up check. A run's claim and a retry closing its earlier attempt take it too. Whichever comes first, the other sees all of it, so a time saved as a run ends always wins. In the hand-off
(`ScheduleKeeper.handOff`):

- The task is off, gone or started by events, or this work was cancelled: nothing.
- The slot is still this run's: the next run is worked out, saved, then enqueued.
- The slot has moved on and another work waits under the task's name: that is the user's edit, and it stands.
- The slot has moved on and nothing waits (a death at step 10): the slot's run is enqueued. The slot decides, not the
  time the worker was given.

The locked sections run off the main thread, because the slot is written through to disk (`commit`): WorkManager must
never hold a run whose time isn't saved, short of a full disk.

### The start-up check

Ten seconds after start, with the other clean-up, `TaskRepository.repairSchedules` checks that every enabled task has work
waiting: its schedule, or its source's check for a polled trigger. All names go in one WorkManager query, and when the
count matches nothing else happens. Only a task with nothing waiting is set up again: a planned run still ahead at exactly
that time, a past one at the next occurrence (a missed run isn't made up for, and a weekly task keeps its weekday), a
plain period one period after its last run, or at once if that has passed. After a restore it is left out, since the
restore sets every schedule up itself.

### Only a phone can show

- JobScheduler really running the work again after the process is killed as a run ends, and after a reboot.
- A force stop: Android drops the jobs until Locus is opened again, and WorkManager then sets them up.
- The start-up check's cost on a slow phone with many tasks.

## Chats continuing in the background

A chat continues on its own in two cases: a background helper finishes and its report is added
(`continueWithHelperReports`), and a message queued while the agent worked is sent when the turn ends.
Both call `AgentRunner.start()`, which starts `AgentService` as a foreground service. If the app is in
the background by then and the service had already stopped (it stops itself when nothing runs), Android
12+ throws `ForegroundServiceStartNotAllowedException`, an `IllegalStateException`, from
`startForegroundService` ([background start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)).
Before, nothing caught it, so it would have reached the app's coroutine scope, which then had no exception
handler, and taken the process down (inferred from the code, not reproduced). The scope now records
such errors under Diagnostics instead (docs/design/diagnostics.md).

Two options were considered:

1. **Keep the service alive while any helper of the chat runs**, so a later start finds it running.
   The service already counts background helpers (`activeCount`), but the gap between a helper
   finishing and the continuation registering is a race, and the queued-message case has no helper at
   all. Closing it means the service outliving its work by some margin, and still needing a catch for
   whatever slips through.
2. **Catch the refusal** and, for a start Locus made on its own, don't run the turn: mark the chat
   "Continue?" and post a notification, "Helper finished: tap to continue" (or "Your message is
   waiting"). Tapping opens the chat; a notification tap is one of the exemptions, and the app is in
   front anyway, so Continue can start the service.

Locus does **2**. It covers every path that starts the service, can't crash, and doesn't run an agent
turn in a background process that Android may freeze or kill at any moment, with nothing to show the
user it's working. A turn the user started (Send, Edit, Regenerate, Continue) is started from the
screen, so the refusal shouldn't happen; if it does, the turn still runs, as before.

Continue with only helper reports waiting adds the reports and runs once, instead of first asking the
model again with nothing new.

## Proposals

A scheduled or triggered run is still read-only, but a call to `email_send`, `calendar_create`, `device_timer`, `device_alarm`, `device_play_media`, `device_directions` or a workspace `write_file` that would be refused is recorded as a proposal instead, for the user to approve or decline in Needs you on home; the run is told it was proposed and says so in its answer. Approving runs exactly that call once, later, through the normal checks. Everything else is refused as before. See [needs you](needs-you.md).

**Parked approvals.** A scheduled or triggered run never asks, so it never [parks](approvals-waiting.md#parked-approvals). After the user takes a run's chat over, a card there can park like any chat's; the next occurrence runs in a new chat anyway, so it isn't skipped or held up (decided: run anyway). That chat's receipt says "Waiting for your approval".

## Taking over a run

A scheduled or triggered run happens in a chat of its own, which the user can open while it works (from Needs you, the task's row or the chat list). Before, a message sent there waited in the queue until the run ended, and Stop did nothing (the worker owns the run's end). Now the user can take over:

- **Send** in that chat takes it over. The message is queued with a hidden note (`ModeNote.TAKEN_OVER`: the user opened the chat while the scheduled task ran, the background rules no longer apply, answer this message), and the chat's progress line says "Stopping the scheduled run…". **Stop** takes it over the same way, without a message. Typing a draft does nothing: only Send and Stop reach the runner.
- **Where it stops.** `AgentConfig.stopAtBoundary` is asked at each step boundary, before the next request, and once a reply has arrived, before its tool calls run. Either way the loop ends with `Outcome.Interrupted` and every call has a result: a call already running finishes (scheduled runs' calls are read-only and short), and a reply's calls that hadn't started are answered "Not run: the user took over this chat". Nothing is cut off mid-call, and the transcript stays valid to continue. A request in flight isn't cancelled; its reply is kept.
- **The record.** The run ends as `TaskOutcome.STOPPED` with the detail "you took over the chat" (`BackgroundRun.takenOver`); `ScheduledRun` records it as stopped, "Stopped: you took over in the chat, so the run stopped after its last step. It runs again at its next time." It isn't sent to reach-me channels. The notification is skipped while Locus is on screen (the chat says it); if the user has left Locus by the time the run ends, "Title: stopped" says so.
- **The claim and the marker.** The worker returns normally, so the marker is cleared as for any finished run (`clearMarker(taskId, workId)`, only if this work still holds it): the prompt went out once, a retry of the same work finds the run's record and nothing is ever re-sent. The user's own turn holds no claim: it runs in the chat like any message. The next scheduled time runs as usual.
- **Order counts** (#821). A message, then Stop: it waits for Send. Stop, then a message: it runs by itself once the scheduled run has stopped.
- **The user's message runs once, as a normal turn.** When `runInBackground` has freed the chat's slot, `continueAfterTakeover` starts a turn only if something is still queued, and that turn's block adds the queued messages and runs only if it took any, so neither a Stop-only takeover nor a race with the queue's own pickup asks the model again with nothing new. It is an ordinary turn: not read-only, the chat's own approvals and remembered answers, the reviewer, the completion check and steering apply; outward calls ask instead of becoming proposals. Taint carries over from the transcript as for any turn (a run that read a web page leaves the chat tainted). It starts as a queued message does (`BackgroundStart.QUEUED`), so if Android refuses the foreground service the chat offers Continue. The chat shows "You took over: the scheduled run stopped, and your message runs as a normal chat turn." (or, after Stop, "… stopped here. Send a message to carry on as a normal chat.").
- **Prompt cache.** The chat's system prompt and tools are fixed when the run creates it and don't change; the note rides on the user's message.

## Run conditions: unmetered only

A task's conditions (Tasks → edit → Conditions) are WorkManager constraints, set by `TaskConstraints.of`: a run always needs a network (`NetworkType.CONNECTED`); **On Wi-Fi** narrows it to an unmetered network (`NetworkType.UNMETERED`, which also covers unmetered Ethernet and a Wi-Fi the user didn't mark metered); **While charging** and **Battery not low** add theirs. WorkManager holds the run until all hold, and stops a running worker if one stops holding (recorded as "Stopped by Android (network lost)" and so on, above). Run now ignores them (`TaskConstraints.runNow`: any network). Stored in `scheduled_tasks.unmeteredOnly` since database v16. Tested in `TaskConstraintsTest` (on Wi-Fi maps to `UNMETERED`, the default to `CONNECTED`) and `TaskRepositoryTest`.

## Starting at a time of day

A new scheduled task's sheet has a **Starting at** row (an edited one has **Time of day**, below): "Right after saving" by default, or a time of day picked on a `TimeSheet` (Material's `TimePicker`, in the phone's 12- or 24-hour format). Under the row the sheet lists the next three runs with their weekday and the phone's time zone ("Fri 07:30, Sat 07:30, Sun 07:30 (Nepal Time)", `nextRuns`), from `upcomingRuns` in core:data: on whole days with a time, the scheduler's own `TaskTiming.first` and `next`, so a clock change between them doesn't show 08:30; other periods add elapsed time to the first run, which is what saving waits for (`delayUntil`: the next time on the clock, tomorrow's when it has passed today, also on the day the clocks jump) (#854), and says Android may run it a little later while the phone is idle. The morning and news digests start at 07:00 this way. The editor, with its draft, survives a rotation or a theme change (`SheetTargetSaver`, `TaskDraftSaver`).

**Whole-day periods keep their wall-clock time (#314).** A task that starts at a time of day and repeats every N whole days (daily, weekly) isn't a periodic request: a fixed 1,440-minute period keeps its 24 hours when the clocks change, so "every morning at 7" would run at 8:00 for good after the spring change, and `UPDATE` keeps a periodic request's schedule, so it can't be realigned either. Instead it is one one-time `TaskWorker` request at a time (unique name `task-<id>`), due at `TaskTiming.first` (the next `HH:MM` in the phone's zone, from `ZonedDateTime`). When a run ends (finished, failed or skipped; not when Android stops it for WorkManager to retry, and not on a hot-phone retry), `TaskWorker.enqueueNextDaily` enqueues the next one for `TaskTiming.next`: N local days after the date this one was due, at the same `HH:MM`, and never at or before now, so a run Android held for a day doesn't make the next late too. The decision is made under the task's lock (`TaskRepository.handOff`, [below](#one-lock-per-task)). A task turned off or deleted meanwhile isn't enqueued again, and the conditions and period come from the task as it is then.
- A time that doesn't exist on a day (02:30 when the clocks jump from 02:00 to 03:00) runs after the jump (03:30) and the next day is at 02:30 again. A time that happens twice runs the first time.
- The time of day isn't a database column (no schema change). `TaskTimes`, a small preferences file, keeps it with the next planned run. It is what lets a task set up again without a time (a changed condition or period, an edit of its title, turning it on again) keep it, and a weekly task keep its day: `TaskTiming.resume` takes the day the planned run was for and that time on it here; when that has passed it keeps the planned run while it is still ahead, and when the planned run has passed (it is going, or the task comes back weeks later) the next day one period on from it, so a weekly task stays on its weekday (#854). A backup doesn't carry that file, and a restore leaves it as it is (#740): `TaskWork.cancelAllWork` stops the work without clearing it, and after the restore `TaskRepository.rescheduleAll` schedules each enabled task without a requested time, so the stored one is applied again (`TaskTiming.dailyRun`), then forgets the entries of ids the restored database doesn't have. A task with an entry keeps its time of day, a paused one keeps the time it was kept with, and a restore that is rolled back leaves it all as it was. A task the database has but this file has no entry for (a backup from another phone) gets a plain period of the same length.
- **Setting or changing the time when editing.** The editor of a scheduled task on whole days (daily, weekly, every N days) has a **Time of day** row (`TimeOfDay` in `TasksScreen`, the same `TimeSheet` as Starting at, without "Right after saving": an existing task would run at once and drift again). It opens on the task's time (`TaskDraft.of(task, timeOfDay = DailySlots)`); a task on a plain period, such as a morning digest saved before #314, shows "Set a time" and, under it, "Runs every 24 hours from its last run, so the hour drifts." Once another time is picked, the next three runs are listed. `TaskRepository.update(timeOfDay = …)` passes the time on only when it differs from the one on record and the task is scheduled on whole days; `TaskTiming.dailyRun` then starts from the next occurrence of the new time (the old planned run is dropped), and the request is enqueued with `REPLACE` under the task's one unique name, so the periodic request of a plain-period task, or the run waiting for the old time, is cancelled: never two. The same time, or none, keeps the planned run. A paused task records the time without scheduling (`TaskWork.cancel(id, timeOfDay)`) and uses it when turned on. A run going while the time changes is stopped by the `REPLACE`, and `TaskWorker.enqueueNextDaily` also checks `TaskTiming.stillScheduled` (its time and due run still the ones on record) before enqueueing the next, so a run whose cancel arrives late can't put the old time back. Periods that aren't whole days get no row: they keep their period. Going back from a time to a plain period isn't offered. Tasks shows the time in the row ("Daily at 7:00 AM · ran 2 h ago"), and an opened daily task without one says it drifts and to set a time in Edit. `TaskRepository.tasks` emits again after every scheduling call, so the list and the widget's Next line read the new slot even when the row itself didn't change.
- Scheduling it again (new conditions, an edit) replaces the waiting request and, as any cancel does, stops a run of this task that is going at that moment; before, `UPDATE` left it alone.
- **Moving to another time zone (#854).** The run already waiting stays at its instant (once, at the old zone's time); the one enqueued after it is back on the wall clock, on the same weekday. Only the planned instant is stored, not the zone it was planned in, so the day it was for is worked out from it (`plannedDay`, `PlannedDay.kt`): its date here when it reads as the task's time here (or is that time moved past a skipped hour), else its date at the offset where it reads as the task's time. Sunday 22:00 in New York is Monday 04:00 in Paris and is still Sunday's run, so the next is Sunday 22:00 in Paris, both in `TaskTiming.next` (after a run) and in `TaskTiming.resume` (an edit). A planned run that is still ahead but whose time has already passed here (a move east) stays, so an edit never skips a run. A time planned in a skipped hour elsewhere reads as the offset before the jump, which gives its date too. Left: a few readings fit two offsets a day apart; -10:00 up to +13:59 is taken, so a run planned at -11:00 (American Samoa, Niue) or +14:00 (Kiribati's Line Islands) and read in another zone lands a day off.
- A period that isn't whole days (hourly, every 90 minutes) stays a periodic request, as before: they don't depend on the hour of day.

## From a chat

Two ways to start a task from a conversation. Both only fill in the task sheet; nothing is created until the user taps **Create** on it.

**Repeat as a task.** The long-press menu of one of the user's own messages (not in an imported archive, and only when the text isn't blank) has **Repeat as a task**. It leaves the message in `TaskDraftLinks`, a process-local one-shot hand-off like `ProviderDraftLinks` (`core/data/.../tasks/TaskDraftLinks.kt`: a `TaskPrefill` with title, prompt, optional interval and time of day, and an origin of conversation id and optional call id), and opens Tasks through `ChatGateNavigation.onOpenTasks` (null where a screen has no Tasks link; then neither Repeat nor Review is offered) (`AppNavigation.openTasks`: back to a Tasks screen already below the chat, else on top). Tasks takes the link once when it opens (`TakeChatPrefill` waits for the settings to load so the default run conditions are the real ones, then reads and clears it), builds the draft with `TaskDraft.prefilled` (`feature/tasks/.../FromChat.kt`) and opens a new task's sheet on it. The prompt is the message, verbatim. The name (also a draft's, put on one line) is its first line, spaces squeezed, cut to about 40 characters at a word boundary with "…" (`taskTitleFrom`). The schedule is the sheet's own defaults: daily, right after saving, notify "When there's news", the default conditions; an interval the sheet doesn't offer falls back to daily, and a time of day is kept only on whole-day periods. The sheet says where it came from; the origin is kept with `rememberSaveable` (`TaskOriginSaver`), so a rotation doesn't lose it. With no link waiting, opening Tasks changes nothing.

**`task_draft`.** The agent proposes a task the way it proposes a provider ([provider drafts](provider-drafts.md)): a card in the chat, approved elsewhere. Arguments: `name` (up to 60 characters, one line of plain text), `prompt` (up to 4,000; an instruction for a run that can't see the chat), `repeat` (`hourly`, `every_6_hours`, `daily`, `weekly`: exactly the sheet's `ScheduleIntervals`) and an optional `at` (24-hour `HH:MM`, daily and weekly only); `additionalProperties` is false and any other argument is refused. It is a read (`ToolRisk.READ`, `ToolCapability.READ`, allowed without asking in an untainted run), because it stores nothing: the result tells the model that nothing was created, that the user sees a card with Review and Dismiss, and not to say the task is scheduled. The card is rebuilt from the call in the transcript (`TaskDrafts.call`, read leniently), so there is no store to keep in step.

- **Taint (#681).** A saved task runs its prompt again and again on its own, so a page or email that steers the agent into drafting one keeps acting long after the chat. `task_draft` is in `Taint.PERSISTENT`, like `provider_draft` and `memory_save`: once the run has read outside content it asks first, with its own reason ("This proposes a scheduled task: once you save it, its prompt runs again and again on its own", `ApprovalPhrase.REASON_TAINT_SCHEDULES`, #687) rather than memory's "keep something for later chats", and a read-only run, where nobody can be asked, is refused (the tool refuses read-only runs anyway). The run's taint sources (`ToolCallContext.taint.sources`, what `provider_draft` records in `ProviderDraft.taintSources`) go in the call's result, the one part of the transcript Locus writes for the draft, as a line of its own with a JSON list (`TaskDrafts.sourcesNote`; Locus may append the approval line after it); `TaskDrafts.call(arguments, result)` reads the last such line back into `TaskProposal.taintSources` (`TaskDrafts.sourcesIn`). No new store or column: a result from before has no such line and reads as untainted. The card then shows a caution `Banner` ("Drafted after reading outside content", naming what was read in `ProviderDrafts.describeSources`' words, as the provider draft's review does), Review hands the sources on in `TaskOrigin.taintSources`, and the sheet shows the same caution under "Drafted by the agent in a chat" (`taintWarning`, `FromChat.kt`). An untainted draft shows neither. The sheet's prompt field grows to 10 lines and then scrolls inside, so a long prompt reads as one to scroll through.

- **Refused where a task can't create tasks.** With no call context, inside a helper (`depth > 0`), or in a read-only run (a scheduled or triggered run, a Read-only chat, `readOnly`), the tool throws a `ToolException` saying so. A temporary chat may draft one (the user's own save is what creates it). Skill manifests count it in the `library` group.
- **Discovery-only and unlisted.** It is in `ToolDiscovery.DISCOVERY_ONLY` and in its `UNLISTED` set, so `find_tools`' description (part of every chat's cached prefix) and `PROMPT_NOTE` are unchanged; the tool's own description says schedule, repeat, every day or morning, recurring, remind and task, so BM25 finds it. Chats made before tool discovery never declare it. See [tool discovery](tool-discovery.md).
- **The card** (`TaskDraftCard`, `feature/chat`) follows the turn's reply, like a provider draft, when the call's result exists and isn't an error. It shows the name, the schedule in words in the app's language and the phone's clock ("Daily at 7:30 AM"), the start of the prompt (three lines, plain text, never Markdown or links: it is model output for the user to check), and a state:
  - **Needs review** (caution): **Review** sets `TaskDraftLinks` with the proposal and the origin (conversation id and the call's `<message id>:<call id>`) and opens Tasks on the filled-in sheet, which also says the agent drafted it and to read the prompt; **Dismiss** marks it dismissed.
  - **Dismissed** (neutral): "Nothing was scheduled." with **Review anyway**.
  - **Saved** (live): "Saved to Tasks." with **Open Tasks**. `TasksViewModel.create` returns after `TaskRepository.create` gave the new id and only then marks the card saved.
  - **Task removed** (neutral): a saved card whose task has since been deleted. The chat's view model watches the task list only while the chat has a saved card (`ChatViewModel.taskDraftTaskIds`, off Main, forgotten when the screen stops being watched) and `TaskDraftState.of` says removed only once the list is known and the task's id isn't in it, so a card never reads as removed on a guess (and with no task repository it stays Saved). The note says the task was deleted from Tasks, and **Review again** opens the sheet filled in once more, so the user can recreate it; saving again points the mark at the new task.
  The card reads as one group for TalkBack, and its buttons are labelled. In an imported archive the card has no buttons and the message menu has no Repeat.
- **The marks file, no schema change.** `TaskDraftMarks` (`core/data/.../tasks/TaskDraftMarks.kt`, a singleton over a small preferences file like `TaskTimes`) keeps `<conversation id>/<call id>` as `DISMISSED` or `SAVED:<task id>` and exposes them as a flow the chat's view model reads. A card with no mark is waiting. Only taps in the app write it. The file is opened lazily and read off the main thread (the chat collects it with `flowOn`, Tasks writes on its IO dispatcher). A lost file only makes cards read as waiting again; a restored backup comes without it.
- **Edge cases.** A chat deleted before the user saves still gets its task (the save is the user's own) and the mark is harmless; a failed mark write is swallowed after the task exists. A locked chat's card and menu exist only inside the unlocked chat, and the link is taken and cleared when Tasks opens, so nothing from a locked chat is left to read later. A temporary chat works the same. Chats from a project, or from a scheduled run's chat, keep working the same way: the card is the transcript's.
- **Never automatic.** The model can't save, enable or run a task, change the schedule of one, or see the marks. Scheduled runs it proposes still run read-only, as any task does ([proposals](needs-you.md)).

## Follow-ups

A chat can look at something again later, once: "check again tomorrow morning". The agent sets it with `follow_up(reason, check, at? | in_minutes?)`; at that time the same chat runs once on its own, with everything in it, and does `check` (#983). For something that repeats there is `task_draft`, and to only remind the user `remind_me`.

**The rules** (`FollowUpPlans`, `FollowUps`):

| Rule | Value |
|---|---|
| Waiting or running in one chat | 1 on each branch |
| Set in one day, all chats together (cancelled ones count) | 5 |
| How far ahead | 10 minutes to 14 days, checked before the user is asked. After a slow yes it may be nearer, and one whose time passed up to an hour ago runs as soon as the chat is free |
| Quiet hours, in the phone's time zone | 22:00 to 07:00; one due then runs when they end, and the approval and the result show that time |
| The first on this phone | always asks, and only the user can answer (`ReviewerClearance.USER_ONLY`) |
| After that | the tool's own setting (Allow by default); a run that has read outside content asks each time ([taint](taint.md)) |
| Refused | in a helper, a scheduled run, a follow-up's own run (so none sets the next one), a Read-only chat and a temporary chat |

The quiet hours are fixed: there is no setting for them yet.

**The run** (`FollowUpWorker`, `FollowUpRun`) keeps the rules of a scheduled run: read-only, 8 minutes, nobody to ask, outward calls as [proposals](needs-you.md), and never sent twice. It is marked `RUNNING` on disk before its message goes out, so one that Android stopped after that ends as not finished rather than being sent again. Its message holds none of the user's words: the rules are a note and the check is a result part (`FollowUps.note`, `checkPart`), because the agent wrote it, maybe after reading a page. So an address in it isn't one the user named, and the reviewer doesn't take it for a request of theirs. The chat's tool list stays as it was made, so its cached prefix is the same.

- The chat is busy, or the phone is hot with "Hold off when hot" on: it tries again in 15 minutes. Helpers the user's last turn left working count as busy (`AgentRunner.backgroundSlot`), so the run's end, which stops its own helpers, never stops theirs. A report of theirs that was waiting is handed over when the run ends. The run's helpers don't use fast mode either.
- The chat went back to before the call that set it (a rewind, an edit, another branch): it isn't run, and its card says Skipped. One that is back on that branch by then runs it. Until then it goes on waiting, but takes no place on the branch the chat is on now, so the agent can set another there (`onOtherBranches`). Back on the first branch, the first one holds the place again. At its time only the one on the branch the chat is on runs. Both are listed in Tasks.
- The step that set it isn't stored yet, because another call of that step waits for an approval: it keeps its place, and tries again every 15 minutes until the user has answered (`mayStillBeStored`).
- What the chat had read from outside when it was set is kept with it (`FollowUp.outsideSources`) and named in the run's message, so the run is tainted by it whatever its history shows ([taint](taint.md)).
- More than 24 hours late (the phone was off or offline): it isn't run, and its card says Missed.
- Nothing new: the reply ends with the same `NO_NEWS` marker as a [quiet run](#notify) and nobody is notified. The chat doesn't show the marker; a reply of only the marker says "Locus looked again and found nothing new." in the app's language.
- Something new, or a failure: one notification, and the reach-me channels as for a task. A locked chat's has no name and no text, and isn't sent to a channel; a muted chat's comes without a sound. It goes when the chat is opened, and none is posted while the chat is on screen or after it was deleted.
- The user sends a message while it runs: they take the run over ([above](#taking-over-a-run)) and nothing is notified.

**Where it shows.** A card under the turn that set it (with "Run anyway", the turn its result is in), with its time and state and Cancel while it waits (`FollowUpCard`); the run itself starts with one line, "Follow-up: …", in place of a user bubble. Tasks lists those still to come under Follow-ups, each with Cancel and an Undo; a locked chat's is shown without its reason or name.

**Kept in one small preferences file**, like `TaskDraftMarks`: no schema change. A backup leaves it out, so a restored phone starts no run nobody there agreed to, its first follow-up asks again, and an old card says that nothing is planned. Ended ones are kept for 60 days for their cards. Deleting a chat deletes its follow-up. At app start one that was stored but not enqueued is enqueued (`rescheduleAll`).

**Discovery-only and unlisted**, like `task_draft`: no chat's cached prefix changes ([tool discovery](tool-discovery.md)).

## The list

The joined look ([Look C parts](design-system.md#look-c-parts)), chosen by the owner from pictures, 2026-12-30. Before, all tasks
were rows of one card in the order they were made, with New task and the two digests as its last rows. Now
`TaskGroups` puts each task in exactly one place, in this order:

1. **Needs you**, amber: on, but its source can't be read (`NO_PERMISSION`, `NOT_SET_UP`), with the button that allows
   the calendar or a link to the page it's set up on.
2. **Failed**, red, the latest first: on, and its last run failed or stopped, or its source check failed. It says when,
   why, and the schedule with the next run. **Open the run** and **Run again** are both there; Run again is the main one only
   when a new try can help (`newTryCanHelp`: not for a missing key, billing, a model that is gone or a request the
   provider refused). A failed check offers History and Check again. Several are one surface: the latest with all of this, the others
   with when and why until they're opened. An opened one doesn't repeat the buttons it shows. A run the user ended (took over,
   or turned the task off) isn't a failure, and a paused task never is.
3. **Running now** (Waiting to run while all are queued): Run now, an event's run, or the schedule's own run.
4. **Reminders** ([phone integrations](phone-integrations.md)).
5. **Coming up**, the soonest first, each with its next run and the first words of what it last found.
6. **Waiting for an event**, with its source and how that is. One that's offline stays here: it recovers by itself.
7. **Paused** (All paused).
8. **Ideas**: the morning and news digests.

Then "3 of 4 on" and what all tasks have in common (read-only, a network, battery and heat, with the link to its settings).
New task is a button under the list, always in reach; in a window under 480dp tall it is the list's last button. With no tasks
and no reminders, one surface says what a task is and has the button, over the ideas.

- **Next run.** `TaskWork.scheduleState` reads WorkManager's `WorkInfo.nextScheduleTimeMillis`, the earliest time it may start the work
  ([WorkInfo.kt](https://raw.githubusercontent.com/androidx/androidx/androidx-main/work/work-runtime/src/main/java/androidx/work/WorkInfo.kt), read 2026-12-30; WorkManager 2.12.0). Android may start it later, so
  the words say "about" ("Tomorrow at about 7:00", "In about 5 hours"), and one already past says "Due, starts when Android
  allows it". It isn't worked out from the last run: a Run now moves that but not the schedule.
- **A row opens in place** as before, with the prompt, conditions, the whole last result, delivery and every action; TalkBack has the actions
  without opening it. The schedule and "ran 2 hours ago", which were the row's line, lead the opened part.
  An opened task on amber or red leaves out only what its surface says: a failed check or missing access still has the last
  result, and a failed run still says that its source is offline.
- **A task changes groups by itself** when a run starts or ends. It stays open, and a question before deleting it stays asked:
  both are kept by the task's id above the groups, through a rotation too, until it is deleted. The list doesn't follow it
  (`rememberSteadyListState`): at its top it stays there, and further down the other rows stay where they are.
- **The words keep up with the clock** (`rememberRunClock`). They are worded again when the screen comes back, when the
  time, the time zone or the 12/24-hour setting changes, and when one of them next reads differently (`SpokenTimes`): by the
  minute only with a time less than an hour away, by the half hour within a day, else when a run falls due or at midnight.
  Nothing runs while the screen isn't visible.

## Duplicate

A task's Duplicate (its opened row, and TalkBack's Actions) opens a new task's sheet filled in from it, named "X (copy)"
(#901): prompt, start (schedule, time of day or trigger with its filters), run conditions, notify and run chats to keep.
Nothing exists until Create, which makes it as any new task: on, with no runs, results or events, and a trigger that
starts from now. A line atop the sheet says so. The weekday of a weekly task isn't copied: like any new task it first runs
at the next such time of day, and the sheet's next runs show which day that is.

- An ntfy access token is never copied (`TaskDraft.duplicate` only learns whether there is one): the token field is a
  new task's, and says that the other task's token wasn't copied.
- A scheduled workflow's hidden plan goes along (`TaskCopy.planNote`), as an edit keeps it; without it the copy would run
  unfenced.

## Event-triggered runs

A task can also start when an event arrives ([event triggers](event-triggers.md)). Such a run is a one-time `TaskWorker` carrying the event's id. It goes through the same marker, claim, budget, receipt, notification and hot-phone hold described here. The event's history row records whether the claim was taken ("Already running") and how the run ended.

## Run chats

Every run makes a chat ("Scheduled: <task> · <date>" or "Event: <task> · <date>"), so a task every 15 minutes would leave thousands. Each task has **Keep task run chats** on its sheet: Last 10, Last 50 (the default, also for tasks from before), Last 200 or All.

- **The link.** `conversations.runOfTaskId` (v25, indexed, a plain column, not a foreign key) names the task whose run made the chat. `ScheduledRun` sets it with the chat's name in one statement (`nameRunChat`), for scheduled and event runs, in a project's chat too. `scheduled_tasks.keepRuns` holds the choice (0 = All).
- **Touched chats are the user's.** A run chat becomes a normal chat, never deleted automatically, once the user sends a message in it (`appendUserMessage` other than the run's own prompt, queued messages and takeovers in `AgentRunner.appendQueued` and `boundaryMessages`, Regenerate; this covers the composer, voice, Telegram and other apps), pins or unpins it (`ConversationRepository.setPinned`), renames it (`ConversationRepository.rename`; automatic titles use `renameIf` and don't count) or locks it (`ChatLockViewModel`). Each sets `runOfTaskId` to NULL. A chat with an unsent draft (`ChatDrafts`) counts as touched too while the draft is there.
- **The rule.** `runChatsToDelete` (pure): of the task's run chats, newest first, keep the newest N untouched ones and delete the other untouched ones. Touched chats aren't deleted and don't count. A chat a run writes to now, or a task's last result (`lastConversationId`), is never deleted (it counts, as one of the newest).
- **What the query checks again.** `RUN_CHATS` reads flags only, through indexes: pinned, the user-role messages with words or files in them (`searchText`; a run writes one, its prompt; Locus's notes and checkpoints have none), a proposal Needs you still shows (not dismissed, status not DONE or DECLINED: so a FAILED, INTERRUPTED or STALE one too, since proposals go with their chat), whether some task's `lastConversationId` is the chat (its last result, read or not: "Open last run" and an unread result in Needs you need it, and a quiet run doesn't replace it; it is folded into the in-flight flag: never deleted, counted among the newest, so the newest run chat still takes no extra slot), and whether a task's marker names the chat or a `task_runs` row in it is open. `RunRetention` adds what lives outside the database: the locked chats, a draft, the chats on screen (`ChatPresence`: never deleted under the user, but counted), and the runner's state (a turn running, an approval, a question, a queued message, a budget pause or a parked approval). Any of these keeps the chat. Just before the delete those are checked again, and the delete's own transaction checks the database ones again (`RUN_CHATS_STILL_PRUNABLE`): a reply stored, a pin, a rename or lock (detached), a proposal, a run marker or becoming a task's last result since the list was read keeps the chat. Not closed: a send into a chat that isn't on screen (another app's intent) that starts after that last check and before the delete commits; its message is dropped with the chat, as when the user deletes a chat that is starting a turn.
- **When.** After each run, once it is recorded and its marker released: `ScheduledRun` starts it on the app's scope (`RunRetention.pruneSoon`) and returns, so nothing of it runs in the worker, and a stop of the worker can't land in it after the marker is gone. Once at start-up, off the main thread with the temporary chats' sweep. One prune at a time (a mutex). A changed choice applies from the next run or start-up.
- **How.** `ChatDeleter`, the chat list's delete path (`ConversationsViewModel` uses it too), in its batch form `deleteRunChats`: one transaction for all the chats and their helpers, then their approvals and browser pages, drafts, locked entries and notifications. The runner and the browser forget only the chats they hold anything of (`AgentRunner.knows`, `AgentBrowser.knows`), after the rows went: the first prune after the update may delete thousands, most with nothing in memory. Launcher shortcuts follow the chat list.
- **Migration 24 → 25** (`RunRetentionMigration`, manual: Room's AutoMigration rebuilds `conversations` for a new index). Two ALTER TABLEs, the index, and a backfill: a chat whose title still starts with `'Scheduled: ' || title || ' · '` or `'Event: ' || title || ' · '` of a task, not pinned, not a helper or hidden chat, not a fork (a title ending in " (fork)"), becomes that task's (the longest matching title wins, then the oldest task). Chats the user renamed don't match and stay theirs. One renamed only after the task's title still matches, and SQL can't tell a date from the user's words. The migration is released (0.5.0), so its statements stay as they are; the next point puts it right.
- **Renamed chats are given back first** (#856). Before the first prune on a database, `RunRetention.releaseRenamed` unlinks every linked chat whose title starts as a run's but isn't exactly "Scheduled: " or "Event: ", the task's name now, " · " and a date and time as a run writes it (`RunTitles.changed`: the phone's language or English, either clock). Unsure counts as changed: a task renamed or gone, a run made in another language. Such a chat is only kept too long. If the check fails, nothing is deleted and the next prune tries again. It runs once: `no_backup/run-chats-checked` (`RunChatsChecked`) notes it, and a restore that swaps the database takes the note away with the old one, so a backup from before v25 is checked too. Running it again only unlinks. As a second check, a chat still linked whose title starts as a run's but doesn't end in a date is never deleted; an automatic title doesn't start that way, so its chat still goes.
- **A deleted task's run chats stay.** With no task there is no retention, and its chats aren't touched.

## Notify

Each task has a notify mode (`scheduled_tasks.notifyMode`, a `TaskNotify` name, set on the task sheet):

- **Always**: every finished run notifies. Tasks from before the setting have it (the migration's default, and any unknown stored name parses to it).
- **When there's news**: a finished run that says it had no news is quiet. The default for a new task (`TaskRepository.create`, `TaskDraft`).
- **Only proposals and failures**: a finished run is quiet; its result waits in Tasks.

**The marker.** In "When there's news" `ScheduledRun.prompt` adds one sentence asking the run to still write its summary and, when nothing is new, changed or to act on, end with a last line that says only `NO_NEWS`. It is a marker in the answer and not a tool because the tool list stays fixed for a chat. `NoNews.parse` reads it: only the last non-blank line counts, with surrounding `*`, `_`, backticks and a trailing `.` ignored, in any case. The summary is recorded without that line ("No news." if nothing else is left). A missing or misplaced marker, or an empty answer, is news: unknown means notify. The other modes get the prompt as before and their answers are kept as they are.

**The decision.** `shouldNotify(mode, outcome, noNews, proposed)` (pure, `NoNews.kt`): anything but a finished run (a failure, a stop, the time limit, a takeover or an interrupted run) always notifies, and so does a run that proposed something in its chat since it started (`ProposalRepository.proposedIn`; if that can't be read it counts as proposed). Otherwise Always notifies, news notifies unless the run said no news, and problems never. The reach-me channels (ntfy, Telegram, Gotify, a webhook) follow the same decision: a quiet run sends neither.

**What a quiet run leaves.** `scheduled_tasks.lastNoNews` is set, and Tasks says "No news" as what the task last found, with when in the opened row, and heads the summary "No news". A run that proposed something is never recorded as no news, whatever it wrote: `ScheduledRun` reads `proposed` before `recordRun` and passes `noNews = reply.noNews && !proposed`. `setLastRun` marks a no-news run's result seen (`lastSeenRunAt`), so it isn't unread in Needs you. A no-news run never replaces an earlier unread result: while the task's result is unread (`lastRunAt` set and `lastSeenRunAt` null or older), the update is skipped, so the unread news stays the task's last result (conversation, summary, time) until it is read. The quiet run's chat is still in the chat list as a run chat. A "Only proposals and failures" run's result is unread as usual.

The Home card (`ConversationsViewModel.latestResult`) and the widget (`WidgetFeed.latestTaskRun`) skip tasks whose last run was no news, so a quiet hourly task doesn't push a real result out of either.

**Migration 25 → 26** (`QuietRunsMigration`, manual): two `ALTER TABLE scheduled_tasks ADD COLUMN`, `notifyMode TEXT NOT NULL DEFAULT 'ALWAYS'` and `lastNoNews INTEGER NOT NULL DEFAULT 0`. Backups copy the database, so they carry both columns.

## Tests

- `TaskTimingTest`: the next run across the spring and autumn changes (New York and Lisbon), a time inside the skipped hour and one inside the repeated hour, a run held for a day, a weekly task through the change, and a later extra trigger check not replacing a nearer one.
- Zones (#854): `TaskTimingZonesTest` (a New York Sunday edited on Tuesday in Paris; Sunday 22:00 New York in Paris for `resume` and `next`; moving west; Kathmandu's +5:45; Auckland's summer read in London and Honolulu; a weekly 02:30 in the skipped hour; set up again while its run is going or weeks later; a move east past its time; the widget's Next line), `EditKeepsWeekdayTest` (a title-only edit through `TaskRepository.update` and `WorkManagerTaskWork` keeps the Sunday), `UpcomingRunsTest` (the sheet's runs against `dailyRun` and `next` entry by entry over four zones, both changes, daily, every 2 days and weekly; the next time on the clock through both changes), `OutboxPolicyTest` (quiet hours ending on both change days), `TaskSheetStateTest` (07:30 across both changes; an hourly first run equal to the delay saving waits).
- Time of day set when editing: `TaskTimingTest` (a picked time replaces a plain period or the old time from its next occurrence; a run doesn't enqueue its next over a schedule set while it ran), `TaskRepositoryTest` (plain to 07:00 and 07:00 to 06:30 reschedule once; the same time keeps the plan; ignored off whole days and for triggers; kept while paused; the list emits again), `TasksViewModelTest` (the editor opens on the time, saves it, and the row shows it), `TaskSheetStateTest`, `TaskLinesTest` ("Daily at 7:00 AM"), and the `task-sheet-edit-time-*` and `tasks-time-of-day` renders.
- The end of a run (#853): `RunEndDeathTest` (the process dies at each step from the record on, for Run now, daily, periodic and event runs: one prompt, the retry reports the run, one next run), `RunOccurrenceTest` (the next period under the same id sends, also through WorkManager's test driver), `StaleTakeoverRetryTest` (a Run now takes over, then the first work is retried), `TaskLockTest` (an edit, a pause, a delete and a restore against the hand-off), `ScheduleRepairTest` (the start-up check), `RunRecordsTest`.
- `ScheduledRunTest`: a finished run; a stop by Android recorded and notified with its reason, and its
  retry not sending the prompt again; a retry after the process died; the budget; a failure; Run now
  next to a live or stale marker; the start rule and stop reason texts.
- `TaskSheetStateTest`: a draft round-trips through the saved state; the next runs from a start time or from now. `TaskSheetRotationTest`: a half-written task survives a recreated activity.
- `BackgroundStartTest`: a refused automatic start doesn't run, offers Continue and posts the
  notification, and Continue then runs; a refused user-started turn still runs.
- `TakeOverTest`: a message mid-run stops it at the step boundary after its call finished, records
  "you took over", releases the marker, sends no notification while Locus is on screen, and runs the
  message once as a normal turn whose memory write isn't refused; Stop alone sends nothing more and
  notifies when Locus isn't on screen; a reply that arrives after the takeover has its calls answered,
  not run; without a send the run carries on.
- Run chats: `RunRetentionRuleTest` (the rule), `RunRetentionTest` (a run marks and prunes; touched chats kept and not counted; pin, rename, send and Telegram detach; All; a chat in flight; start-up; a failing prune doesn't fail the run; a draft or an open chat kept; the prune runs after the worker returned, one at a time; a chat touched between the list and the delete kept; the choice saved), `TriggerRunTest` (an event's chat is its task's), `RunRetentionMigrationTest` (sqlite3: schema equals a fresh v25, the backfill with a fork, `RUN_CHATS` and its index, `RUN_CHATS_STILL_PRUNABLE`), `RunRetentionUpgradeTest` (the app's Room opens a database of every exported version, then the clean-up; each language and both clocks), and the `task-sheet-keep-runs*` renders.
- Quiet runs: `QuietRunsTest` (the marker variants, every branch of `shouldNotify`, unknown mode), `QuietRunTest` (no news is quiet, seen, and recorded without the marker; news notifies; a proposal notifies; Only proposals and failures; a failure notifies; Always ignores the marker and its prompt has none; entity defaults are Always; create/update; an earlier unread result is kept, not replaced; the Home card and widget skip a no-news task), `QuietRunsMigrationTest` (sqlite3: schema equals a fresh v26, rows kept, existing tasks Always), `TaskLinesTest` ("no news" lines), `TaskSheetStateTest`, and the `task-sheet-notify*` and `tasks-no-news` renders.
- From a chat: `TaskDraftToolTest` (a valid draft says nothing was created and persists nothing; through the agent loop, after a web page it asks first, flagged tainted, and its result carries the page as a source, while an untainted chat drafts without asking and with no sources; refused in a helper, a scheduled or read-only run and with no context; bad `repeat`, `at`, name, prompt, over-long values and unknown arguments refused; discovery-only and not in `CORE_V1`/`CORE_V2`; `find_tools`' categories unchanged; BM25 finds it for "remind me every morning" and "schedule this daily"), `TaskDraftsTest` (`TaskDrafts.call`'s lenient reading, times of day, label and classification, taint sources read back and an older result without them still reading), `TaskDraftNamespaceTest` (the `connector` namespace line), `TaskDraftMarksTest` (marks per chat and call, surviving a restart, a saved draft staying saved, unknown values, the one-shot link), `TaskPrefillTest` (message to title and prompt, 40-character cut at a word, interval and time mapping, unknown interval to daily, notify "When there's news", saving marks the card, a deleted chat still gets its task, the taint warning only for a tainted agent draft and its sources kept across a rotation), `TaskDraftCardTest` (tainted and untainted results to cards and to the sheet's origin, transcript to card, errors and unanswered calls show no card, marks to states including a saved task that is gone, when "Repeat as a task" is offered, Review/Repeat/Dismiss hand-off, export), `AppNavigationTest` (Tasks on top or back to it), the tool-label goldens, and the `task-draft-chat-card`, `user-message-menu-repeat-as-task` (the menu's items drawn on a menu-like surface, as the other message menus are: the popup itself isn't something Robolectric finishes drawing), `task-draft-chat-card-tainted`, `task-sheet-from-message`, `task-sheet-from-agent-weekly` and `task-sheet-from-agent-tainted` renders.
- Follow-ups: `FollowUpsTest` (a stored call read back, the message without the user's words, nothing in it posing as a Locus note), `FollowUpPlansTest` (one per chat, the daily cap, how far ahead, a slow yes, quiet hours, cancel and undo, a deleted chat, app start, a broken file), `FollowUpToolTest` (refused in helpers, read-only runs and without a chat; the first asks the user; tainted runs ask; temporary chats; discovery), `FollowUpRunTest` (sent, no news, busy, hot, quiet hours, late, cancelled, deleted before and while it runs, skipped after the chat went back, one on each branch, its outside sources, never twice, can't set another), `FollowUpTellerTest` (muted, locked, deleted, opened), `UnattendedHelpersTest` (the user's helpers and reports, fast mode), `FollowUpFeedTest` (order, locked chats), `FollowUpCardTest`, `FollowUpNamespaceTest`, `TasksViewModelTest` (Cancel and Undo), and the `follow-up-chat-card` and `tasks-follow-ups` renders.

## Not covered

- A quiet run that leaves an earlier unread result skips the task update, so the row can't tell its retry the run was recorded. Since #673 the run writes its result to `RunRecords` (by work id, in the same non-cancellable block as `recordRun`), and a retry of that work reports it and notifies no one. Since #716 the record is written before `recordRun` and the event's outcome: `NonCancellable` doesn't outlive the process, and a death between a row write that changed nothing and the record made the retry record the quiet run as interrupted over the unread result. A retry that finds the record, or another work taking the task over from its stale marker (a Run now after the process died), now also completes what the death cut off (`RunEnds.completeRecorded`) instead of recording the run as interrupted. A takeover leaves the old work's record in place, since that work can still be retried (#853). It writes the row through `recordRun` when the row doesn't already name the run's chat (a quiet run still leaves an unread older result in place; a row that has the run isn't written again, so a seen result stays seen) and gives an event still without an outcome the run's. The row's time is then the retry's, not the run's end. Left: a run killed after its record and before it was announced isn't notified by the retry (as before), and a death before the record still ends as interrupted.
- Runs aren't kept as a history; the task keeps its last outcome and each run's chat.
- `JobScheduler#getPendingJobReasonsHistory` (Android 16) could say why a task hasn't run at all.
  Not used yet.

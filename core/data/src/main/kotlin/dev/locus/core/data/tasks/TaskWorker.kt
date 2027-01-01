package dev.locus.core.data.tasks

import android.content.Context
import android.os.Build
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.locus.core.linux.EngineText
import dev.locus.core.data.agent.WakeLockBudget
import dev.locus.core.data.agent.counted
import dev.locus.core.data.lock.AppLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/**
 * Runs a scheduled task: a fresh conversation, read-only tools only (it can look things up and
 * read, never change or send anything), then a notification with the answer. The run itself is
 * [ScheduledRun]; this is its Android side (stop reasons, notifications).
 *
 * A regular worker, neither expedited nor foreground: periodic work can't be expedited, and a
 * worker in the background can't start a foreground service on Android 12+. See
 * docs/design/scheduled-runs.md.
 */
@HiltWorker
class TaskWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val scheduled: ScheduledRun,
    /** Hands a run at a time of day on to its next one, under the task's lock. */
    private val tasks: TaskRepository,
    private val conditions: dev.locus.core.llm.DeviceConditions,
    private val settings: dev.locus.core.data.repository.SettingsRepository,
    appLock: AppLock,
    /** The one "N things need you" notification, for what this run proposed (docs/design/needs-you.md). */
    private val needsYou: dev.locus.core.data.needsyou.NeedsYouNotifier,
    private val proposals: dev.locus.core.data.needsyou.ProposalRepository,
    /** The day's wake-lock time: WorkManager holds a wake lock for the whole job, and Android vitals counts it. */
    private val wakeBudget: WakeLockBudget,
) : CoroutineWorker(context, params) {
    private val notices = ResultNotifications(context, appLock)

    /** The time a run starts, which what it proposed is told apart by; the same clock as [proposals]'. */
    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.PRIVATE)
    internal var clock: () -> Long = System::currentTimeMillis

    /**
     * WorkManager's wake lock for this job is attributed to Locus and isn't exempt from Android vitals' excessive
     * partial wake lock count (developer.android.com/develop/background-work/background-tasks/awake/wakelock/identify-wls),
     * so the run's wall-clock time goes in the day's budget, also when it fails or is stopped (docs/design/stay-awake.md).
     */
    override suspend fun doWork(): Result = wakeBudget.counted { work() }

    private suspend fun work(): Result {
        // First, before the hot-phone hold or anything else: a first attempt is a new occurrence of this work (a periodic
        // work's next period keeps its id), and what an earlier one recorded mustn't make a retry of this one skip its run.
        if (runAttemptCount == 0) scheduled.newOccurrence(id.toString())
        val result = try {
            runTask()
        } catch (e: CancellationException) {
            // Stopped (WorkManager runs it again) or cancelled (the task was turned off, or its schedule replaced).
            throw e
        } catch (e: Throwable) {
            enqueueNextDaily()
            throw e
        }
        // Held for later (a hot phone) is the same work again; anything else was this day's run, a retry that sent
        // nothing included: the run it retried may have died before its own hand-off.
        if (result != Result.retry()) enqueueNextDaily()
        return result
    }

    /**
     * A task that runs at a time of day is one one-time run at a time (so the clocks changing can't shift it):
     * this one ends, and the next is enqueued for the same local time on the next day it is due. What the next one is
     * comes from the task's slot as it is now, under the task's lock ([TaskRepository.handOff]): a time saved while
     * this ran stands, and one this work's earlier attempt recorded and died before enqueueing is put back.
     */
    private suspend fun enqueueNextDaily() {
        val taskId = inputData.getString(KEY_TASK_ID)
        val minute = inputData.getInt(KEY_AT_MINUTE, -1)
        if (taskId == null || minute < 0) return
        // Stopped: the retry hands off. Cancelled: nothing is scheduled for this work any more.
        coroutineContext.ensureActive()
        tasks.handOff(taskId, id, minute, inputData.getLong(KEY_DUE, -1))
    }

    private suspend fun runTask(): Result {
        val taskId = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        // Heat isn't a WorkManager constraint: a scheduled run that finds the phone hot (SEVERE and up)
        // tries again later with WorkManager's backoff, before it sends anything. "Run now" isn't held.
        val runNow = TAG_RUN_NOW in tags
        if (!runNow && conditions.state.value.hot && settings.current().power.deferWhenHot) return Result.retry()
        val startedAt = clock()
        // The run's notifications wait until it ends: a run that proposed something is announced by Needs you's one
        // summary instead (its result is listed there too), so it doesn't post two (docs/design/needs-you.md).
        val held = mutableListOf<Triple<EngineText, String, String>>()
        val postHeld: suspend () -> Unit = {
            if (held.isNotEmpty()) {
                val lock = notices.lockNow(held.map { it.third })
                held.forEach { (title, text, conversationId) -> notices.post(TaskResultLink(taskId, conversationId), title, text, lock) }
                held.clear()
            }
        }
        var report: RunReport? = null
        val result = try {
            scheduled.run(
                taskId = taskId,
                workId = id.toString(),
                runNow = runNow,
                stopReason = { if (Build.VERSION.SDK_INT >= 31) stopReason else WorkInfo.STOP_REASON_UNKNOWN },
                notify = { title, text, conversationId -> held += Triple(title, text, conversationId) },
                fromApp = inputData.getString(KEY_FROM_APP),
                eventId = inputData.getString(KEY_EVENT_ID),
                report = { report = it },
                attempt = runAttemptCount,
            )
        } catch (e: Throwable) {
            // Stopped or failed part-way: whatever it had to say goes out now, as before.
            postHeld()
            throw e
        }
        // Only this run's own chat counts: another task proposing at the same time doesn't hide this one's result.
        val proposed = held.map { it.third }.distinct().any { chat -> runCatching { proposals.proposedIn(chat, startedAt) }.getOrDefault(false) }
        if (proposed) held.clear() else postHeld()
        // What it proposed waits in Needs you: one summary notification for all of it, never one per proposal.
        runCatching { needsYou.refresh(newSince = startedAt) }
        // The result name tells Tasks' "Run now" whether it ran or was skipped (another run was going); the report
        // says what this run did, which the task row may not (#673). A retry of this work reports what its run recorded.
        val (succeeded, output) = workerOutput(result, report)
        return if (succeeded) Result.success(output) else Result.failure(output)
    }

    companion object {
        const val KEY_TASK_ID = "task_id"

        /** Set on the one-time run of a task at a time of day: minutes after local midnight, and the instant it was due. */
        const val KEY_AT_MINUTE = "at_minute"
        const val KEY_DUE = "due"

        /** Another app that asked for this run through the automation intents (docs/design/android-bridge.md). */
        const val KEY_FROM_APP = "from_app"
        const val TAG_RUN_NOW = "run-now"

        /** The trigger event that started this run (docs/design/event-triggers.md). */
        const val KEY_EVENT_ID = "event_id"

        /** On every run an event started. */
        const val TAG_EVENT = "trigger-event"

        /** The worker's output: the [ScheduledRun.Result] name, with the run's [RunReport] when it recorded one. */
        const val KEY_RESULT = "result"
    }
}

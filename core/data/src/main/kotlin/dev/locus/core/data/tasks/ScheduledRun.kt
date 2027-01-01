package dev.locus.core.data.tasks

import dev.locus.core.model.ModeNote

import android.util.Log
import androidx.work.WorkInfo
import dev.locus.core.data.R
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.BackgroundRun
import dev.locus.core.linux.EngineText
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.valuesToSend
import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TriggerDecision
import dev.locus.core.model.TriggerSource
import dev.locus.core.agent.EventNote
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.attention.NoticeLook
import dev.locus.core.datastore.SecretStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * A run holding its task whose worker hasn't returned yet: the single-flight claim and per-run idempotency
 * marker. [conversationId] is empty from the claim until the run names its chat, just before its prompt
 * goes out; a marker with a chat means the prompt may have been sent.
 */
data class RunMarker(val workId: String, val conversationId: String, val startedAt: Long)

/** What a starting run does, given the task's [RunMarker] (see [decideStart]). */
internal sealed interface RunStart {
    /** Nothing of this run has gone out yet: claim the task (see [TaskRepository.claim]) and send the prompt. */
    data object Send : RunStart

    /** This work already sent the prompt (WorkManager retried it after a stop, or the process died): never send it again. */
    data class AlreadySent(val marker: RunMarker) : RunStart

    /** Another run of the same task (Run now next to the schedule) is still going: leave this one out. */
    data object Busy : RunStart
}

/**
 * The idempotency rule, a first look before the atomic claim decides. The marker is claimed before
 * anything happens, gets its chat just before the prompt goes out and is cleared when the worker returns,
 * so a marker with a chat for the same work id means a retry of a run whose prompt was sent; without a
 * chat, that run died before sending anything. Another work's marker counts until it is older than
 * [ScheduledRun.MARKER_STALE]: no worker runs that long (WorkManager stops it at ten minutes), so an
 * older one was left by a run that died.
 */
internal fun decideStart(marker: RunMarker?, workId: String, now: Long): RunStart = when {
    marker == null -> RunStart.Send
    marker.workId == workId -> if (marker.conversationId.isEmpty()) RunStart.Send else RunStart.AlreadySent(marker)
    now - marker.startedAt < ScheduledRun.MARKER_STALE.inWholeMilliseconds -> RunStart.Busy
    else -> RunStart.Send
}

/** Why Android stopped a worker, for "Stopped by Android (…)". Values are WorkInfo's (JobParameters') stop reasons. */
internal fun stopReasonText(reason: Int): String = when (reason) {
    WorkInfo.STOP_REASON_TIMEOUT -> "time limit for background work"
    WorkInfo.STOP_REASON_QUOTA -> "background work quota used up"
    WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY -> "network lost"
    WorkInfo.STOP_REASON_DEVICE_STATE -> "device state changed"
    WorkInfo.STOP_REASON_PREEMPT -> "preempted by other work"
    WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION -> "background use restricted for Locus"
    WorkInfo.STOP_REASON_APP_STANDBY -> "app standby"
    WorkInfo.STOP_REASON_USER -> "stopped from system settings"
    WorkInfo.STOP_REASON_SYSTEM_PROCESSING -> "system busy"
    WorkInfo.STOP_REASON_CONSTRAINT_DEVICE_IDLE -> "device idle"
    WorkInfo.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW -> "battery low"
    WorkInfo.STOP_REASON_CONSTRAINT_CHARGING -> "not charging"
    WorkInfo.STOP_REASON_CONSTRAINT_STORAGE_NOT_LOW -> "storage low"
    WorkInfo.STOP_REASON_ESTIMATED_APP_LAUNCH_TIME_CHANGED -> "app launch expected"
    WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT -> "foreground service time limit"
    WorkInfo.STOP_REASON_CANCELLED_BY_APP -> "cancelled"
    else -> "reason unknown"
}

/**
 * One scheduled task's run, outside the Android worker so it can be tested: a fresh chat, read-only
 * tools, a wall-clock budget below WorkManager's ten minutes, and a recorded outcome with a
 * notification however it ends, stopped by Android included (docs/design/scheduled-runs.md). A run that finishes
 * is told to say so when it has nothing new for a task set to "When there's news" ([NoNews]); such a run, and any
 * finished run of an "Only proposals and failures" task, is recorded without a notification or a reach-me message
 * ([shouldNotify]). Failures, stops and runs that proposed something always notify.
 */
@Singleton
class ScheduledRun @Inject constructor(
    private val tasks: TaskRepository,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val runner: AgentRunner,
    /** The vault, whose values are taken out of an event's text before the model sees it. */
    private val vault: SecretStore,
    /** The task's run-chat retention, applied after each run (docs/design/scheduled-runs.md, "Run chats"); null in tests without it. */
    private val retention: RunRetention? = null,
    /** Tells whether the run proposed something, which always notifies (docs/design/scheduled-runs.md, "Notify"); null in tests without it. */
    private val proposals: dev.locus.core.data.needsyou.ProposalRepository? = null,
    /** What each run recorded, by work id, for a retry of the same work (see [RunRecords]); null in tests without it. */
    private val records: RunRecords? = null,
) {
    /** How long a run may take; tests shorten it. */
    internal var budget: Duration = RUN_BUDGET

    internal var clock: () -> Long = System::currentTimeMillis

    /** Runs between the first look at the marker and the claim; tests park two starts here to race them. */
    internal var beforeClaim: suspend () -> Unit = {}

    /** Runs right after the claim, won or lost; tests hold the winner here until the other start has tried too. */
    internal var afterClaim: suspend () -> Unit = {}

    /** Runs between the run's record and its task row; tests end the process here. */
    internal var betweenWrites: suspend () -> Unit = {}

    /** Runs once the outcome is recorded, before it is announced; tests stop the run here. */
    internal var afterRecord: suspend () -> Unit = {}

    /** Runs once the task is released, before the retention prune starts; tests end the process here. */
    internal var afterRelease: suspend () -> Unit = {}

    /** Closes runs whose own worker didn't, and answers retries of the same occurrence. */
    private val ends = RunEnds(tasks, records)

    /**
     * Whether Locus is on screen. A run the user took over (they sent a message or tapped Stop in its chat) is
     * then told about in the chat, not in a notification. Replaced in tests.
     */
    internal var onScreen: () -> Boolean = {
        runCatching {
            androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        }.getOrDefault(false)
    }

    enum class Result { DONE, FAILED, SKIPPED }

    /**
     * Runs task [taskId] as work [workId]. [stopReason] tells why the worker was stopped when it is
     * cancelled (WorkInfo.STOP_REASON_*); [notify] posts the result, with the chat the run happened in
     * so the notification opens it. A cancellation is rethrown after the stop is recorded.
     *
     * [attempt] is the worker's run attempt: 0 for a new occurrence of the work (a periodic work's next period has the
     * same work id), 1 or more when WorkManager runs the same occurrence again. A retry first looks at what this work
     * recorded ([RunRecords]) and, if it got as far as its prompt, sends nothing ([RunEnds.retried]). The worker drops
     * an earlier occurrence's record before a first attempt ([newOccurrence]).
     */
    suspend fun run(
        taskId: String,
        workId: String,
        runNow: Boolean,
        stopReason: () -> Int,
        notify: (title: EngineText, text: String, conversationId: String) -> Unit,
        /** Another app that started this run (docs/design/android-bridge.md): the run is tainted. */
        fromApp: String? = null,
        /** The trigger event that started this run (docs/design/event-triggers.md): its text rides as untrusted input, and the run is tainted. */
        eventId: String? = null,
        /**
         * Told what this run recorded, once it has (its outcome, summary, no-news and chat), for the worker's output.
         * Not called for a run that sent nothing (skipped: another run held the task) or was stopped: a stopped worker's
         * output isn't kept. A retry of the same work that finds its prompt already sent reports what that run recorded.
         */
        report: (RunReport) -> Unit = {},
        attempt: Int = 0,
    ): Result {
        val task = tasks.get(taskId) ?: return Result.FAILED
        // Before the pause, the event and the marker are looked at: a run that sent its prompt is answered by its
        // record whatever happened since (paused, the event pruned, a newer run holding the task).
        val earlier = if (attempt >= 1) ends.retried(taskId, task.title, workId, fromEvent = eventId != null, notify) else null
        return if (earlier != null) {
            report(earlier)
            Result.SKIPPED
        } else {
            // An event's row goes with its task; one pruned or gone has nothing left to run.
            val event = eventId?.let { tasks.event(it) }
            Attempt(task, taskId, workId, runNow, stopReason, notify, fromApp, eventId, event, report).go()
        }
    }

    /**
     * Work [workId] starts a new occurrence (its first attempt): what an earlier one recorded under the same id (a
     * periodic work's earlier period) is no longer about this run, and a retry of this occurrence must not take it for its own.
     */
    fun newOccurrence(workId: String) {
        records?.clear(workId)
    }

    /**
     * Runs [body], the run itself: a cancellation is recorded by [onStop] and goes on, any other failure ends the
     * run through [onFailure].
     */
    private suspend fun <T> guarded(body: suspend () -> T, onStop: suspend () -> Unit, onFailure: suspend (Exception) -> T): T = try {
        body()
    } catch (e: CancellationException) {
        onStop()
        throw e
    } catch (e: Exception) {
        onFailure(e)
    }

    /** Runs [body]; when it throws, nothing went out: frees [taskId]'s claim so the next run isn't held off by it, and the failure goes on. */
    private suspend fun <T> releasingOnFailure(taskId: String, workId: String, body: suspend () -> T): T = try {
        body()
    } catch (e: Throwable) {
        withContext(NonCancellable) { tasks.clearMarker(taskId, workId) }
        throw e
    }

    /** One call of [run] for a task that exists: its start, the run itself, and how it ends. */
    private inner class Attempt(
        private val task: dev.locus.core.database.ScheduledTaskEntity,
        private val taskId: String,
        private val workId: String,
        private val runNow: Boolean,
        private val stopReason: () -> Int,
        private val notify: (EngineText, String, String) -> Unit,
        private val fromApp: String?,
        private val eventId: String?,
        private val event: dev.locus.core.database.TriggerEventEntity?,
        private val report: (RunReport) -> Unit,
    ) {
        private var chatId = ""
        private var text = ""
        private var note: String? = null

        /** Set once the outcome is recorded: a stop after that (while the result goes out) doesn't record the run again. */
        private var recorded = false

        /** What [execute] returns, set with [recorded]: also the result when releasing the task fails after it. */
        private var end = Result.DONE

        /** Set as the prompt goes out to the provider: from then on the run may have cost something, and a failure is final. */
        private var prompted = false

        suspend fun go(): Result {
            if (!begin()) return Result.SKIPPED
            // Everything from here is inside the try: a failure preparing the event (its row, the vault read that scrubs it)
            // fails the run and releases the claim, rather than holding the task until the marker goes stale.
            return guarded(::execute, ::recordStop, ::recordFailure)
        }

        /**
         * Releases the task. What this work recorded stays: WorkManager may still run this occurrence again (the
         * process dying before it wrote down the worker's result), and that retry must find the run done.
         */
        private suspend fun release() {
            tasks.clearMarker(taskId, workId)
        }

        /** Releases the task and forgets this run: it was turned off, deleted or cancelled, and nothing retries it. */
        private suspend fun releaseCancelled() {
            release()
            records?.clear(workId)
        }

        /** Takes the task and its chat for this run; false when the run leaves without sending anything. */
        private suspend fun begin(): Boolean {
            if (leavesBeforeClaim() || !claimTask()) return false

            // A scheduled workflow: its text, its plan as a note, and its project's chat (docs/design/workflows.md).
            val (workflowText, workflowNote) = WorkflowRender.split(task.prompt)
            text = workflowText
            note = workflowNote
            val project = workflowNote?.let(WorkflowRender::planInNote)?.project
            chatId = openChat(project)
            // Written before the prompt goes out: from here on, a retry of this work never sends it again.
            // False only if a run took over this claim as stale, which no live worker lets happen; leave it to that run.
            // The record follows the marker: the marker goes when the worker returns, the record stays for a retry
            // that comes after that ([RunEnds.retried]).
            val sent = tasks.markSent(taskId, workId, chatId)
            if (sent) records?.sent(workId, chatId)
            return sent
        }

        /** The checks before the claim that end the start: the event is gone, the task is paused, another run is going or this one already sent. */
        private suspend fun leavesBeforeClaim(): Boolean = when {
            eventId != null && event == null -> true
            !task.enabled && !runNow -> {
                eventId?.let { tasks.recordEventSkipped(it, TriggerDecision.DISABLED, "The task was paused before the run started.") }
                true
            }
            else -> when (val start = decideStart(tasks.marker(taskId), workId, clock())) {
                RunStart.Busy -> {
                    eventId?.let { tasks.recordEventSkipped(it, TriggerDecision.BUSY, "Another run of this task was still going.") }
                    true
                }
                is RunStart.AlreadySent -> {
                    // A retry of this same work (Android stopped it, or the process died): what that run recorded is
                    // this run's result, for whoever asked for it. Not "busy": no other run held the task. A run that got
                    // as far as recording is told by its record, never by the row, which a quiet run leaves as it was.
                    (ends.completeRecorded(taskId, start.marker) ?: ends.closeInterrupted(taskId, task.title, start.marker, notify))?.let(report)
                    release()
                    true
                }
                RunStart.Send -> false
            }
        }

        /** Claims the task; false when another start got it first. A run the claim found abandoned is closed. */
        private suspend fun claimTask(): Boolean {
            // The claim is what decides: of two workers that both saw the task free (the schedule and Run now
            // starting together), one gets it and the other leaves.
            beforeClaim()
            val claimed = tasks.claim(taskId, workId, clock())
            afterClaim()
            if (claimed == null) {
                eventId?.let { tasks.recordEventSkipped(it, TriggerDecision.BUSY, "Another run of this task was still going.") }
                return false
            }
            // An abandoned run that got as far as its record ended as it says, whatever the row shows (#716). Its record
            // stays: its own work may still be retried, and must then find its run done rather than send it again.
            claimed.abandoned?.let { old ->
                if (ends.completeRecorded(taskId, old) == null) ends.closeInterrupted(taskId, task.title, old, notify = null)
            }
            return true
        }

        /** The run's chat, in [project] when the workflow has one. */
        private suspend fun openChat(project: String?): String = releasingOnFailure(taskId, workId) {
            val chat = project?.let { id -> runCatching { conversations.create(settings.current().defaultProviderId, id) }.getOrNull() }
                ?: conversations.create(settings.current().defaultProviderId)
            // Marked as the task's run chat with its name, so the task's retention can delete it while the user never touches it.
            val name = (if (event != null) "Event: " else "Scheduled: ") + "${task.title} · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(clock()))}"
            conversations.nameRunChat(chat.id, name, taskId)
            chat.id
        }

        private suspend fun execute(): Result {
            eventId?.let { tasks.recordEventRun(it, chatId, null, null) }
            val eventNote = eventNote()
            val notes = listOfNotNull(note, fromApp?.let { ModeNote.external(it, textFromApp = false) }, eventNote)
            // Its outward calls (an email, a calendar event, a new file) wait in Needs you under this task (docs/design/needs-you.md).
            val origin = dev.locus.core.data.needsyou.ProposalOrigin(taskId, task.title)
            val mode = TaskNotify.parse(task.notifyMode)
            val startedAt = clock()
            prompted = true
            val run = withTimeoutOrNull(budget) { runner.runInBackground(chatId, prompt(text, event != null, mode == TaskNotify.NEWS), notes, origin) }
            val (outcome, answer) = outcomeOf(run, budget)
            // Only a task set to "When there's news" is told about the marker; the others' answers are kept as they are.
            val reply = if (outcome == TaskRunOutcome.DONE && mode == TaskNotify.NEWS) NoNews.parse(answer) else NoNews.Reply(noNews = false, text = answer)
            val summary = reply.text
            // A run that proposed something is never "No news": it is an unread result that notifies.
            val proposed = proposedSince(proposals, mode, outcome, chatId, startedAt)
            val quiet = reply.noNews && !proposed
            // This run's own result, even when the row kept an older unread one (a quiet run, #673).
            val result = RunReport(outcome, summary, quiet, chatId)
            withContext(NonCancellable) {
                // Kept by work id, also after the task is released: a retry of this occurrence (stopped from here on, or the
                // process died, even after the worker returned) reports it and sends nothing, since the row may not show
                // it. Written first: NonCancellable doesn't outlive the process, and a quiet run after an unread result
                // leaves the row as it was, so a death after the row and before the record looked like a run that never
                // ended (#716). A record without its row is completed by the retry or a run that takes the task over
                // ([RunEnds.completeRecorded]). Set in the same block, so a stop arriving as it ends finds the run
                // recorded, never as one to record again as stopped.
                records?.write(workId, result)
                betweenWrites()
                tasks.recordRun(taskId, chatId, summary, outcome, noNews = quiet)
                eventId?.let { tasks.recordEventRun(it, chatId, outcome, plain(summary)) }
                end = if (outcome == TaskRunOutcome.FAILED) Result.FAILED else Result.DONE
                recorded = true
            }
            report(result)
            afterRecord()
            // From here the outcome is final: a failure of what follows is logged and changes nothing (#640).
            // A model that is gone fails every run until the user picks another: the first says so, then Needs you keeps asking.
            val told = modelGone(outcome, summary) && task.toModel().modelGone
            if (!told) announce(task.title, mode, outcome, summary, quiet, proposed, run?.takenOver == true, chatId, notify)
            // Released even when taken over: the prompt was sent once, and the user's own turn needs no claim.
            withContext(NonCancellable) { release() }
            afterRelease()
            prune(taskId)
            return end
        }

        /**
         * The event's text, scrubbed of every vault value and marked untrusted; it taints the run (docs/design/event-triggers.md).
         * Throws when the vault can't be read: the run fails before the model is asked anything.
         */
        private suspend fun eventNote(): String? = event?.let { e ->
            val source = TriggerSource.entries.firstOrNull { it.name == e.source }?.noun ?: "event"
            // A row that runs has a detail only when Locus wrote what its check left out (TriggerEngine); it goes outside the markers.
            // Only before any run was recorded on it: setRun puts the run's own summary there, which isn't Locus's text.
            val ran = e.decision == TriggerDecision.FIRED.name || e.decision == TriggerDecision.TEST.name
            val locusNote = e.detail.takeIf { ran && e.conversationId == null && e.outcome == null }
            EventNote.of(source, e.payload, SecretScrubber(vault.valuesToSend()), locusNote)
        }

        /** The worker was cancelled: records how, before the cancellation goes on. */
        private suspend fun recordStop() {
            withContext(NonCancellable) {
                val reason = stopReason()
                if (recorded) {
                    // Stopped while its result went out: the run is done and recorded. Turned off or deleted, nothing
                    // retries this work, so the claim goes. Stopped by Android, WorkManager runs this work again: the
                    // marker stays, so that retry finds its run already sent and recorded and ends without sending it again.
                    // The record stays with the marker, for that retry to report.
                    if (reason == WorkInfo.STOP_REASON_CANCELLED_BY_APP || turnedOffSince(taskId, task)) releaseCancelled()
                } else if (reason == WorkInfo.STOP_REASON_CANCELLED_BY_APP || turnedOffSince(taskId, task)) {
                    // Turned off or deleted: nothing will retry this work, so the marker and the record go too.
                    tasks.recordRun(taskId, chatId, TURNED_OFF_SUMMARY, TaskRunOutcome.STOPPED)
                    eventId?.let { tasks.recordEventRun(it, chatId, TaskRunOutcome.STOPPED, TURNED_OFF_SUMMARY) }
                    releaseCancelled()
                } else {
                    // An event's run isn't run again (its retry finds the prompt sent): no "next time" for it.
                    val summary = if (eventId == null) {
                        "Stopped by Android (${stopReasonText(reason)}). It runs again at its next time; the chat has what it found so far."
                    } else {
                        "Stopped by Android (${stopReasonText(reason)}). The chat has what it found so far."
                    }
                    // Its end first, as a finished run's: the retry WorkManager runs reports it and never sends again.
                    records?.write(workId, RunReport(TaskRunOutcome.STOPPED, summary, noNews = false, conversationId = chatId))
                    tasks.recordRun(taskId, chatId, summary, TaskRunOutcome.STOPPED)
                    eventId?.let { tasks.recordEventRun(it, chatId, TaskRunOutcome.STOPPED, summary) }
                    notify(titleText(task.title, TaskRunOutcome.STOPPED), withReceipt(summary, chatId), chatId)
                    // The marker stays: WorkManager retries a stopped worker, and that retry must not send the prompt again.
                }
            }
        }

        /**
         * The run failed before its outcome was recorded: records the failure, tells the user and releases the claim. Once
         * the prompt went out, the failure is this run's end, kept for a retry like any other; before, nothing was sent
         * or paid for, and a retry (the process dying before WorkManager wrote the failure down) may send it.
         */
        private suspend fun recordFailure(e: Exception): Result {
            if (recorded) {
                // The outcome is final (#640, #647): a failure after it, such as the database refusing to release the task,
                // is logged and changes nothing. The release is tried once more; a claim that stays goes stale on its own.
                runCatching { Log.w(TAG, "The result of the run was recorded, but ending the run failed", e) }
                withContext(NonCancellable) { runCatching { release() } }
                return end
            }
            val summary = "Failed: ${e.message ?: e::class.java.simpleName}"
            if (prompted) records?.write(workId, RunReport(TaskRunOutcome.FAILED, summary, noNews = false, conversationId = chatId)) else records?.clear(workId)
            tasks.recordRun(taskId, chatId, summary, TaskRunOutcome.FAILED)
            eventId?.let { tasks.recordEventRun(it, chatId, TaskRunOutcome.FAILED, summary) }
            report(RunReport(TaskRunOutcome.FAILED, summary, noNews = false, conversationId = chatId))
            notify(titleText(task.title, TaskRunOutcome.FAILED), withReceipt(summary, chatId), chatId)
            tasks.clearMarker(taskId, workId)
            prune(taskId)
            return Result.FAILED
        }
    }

    /**
     * Tells the user about a recorded run: the notification (unless the user took over and is looking at the chat) and
     * the reach-me channels. A quiet run (no news, or a finished run of an "only proposals and failures" task) tells no one.
     */
    private suspend fun announce(
        taskTitle: String,
        mode: TaskNotify,
        outcome: TaskRunOutcome,
        summary: String,
        noNews: Boolean,
        proposed: Boolean,
        takenOver: Boolean,
        conversationId: String,
        notify: (EngineText, String, String) -> Unit,
    ) {
        if (!shouldNotify(mode, outcome, noNews, proposed)) return
        // The outcome is recorded and final: a failure here is logged and changes nothing (#640); a stop still goes through.
        try {
            if (!takenOver || !onScreen()) notify(titleText(taskTitle, outcome), withReceipt(summary, conversationId), conversationId)
            // Also to the user's reach-me channels (ntfy, Telegram, Gotify, a webhook) when any is set up, so the answer reaches their other devices.
            // A channel that fails is queued in the outbox and retried (docs/design/reach-me-channels.md, "Outbox"). Not for a run the user took over: they were there.
            // Its links follow the run's address rules there, as a notify_me's would (AgentRunner.forChannels); the chat keeps the reply as it is.
            if (!takenOver) tasks.deliver(conversationId, channelTitle(taskTitle, outcome), runner.forChannels(conversationId, summary))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "The result of the run was recorded, but telling the user failed", e) }
        }
    }

    /**
     * The task's run-chat retention, once the run is recorded and its claim released: started on the app's scope
     * ([RunRetention.pruneSoon]) and not waited for, so nothing of it runs in this worker. A stop of the worker from
     * here on finds the run recorded and the marker as it left it, and the prune's failure never fails the run.
     */
    private fun prune(taskId: String) {
        retention?.pruneSoon(taskId)
    }

    /**
     * Whether the user turned [taskId] off or deleted it while this run of [before] was going. Android below 12
     * gives no stop reason, so the task row tells: gone, or off when it was on as the run started. A Run now of a
     * task that was already off can only tell from Android's reason, or from the task being gone.
     */
    private suspend fun turnedOffSince(taskId: String, before: dev.locus.core.database.ScheduledTaskEntity): Boolean {
        val now = tasks.get(taskId) ?: return true
        return before.enabled && !now.enabled
    }

    /** [text] with the run's task receipt as one more line ("Done · 42s · ≈$0.01"), when there is one. */
    private suspend fun withReceipt(text: String, conversationId: String): String {
        val line = try {
            runner.receiptLine(conversationId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return text
        return "$text\n$line"
    }

    companion object {
        private const val TAG = "ScheduledRun"

        /**
         * The wall-clock budget: WorkManager gives a worker at most ten minutes, and this leaves time to
         * record the outcome and notify before it would be stopped.
         */
        val RUN_BUDGET: Duration = 8.minutes

        /** What a run the user took over records and, if they left Locus, notifies. */
        const val TAKEN_OVER_SUMMARY = "Stopped: you took over in the chat, so the run stopped after its last step. It runs again at its next time."

        /** A run going when the user turned its task off. */
        const val TURNED_OFF_SUMMARY = "Stopped: the task was turned off."

        /** A run Locus was closed in the middle of (the process died), recorded when its work next starts. */
        const val INTERRUPTED_SUMMARY = "Stopped: Locus was closed before the run finished. It runs again at its next time; the chat has what it found so far."

        /** [INTERRUPTED_SUMMARY] for a run an event started: an event doesn't come again, so there's no next time. */
        const val INTERRUPTED_EVENT_SUMMARY = "Stopped: Locus was closed before the run finished. The chat has what it found so far."

        /** Where Locus's note to the model starts in a run's stored prompt: after the task's own text ([prompt]). */
        internal const val RUN_NOTE = "\n\n(This is a scheduled task running in the background"

        /**
         * A run's stored prompt without the note Locus adds for the model ([prompt]), so "Repeat as a task" copies only
         * the task's own text; text without the note comes back as it is.
         */
        fun withoutRunNote(text: String): String {
            val trimmed = text.trimEnd()
            val at = trimmed.lastIndexOf(RUN_NOTE)
            return if (at < 0 || !trimmed.endsWith(")")) text else withoutRunNote(trimmed.substring(0, at))
        }

        /** Added to the prompt of a task set to "When there's news" (see [NoNews]). */
        const val NO_NEWS_INSTRUCTION = "If you found nothing the user needs to know about (nothing new, changed or to act on), still write the summary, " +
            "then end with a last line that says only ${NoNews.MARKER}; otherwise never write ${NoNews.MARKER}."

        /** A marker older than this was left by a run that died: no worker lives past ten minutes. */
        val MARKER_STALE: Duration = 15.minutes

        /** What an event's history shows: without Markdown emphasis, code and link syntax. A notification has its own ([TaskWorker]). */
        internal fun plain(markdown: String) = markdown
            .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
            .replace(Regex("[*_`#>]+"), "")
            .replace(Regex("[ \\t]+"), " ")
            .trim()
    }
}

/**
 * Whether the run proposed something in its chat since [startedAt], which makes its result notify whatever the mode.
 * Only asked when it could change the answer; a failure to read counts as proposed, so unknown means notify.
 */
private suspend fun proposedSince(
    proposals: dev.locus.core.data.needsyou.ProposalRepository?,
    mode: TaskNotify,
    outcome: TaskRunOutcome,
    conversationId: String,
    startedAt: Long,
): Boolean = if (proposals == null || outcome != TaskRunOutcome.DONE || mode == TaskNotify.ALWAYS) {
    false
} else {
    runCatching { proposals.proposedIn(conversationId, startedAt) }.getOrDefault(true)
}

/**
 * How a run ended, as the task records it, with the text that goes with it. [run] is null when it didn't finish
 * within [budget].
 */
internal fun outcomeOf(run: BackgroundRun?, budget: Duration): Pair<TaskRunOutcome, String> = when {
    run == null -> TaskRunOutcome.STOPPED to "Stopped: it took longer than ${budget.inWholeMinutes} minutes, the limit for a scheduled run. The chat has what it found so far."
    run.error != null -> TaskRunOutcome.FAILED to "Failed: ${run.error}"
    // The user sent a message or tapped Stop in the chat: it stopped at a step boundary, and their message runs there as a normal turn.
    run.takenOver -> TaskRunOutcome.STOPPED to ScheduledRun.TAKEN_OVER_SUMMARY
    // Ended without finishing (budget, step limit, a refusal): say so, not a mid-task reply as the answer.
    run.outcome == TaskOutcome.REFUSED -> TaskRunOutcome.FAILED to run.endLine.orEmpty()
    run.outcome != TaskOutcome.DONE -> TaskRunOutcome.STOPPED to run.endLine.orEmpty()
    else -> TaskRunOutcome.DONE to (run.answer ?: "Finished with no answer.")
}

/** What a run that nobody watches may do, told to the model with its prompt; a follow-up's too ([FollowUpRun]). */
internal const val UNATTENDED_RULES = "You can open and read web pages, files and connectors, but not click or type. Sending an email, adding a calendar event, " +
    "writing a file, setting a timer or alarm, playing music or getting directions isn't done now: Locus records it as a proposal the user approves later. Reply with a short plain-text " +
    "summary the user will see in a notification, including anything you proposed."

internal fun prompt(text: String, fromEvent: Boolean = false, news: Boolean = false) =
    "$text${ScheduledRun.RUN_NOTE}" +
        (if (fromEvent) ", started by the event described in the note below" else "") +
        ". $UNATTENDED_RULES" +
        (if (news) " ${ScheduledRun.NO_NEWS_INSTRUCTION}" else "") + ")"

/** The title the reach-me channels get, in English: "Weather: failed". */
internal fun channelTitle(task: String, outcome: TaskRunOutcome) = when (outcome) {
    TaskRunOutcome.DONE -> task
    TaskRunOutcome.FAILED -> "$task: failed"
    TaskRunOutcome.STOPPED -> "$task: stopped"
}

/**
 * The result notification's title, worded in the app's language when posted ([channelTitle] in English). The
 * text under it is the run's summary as recorded, which Tasks shows too, so it stays as stored.
 */
internal fun titleText(task: String, outcome: TaskRunOutcome): EngineText = when (outcome) {
    TaskRunOutcome.DONE -> EngineText.Plain(task)
    TaskRunOutcome.FAILED -> EngineText.Res(R.string.data_notif_task_failed, task)
    TaskRunOutcome.STOPPED -> EngineText.Res(R.string.data_notif_task_stopped, task)
}

/** The colour that goes with a [titleText]: one that was stopped (Android ended it, or it ran out of time) neither failed nor is done. */
internal fun lookOf(title: EngineText): NoticeLook = when ((title as? EngineText.Res)?.id) {
    R.string.data_notif_task_failed -> NoticeLook.FAILED
    R.string.data_notif_task_stopped -> NoticeLook.LOCUS
    else -> NoticeLook.DONE
}

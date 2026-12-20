package dev.locus.core.data.tasks

import androidx.work.Data
import dev.locus.core.model.TaskRunOutcome

/**
 * What one run did, as it recorded it when it ended: its [outcome], its [summary], whether it had no news
 * ([noNews], a quiet run) and the chat it ran in. [TaskWorker] returns it in its output data, so whoever started
 * the run (Run now in Tasks, another app's RUN_TASK) reports this run. The task row can't tell: a quiet run that
 * follows an unread result leaves the row as the older run wrote it (`ScheduledTaskDao.setLastRun`, #673).
 */
data class RunReport(val outcome: TaskRunOutcome, val summary: String, val noNews: Boolean, val conversationId: String) {
    /** As output data entries, the summary cut to [MAX_SUMMARY_CHARS] so the output stays under WorkManager's 10 KB. */
    fun toPairs(): Array<Pair<String, Any?>> = arrayOf(
        KEY_OUTCOME to outcome.name,
        KEY_SUMMARY to summary.take(MAX_SUMMARY_CHARS),
        KEY_NO_NEWS to noNews,
        KEY_CHAT to conversationId,
    )

    companion object {
        const val KEY_OUTCOME = "run_outcome"
        const val KEY_SUMMARY = "run_summary"
        const val KEY_NO_NEWS = "run_no_news"
        const val KEY_CHAT = "run_chat"

        /** Data holds at most 10,240 bytes; a string's character takes up to 3 of them. */
        const val MAX_SUMMARY_CHARS = 2_000

        /** The report in a worker's [data]; null when it has none (a run that didn't happen, or work from before this existed). */
        fun from(data: Data): RunReport? {
            val outcome = data.getString(KEY_OUTCOME)?.let { name -> TaskRunOutcome.entries.firstOrNull { it.name == name } }
            val chat = data.getString(KEY_CHAT)
            return if (outcome == null || chat == null) null else RunReport(outcome, data.getString(KEY_SUMMARY).orEmpty(), data.getBoolean(KEY_NO_NEWS, false), chat)
        }
    }
}

/**
 * Where a Run now stands, with the [report] its worker returned once it ended (null while it waits or runs, or when it
 * returned none). [enqueueFailed]: WorkManager couldn't enqueue it, so nothing ran for it and the task row is never this
 * request's.
 */
data class RunNowState(val status: RunNowStatus, val report: RunReport? = null, val enqueueFailed: Boolean = false)

/**
 * A Run now asked for: [taskId]'s unique run-now work, and the request enqueued for it ([id]). With KEEP, a request
 * made while a run was already waiting or running is dropped, and that run answers it.
 */
data class RunNowRequest(val taskId: String, val id: java.util.UUID)

/**
 * What [TaskWorker] returns for a run that ended as [result] having reported [report]: whether the work succeeded, and
 * its output data. A SKIPPED run with a report was a retry of this same work that found its run already sent (Android
 * stopped it, or the process died): it is reported as what that run recorded, not as skipped, which means another
 * run held the task.
 */
internal fun workerOutput(result: ScheduledRun.Result, report: RunReport?): Pair<Boolean, Data> {
    val ended = when {
        result != ScheduledRun.Result.SKIPPED || report == null -> result
        report.outcome == TaskRunOutcome.DONE -> ScheduledRun.Result.DONE
        else -> ScheduledRun.Result.FAILED
    }
    return (ended != ScheduledRun.Result.FAILED) to androidx.work.workDataOf(TaskWorker.KEY_RESULT to ended.name, *report?.toPairs().orEmpty())
}

/** A run-now work's state, from its WorkManager [state] and [output], with its report once it finished. */
internal fun runNowState(state: androidx.work.WorkInfo.State, output: Data): RunNowState? =
    runNowStatus(state, output.getString(TaskWorker.KEY_RESULT))?.let { RunNowState(it, if (state.isFinished) RunReport.from(output) else null) }

/**
 * The finished work in [infos] (the run-now unique work as it stands) that answers request [ours]; null while it hasn't
 * ended. WorkManager enqueues in the background, so until [landed] (the enqueue is done) the list can still be the run
 * before, finished, with its own report: only [ours] counts then. Once landed, a list without [ours] means KEEP left
 * the run that was already waiting or running in its place, and that one answers.
 */
internal fun runNowEnd(infos: List<androidx.work.WorkInfo>, ours: java.util.UUID, landed: Boolean): androidx.work.WorkInfo? {
    val answer = infos.firstOrNull { it.id == ours } ?: infos.lastOrNull()?.takeIf { landed }
    return answer?.takeIf { it.state.isFinished }
}

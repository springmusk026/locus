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

/** Where a Run now stands, with the [report] its worker returned once it ended (null while it waits or runs, or when it returned none). */
data class RunNowState(val status: RunNowStatus, val report: RunReport? = null)

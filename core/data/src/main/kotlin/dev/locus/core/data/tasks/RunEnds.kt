package dev.locus.core.data.tasks

import dev.locus.core.linux.EngineText
import dev.locus.core.model.TaskRunOutcome

/**
 * How [ScheduledRun] closes a run whose own worker didn't: one the process died in, found by a retry of its work or
 * by a run that takes its stale claim over, and what a retry of the same occurrence reports without sending anything
 * ([retried]). Apart from [ScheduledRun] so each stays small.
 */
internal class RunEnds(private val tasks: TaskRepository, private val records: RunRecords?) {
    /**
     * What a retry of work [workId] finds before anything else: WorkManager ran the same occurrence again (its attempt
     * is 1 or more), after Android stopped it or the process died, maybe after the worker returned and before
     * WorkManager wrote that down. Null when this work recorded nothing of a run: nothing was sent, and the retry starts
     * as any run does.
     *
     * Otherwise the prompt went out once and never goes out again, and the retry is answered with what that run was:
     * - **Its end was recorded:** that end. It is completed on the task row and the event only while the task's marker
     *   is still this work's; without it, a newer run may have recorded since, and nothing is written over it.
     * - **Only its prompt was:** with the marker still this work's, the run is closed as interrupted, as before. With
     *   the marker gone or another's, a run that took the claim over as stale has closed it already: it is reported as
     *   interrupted and nothing is written.
     *
     * The marker is released when it is this work's.
     */
    suspend fun retried(taskId: String, title: String, workId: String, fromEvent: Boolean, notify: (EngineText, String, String) -> Unit): RunReport? {
        val chat = records?.sentChat(workId) ?: return null
        return tasks.closing(taskId) { close(taskId, title, workId, chat, fromEvent, notify) }
    }

    /** [retried] for a run that sent its prompt in [chat], under the task's lock: no run takes the task over meanwhile. */
    private suspend fun close(taskId: String, title: String, workId: String, chat: String, fromEvent: Boolean, notify: (EngineText, String, String) -> Unit): RunReport {
        val ours = tasks.marker(taskId)?.takeIf { it.workId == workId }
        val end = records?.read(workId)
        val report = when {
            end != null -> end.also { if (ours != null) completeRecorded(taskId, ours) }
            ours != null -> closeInterrupted(taskId, title, ours, notify)
            else -> null
        } ?: RunReport(TaskRunOutcome.STOPPED, if (fromEvent) ScheduledRun.INTERRUPTED_EVENT_SUMMARY else ScheduledRun.INTERRUPTED_SUMMARY, noNews = false, conversationId = chat)
        if (ours != null) tasks.clearMarker(taskId, workId)
        return report
    }

    /**
     * Records a run whose prompt went out but whose end was never recorded (the process died), and tells the user. A
     * run an event started gets its outcome on the event too, so the trigger's history doesn't say Running forever,
     * and its words don't promise a next time: an event doesn't come again (#564). Returns what the run ended as, the
     * recorded end or the interruption recorded now; null when the task is gone.
     */
    suspend fun closeInterrupted(taskId: String, title: String, marker: RunMarker, notify: ((EngineText, String, String) -> Unit)?): RunReport? {
        val event = tasks.openEventRun(marker.conversationId)
        val task = tasks.get(taskId)
        if (task?.lastConversationId == marker.conversationId) {
            // The run's end was recorded on the task, and the process died before it reached the event: the event gets it.
            val ended = task.lastOutcome?.let { o -> TaskRunOutcome.entries.firstOrNull { it.name == o } } ?: TaskRunOutcome.STOPPED
            event?.let { tasks.recordEventRun(it.id, marker.conversationId, ended, task.lastSummary) }
            return RunReport(ended, task.lastSummary.orEmpty(), task.lastNoNews, marker.conversationId)
        }
        event?.let { tasks.recordEventRun(it.id, marker.conversationId, TaskRunOutcome.STOPPED, ScheduledRun.INTERRUPTED_EVENT_SUMMARY) }
        return task?.let {
            val summary = if (event != null) ScheduledRun.INTERRUPTED_EVENT_SUMMARY else ScheduledRun.INTERRUPTED_SUMMARY
            tasks.recordRun(taskId, marker.conversationId, summary, TaskRunOutcome.STOPPED)
            notify?.invoke(titleText(title, TaskRunOutcome.STOPPED), summary, marker.conversationId)
            RunReport(TaskRunOutcome.STOPPED, summary, noNews = false, conversationId = marker.conversationId)
        }
    }

    /**
     * What the run of [marker] recorded ([RunRecords], for the marker's own chat), made sure to be on its task row and
     * its event too: the process may have died after the record and before them. Null when it has no record (it never
     * got that far, or there are no records). A row that already names the run's chat has it, so nothing is written
     * again (that would move its time and make a seen result unread); otherwise [TaskRepository.recordRun] writes it
     * as the run did, a quiet one leaving an unread older result in place. Only an event still without an outcome
     * gets it. Nothing is notified: the run's own notification is lost with the process, as it was before. Used by a
     * retry of the same work and by a run that takes the task over from it as stale. Only ever called with the task's
     * marker as it is now: a run that no longer holds it may have been followed by a newer one.
     */
    suspend fun completeRecorded(taskId: String, marker: RunMarker): RunReport? {
        val end = records?.read(marker.workId)?.takeIf { it.conversationId == marker.conversationId } ?: return null
        val task = tasks.get(taskId)
        if (task != null) {
            if (task.lastConversationId != end.conversationId) tasks.recordRun(taskId, end.conversationId, end.summary, end.outcome, noNews = end.noNews)
            tasks.openEventRun(end.conversationId)?.let { tasks.recordEventRun(it.id, end.conversationId, end.outcome, ScheduledRun.plain(end.summary)) }
        }
        return end
    }
}

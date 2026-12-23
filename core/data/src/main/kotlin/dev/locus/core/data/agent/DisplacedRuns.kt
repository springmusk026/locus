package dev.locus.core.data.agent

import kotlinx.coroutines.Job
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs and holds a parked approval restored at startup took the chat's slot from (#857, docs/design/approvals-waiting.md,
 * "Parked approvals"). They were started while Locus was starting (a Send, Continue, Rewind) and still waited for
 * startup recovery, so none of them had done anything yet. The card wins, as it would have had it been back first: such
 * a job runs nothing, stores nothing in the transcript and frees nothing of the chat's, since the slot is the hold's now.
 * What the user typed is queued instead ([AgentRunner]'s `requeueDisplaced`).
 *
 * Marked under the runner's slot lock in the same step that hands the slot to the hold, so a job never finds the slot
 * gone without the mark.
 */
internal class DisplacedRuns {
    private val jobs: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    /** [job] no longer holds its chat: a restored parked approval took it. */
    fun displace(job: Job) {
        jobs += job
    }

    /** Whether a restored parked approval took [job]'s chat from it. */
    fun taken(job: Job): Boolean = job in jobs

    /** [job] has ended; true when it had been displaced. */
    fun forget(job: Job): Boolean = jobs.remove(job)
}

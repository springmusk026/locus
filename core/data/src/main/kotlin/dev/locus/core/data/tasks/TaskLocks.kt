package dev.locus.core.data.tasks

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * One lock per task, held by [TaskRepository] around everything that reads a task's row and then changes its schedule:
 * an edit, a pause, a delete, a restore's cancel and reschedule, a run's hand-off to its next one and the start-up
 * repair. Without it, a run ending as the user saved a new time could look at the old slot, then enqueue its next run
 * over the user's (docs/design/scheduled-runs.md). Not re-entrant: a section never takes a lock it holds, and never
 * waits for a run while holding one.
 */
internal class TaskLocks {
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun <T> withLock(taskId: String, body: suspend () -> T): T = of(taskId).withLock { body() }

    /** Runs [body] holding the locks of all of [taskIds], taken in one order so two such calls can't wait on each other. */
    suspend fun <T> withAll(taskIds: Collection<String>, body: suspend () -> T): T {
        val held = ArrayList<Mutex>(taskIds.size)
        try {
            for (id in taskIds.toSortedSet()) {
                val lock = of(id)
                lock.lock()
                held += lock
            }
            return body()
        } finally {
            held.asReversed().forEach { it.unlock() }
        }
    }

    private fun of(taskId: String): Mutex = locks.computeIfAbsent(taskId) { Mutex() }
}

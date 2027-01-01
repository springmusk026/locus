package dev.locus.core.testing

import dev.locus.core.data.tasks.FollowUpWork

/** WorkManager for follow-ups, in memory: how long each waits for its run. */
class FakeFollowUpWork : FollowUpWork {
    val waiting = linkedMapOf<String, Long>()

    override fun schedule(id: String, delayMillis: Long, keep: Boolean) {
        if (!keep || id !in waiting) waiting[id] = delayMillis
    }

    override fun cancel(id: String) {
        waiting.remove(id)
    }
}

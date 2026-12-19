package dev.locus.core.testing

import dev.locus.core.data.outbox.OutboxWork

/** The reach-me outbox's WorkManager side, in memory: when each run was asked for, latest last, and whether it was dropped. */
class FakeOutboxWork : OutboxWork {
    val scheduled = java.util.concurrent.CopyOnWriteArrayList<Long>()

    /** When the worker would run next; null when it was never scheduled, or cancelled since. */
    @Volatile var next: Long? = null
        private set

    override fun schedule(atMillis: Long) {
        scheduled += atMillis
        next = atMillis
    }

    override fun cancel() {
        next = null
    }
}

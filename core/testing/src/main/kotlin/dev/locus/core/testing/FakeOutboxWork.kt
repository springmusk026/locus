package dev.locus.core.testing

import dev.locus.core.data.outbox.OutboxWork

/** The reach-me outbox's WorkManager side, in memory: when each run was asked for, latest last. */
class FakeOutboxWork : OutboxWork {
    val scheduled = java.util.concurrent.CopyOnWriteArrayList<Long>()

    /** When the worker would run next; null when it was never scheduled. */
    val next: Long? get() = scheduled.lastOrNull()

    override fun schedule(atMillis: Long) {
        scheduled += atMillis
    }
}

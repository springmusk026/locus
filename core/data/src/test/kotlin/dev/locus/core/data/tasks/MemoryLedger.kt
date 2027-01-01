package dev.locus.core.data.tasks

import dev.locus.core.data.agent.WakeLockLedgerStore

/** The wake-lock ledger in memory. */
internal class MemoryLedger : WakeLockLedgerStore {
    var text = ""
    var pending = ""
    override fun read() = text
    override fun readPending() = pending
    override fun write(value: String, pending: String) {
        text = value
        this.pending = pending
    }
}

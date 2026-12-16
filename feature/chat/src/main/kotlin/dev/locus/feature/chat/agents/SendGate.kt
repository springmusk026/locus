package dev.locus.feature.chat.agents

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Lets one send run at a time (its files copied or uploaded, then the prompt): [offer] takes [work] and is busy from
 * that moment, so a second Send while the first is still uploading is refused (its text stays in the box) rather than
 * racing it, going out first, or being dropped by the busy session.
 */
internal class SendGate(private val scope: CoroutineScope) {
    private var job: Job? = null

    /** True while a send is running. */
    val busy: Boolean get() = job?.isActive == true

    /** Runs [work] unless a send is already running; false when refused. */
    fun offer(work: suspend () -> Unit): Boolean {
        if (busy) return false
        job = scope.launch {
            // A failed upload ends the send (the dock's notice says why); the gate opens again either way.
            runCatching { work() }.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        }
        return true
    }
}

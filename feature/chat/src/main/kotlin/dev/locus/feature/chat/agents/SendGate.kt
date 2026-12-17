package dev.locus.feature.chat.agents

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Sends in the order they were made (each one's files copied or uploaded, then the prompt or the queue): [offer]
 * takes [work] at once and runs it after the sends before it, so a second Send while the first still uploads goes
 * second, never first, and is never dropped. A send that fails doesn't hold the ones after it.
 */
internal class SendGate(private val scope: CoroutineScope) {
    private var last: Job? = null

    /** True while a send is running or waiting its turn. */
    val busy: Boolean get() = last?.isActive == true

    /** Runs [work] after the sends taken before it. */
    fun offer(work: suspend () -> Unit) {
        val before = last
        last = scope.launch {
            before?.join()
            // A failed upload ends that send (the dock's notice says why); the next one goes either way.
            runCatching { work() }.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        }
    }
}

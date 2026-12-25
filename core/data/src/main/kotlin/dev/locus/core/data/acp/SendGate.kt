package dev.locus.core.data.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Sends in the order they were made (each one's files copied or uploaded, then the prompt or the queue): [offer]
 * takes [work] at once and runs it after the sends before it, so a second Send while the first still uploads goes
 * second, never first, and is never dropped. A send that fails doesn't hold the ones after it. It belongs to the chat's
 * session, not its screen: leaving the chat while a file uploads neither drops the message nor lets a later one overtake it.
 */
class SendGate(private val scope: CoroutineScope) {
    @Volatile private var last: Job? = null

    /** Files a send had to leave out, until the chat's screen has taken them to say so (it may have been closed meanwhile). */
    val leftOut = MutableStateFlow<List<AttachResult.Failed>>(emptyList())

    /** True while a send is running or waiting its turn. */
    val busy: Boolean get() = last?.isActive == true

    /** Returns once no send is running or waiting. */
    suspend fun idle() {
        while (true) last?.takeIf { it.isActive }?.join() ?: return
    }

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

/** Something was written to the agent: a message sent, or on its way (its files uploading, queued for a sign-in, or being sent). */
internal val ExternalAgentSession.written: Boolean get() = sends.busy || state.value.sentSomething

/** The chat's screen closed: a message whose files are still being copied or uploaded goes first, then [ExternalAgentSession.leaving]. */
internal suspend fun ExternalAgentSession.leaveOnceSent() {
    sends.idle()
    leaving()
}

package dev.locus.core.data.acp

import dev.locus.core.model.Part
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Sends in the order they were made (each one's files copied or uploaded, then the prompt or the queue): [offer]
 * takes [work] at once and runs it after the sends before it, so a second Send while the first still uploads goes
 * second, never first, and is never dropped. A send that fails doesn't hold the ones after it. It belongs to the chat's
 * session, not its screen: leaving the chat while a file uploads neither drops the message nor lets a later one overtake it.
 * While files go, and until the agent is done with their message ([settled]), [hold] keeps Locus in the foreground: the box
 * is empty by then, so a process Android ended would take the message with it.
 */
class SendGate(parent: CoroutineScope, private val hold: (Boolean) -> Unit = {}, private val settled: suspend () -> Unit = {}) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    @Volatile private var last: Job? = null

    /** How often the chat went on in another one ([wentOn]), and how often it had when the send running now was made. */
    @Volatile private var moves = 0
    @Volatile private var madeAt: Int? = null

    /** The chat went on in another one: a send made before that and still uploading isn't for the agent here any more ([late]). */
    fun wentOn() {
        moves++
    }

    /** The send running now was made before the chat went on elsewhere. */
    val late: Boolean get() = madeAt?.let { it != moves } == true

    /** Files a send had to leave out, until the chat's screen has taken them to say so (it may have been closed meanwhile). */
    val leftOut = MutableStateFlow<List<AttachResult.Failed>>(emptyList())

    private val _file = MutableStateFlow<String?>(null)

    /** The file being copied or uploaded now ([files]), by name; null while none is. */
    val file: StateFlow<String?> = _file.asStateFlow()

    /** The files of the send running now: what ends it, and what gives its message back. */
    private class Files(val send: Job, val giveBack: () -> Unit)

    private var going: Files? = null

    /** What a stopped send had attached, until the chat's screen has taken it for the box ([stopFiles]). */
    val returned = MutableStateFlow<List<Part.Attachment>>(emptyList())

    /**
     * Copies or uploads the files of the send running now, in [work], which names each file as it starts. While it runs
     * [stopFiles] ends the send and calls [giveBack]; once this has returned it can't any more. Called, like [stopFiles],
     * on the main thread, so a message is either given back or sent, never both.
     */
    suspend fun <T> files(giveBack: () -> Unit, work: suspend (onFile: (String) -> Unit) -> T): T {
        val mine = Files(currentCoroutineContext().job, giveBack)
        synchronized(this) { going = mine }
        try {
            return work { name -> synchronized(this) { if (going === mine) _file.value = name } }
        } finally {
            done(mine)
        }
    }

    /** Stops the files going now: their message isn't sent, and goes back where it came from. The sends after it go on. */
    fun stopFiles() {
        val stopped = synchronized(this) { going } ?: return
        done(stopped)
        stopped.giveBack()
        stopped.send.cancel(CancellationException("The user stopped the files."))
    }

    private fun done(files: Files) = synchronized(this) {
        if (going === files) {
            going = null
            _file.value = null
        }
    }

    /** True while a send is running or waiting its turn. */
    val busy: Boolean get() = last?.isActive == true

    /** Returns once no send is running or waiting. */
    suspend fun idle() {
        while (true) last?.takeIf { it.isActive }?.join() ?: return
    }

    /** The chat goes: nothing more is sent, neither the send that runs nor the ones after it. */
    fun stop() = scope.cancel()

    /** Runs [work] after the sends taken before it; [files]: it has some to copy or upload first. */
    fun offer(files: Boolean = false, work: suspend () -> Unit) {
        val before = last
        val made = moves
        val send = scope.launch {
            before?.join()
            madeAt = made
            // A failed upload ends that send (the dock's notice says why); the next one goes either way.
            runCatching { work() }.also { madeAt = null }.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        }
        last = send
        if (files) holdFor(send)
    }

    private fun holdFor(send: Job) {
        hold(true)
        // ATOMIC: let go also when the session ends right now.
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                send.join()
                settled()
            } finally {
                hold(false)
            }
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

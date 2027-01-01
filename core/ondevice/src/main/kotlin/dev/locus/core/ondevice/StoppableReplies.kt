package dev.locus.core.ondevice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * On-device replies that end at Stop even when the engine doesn't (docs/design/ondevice-silence.md, "A call that never
 * returns"). Nothing can end a native call from outside, so after [LET_GO_AFTER] Stop leaves it behind: the chat is free,
 * the engine stays taken, and a later reply is refused with the reason instead of waiting for ever. A call that returns
 * after all frees the engine as usual.
 *
 * The replies run in [scope], so none of them keeps its chat's run from ending. [loading] is true while a model loads,
 * which takes its time and can't be stopped; [onLeft] is told that a reply was left behind.
 */
internal class StoppableReplies(private val scope: CoroutineScope, private val loading: Flow<Boolean>, private val onLeft: () -> Unit) {
    /** A stopped reply has held the engine for [STUCK_AFTER]. One that waits for the engine can't get its turn then. */
    private val stuck = MutableStateFlow(false)

    fun <T> of(reply: Flow<T>): Flow<T> = flow {
        if (stuck.value) throw OnDeviceRefusals.notResponding()
        val events = Channel<T>(Channel.BUFFERED)
        // The failure comes back as a value, so the collector gets the engine's own exception.
        val job = scope.async(currentCoroutineContext().minusKey(Job)) {
            runCatching { reply.collect(events::send) }.also { events.close() }
        }
        // Not on the engine's own thread, which the hanging call may be blocking.
        val refusal = scope.launch {
            stuck.first { it }
            events.close(OnDeviceRefusals.notResponding())
        }
        try {
            for (event in events) emit(event)
            job.await().getOrThrow()
        } finally {
            refusal.cancel()
            if (!job.isCompleted) letGo(job)
        }
    }

    private suspend fun letGo(reply: Job) = withContext(NonCancellable) {
        reply.cancel()
        if (stuck.value || withTimeoutOrNull(LET_GO_AFTER) { reply.join() } == null) {
            onLeft()
            scope.launch { watch(reply) }
        }
    }

    private suspend fun watch(left: Job) {
        loading.first { !it }
        if (withTimeoutOrNull(STUCK_AFTER) { left.join() } != null) return
        stuck.value = true
        left.join()
        stuck.value = false
    }

    companion object {
        /** How long Stop waits for the engine, which lets go within a step of the model unless it hangs or reads a long prompt. */
        val LET_GO_AFTER: Duration = 5.seconds

        /** A stopped engine may still be reading the prompt, so it gets as long as a silent one does. */
        val STUCK_AFTER: Duration = FirstTokenWatch.SILENT_AFTER
    }
}

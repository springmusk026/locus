package dev.locus.core.ondevice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A chat's reply an on-device model is on: [modelId] is the model serving it, which the chat's saved pick may not be. */
data class ServedReply(val chatId: String, val modelId: String)

/**
 * Notices an on-device reply that has shown nothing for [SILENT_AFTER], so its chat can say so
 * (docs/design/ondevice-silence.md). It only tells: nothing is ever stopped from here. One reply runs at a time (the
 * engines' lock), so there is one wait. It runs on [scope], never on the engine's own thread, which a silent native
 * call may be blocking.
 *
 * It goes by what the engines hand over, not by tokens: both write a tool call to its end before they hand over any of
 * it, so a reply that starts with a long call counts as silent while it is being written.
 */
class FirstTokenWatch(private val scope: CoroutineScope) {
    private val _silent = MutableStateFlow<ServedReply?>(null)

    /** The reply that has been silent too long; null once it shows something or ends. */
    val silent: StateFlow<ServedReply?> = _silent.asStateFlow()

    private var timer: Job? = null

    /** Which wait is on; a timer that fires as its wait ends finds another number and says nothing. */
    private var wait = 0

    /**
     * The model is loaded and starts on [reply]. Null for a request no chat shows as its reply (a summary, a
     * helper, a scheduled run), which isn't watched.
     */
    @Synchronized
    fun started(reply: ServedReply?, after: Duration = SILENT_AFTER) {
        over()
        if (reply == null) return
        val mine = wait
        timer = scope.launch {
            delay(after)
            tell(mine, reply)
        }
    }

    /** The engine handed something over, or the reply ended (finished, failed or stopped). */
    @Synchronized
    fun over() {
        wait++
        timer?.cancel()
        timer = null
        _silent.value = null
    }

    @Synchronized
    private fun tell(from: Int, reply: ServedReply) {
        if (from == wait) _silent.value = reply
    }

    companion object {
        /**
         * How long a loaded model may be silent before its chat says so. Before the first token the phone reads the
         * prompt, so the wait is the prompt's tokens over the prefill speed. Google's slowest Android figure (Gemma 4
         * E4B on an S26 Ultra's CPU: 195 tokens/s) reads the whole [ON_DEVICE_CONTEXT_TOKENS] window in 84 seconds.
         * A slower phone on a long chat, or a long tool call, can pass it and still be fine, which the notice says.
         * https://developers.google.com/edge/litert-lm/models/gemma-4, read 2026-12-27.
         */
        val SILENT_AFTER: Duration = 90.seconds
    }
}

/**
 * One reply on a loaded model, for both engines: [load] first (minutes, for a big model on a slow phone), and only then
 * does [watch] count the wait of [served] and the status say busy; both end with [block], however it ends.
 */
internal suspend fun <E, T> EngineStatusTracker.reply(watch: FirstTokenWatch, served: ServedReply?, load: suspend () -> E, block: suspend (E) -> T): T {
    val engine = load()
    busy(true)
    watch.started(served)
    try {
        return block(engine)
    } finally {
        watch.over()
        busy(false)
    }
}

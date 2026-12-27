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

/**
 * Notices an on-device reply that has produced nothing for [SILENT_AFTER], so its chat can say so
 * (docs/design/ondevice-silence.md). It only tells: nothing is ever stopped from here. One reply runs at a time (the
 * engines' lock), so there is one wait. It runs on [scope], never on the engine's own thread, which a silent native
 * call may be blocking.
 */
class FirstTokenWatch(private val scope: CoroutineScope) {
    private val _silentChat = MutableStateFlow<String?>(null)

    /** The chat whose reply has been silent too long; null once it says something or ends. */
    val silentChat: StateFlow<String?> = _silentChat.asStateFlow()

    private var timer: Job? = null

    /** Which wait is on; a timer that fires as its wait ends finds another number and says nothing. */
    private var wait = 0

    /**
     * The model is loaded and starts on [chatId]'s reply. Null for a request no chat shows as its reply (a summary, a
     * helper, a scheduled run), which isn't watched.
     */
    @Synchronized
    fun started(chatId: String?, after: Duration = SILENT_AFTER) {
        over()
        if (chatId == null) return
        val mine = wait
        timer = scope.launch {
            delay(after)
            tell(mine, chatId)
        }
    }

    /** The model produced something, or the reply ended (finished, failed or stopped). */
    @Synchronized
    fun over() {
        wait++
        timer?.cancel()
        timer = null
        _silentChat.value = null
    }

    @Synchronized
    private fun tell(from: Int, chatId: String) {
        if (from == wait) _silentChat.value = chatId
    }

    companion object {
        /**
         * How long a loaded model may be silent before its chat says so. Before the first token the phone reads the
         * prompt, so the wait is the prompt's tokens over the prefill speed. Google's slowest Android figure (Gemma 4
         * E4B on an S26 Ultra's CPU: 195 tokens/s) reads the whole [ON_DEVICE_CONTEXT_TOKENS] window in 84 seconds.
         * Slower phones can pass it on a long chat and still be fine, which the notice says.
         * https://developers.google.com/edge/litert-lm/models/gemma-4, read 2026-12-27.
         */
        val SILENT_AFTER: Duration = 90.seconds
    }
}

/**
 * One reply on a loaded model, for both engines: [load] first (minutes, for a big model on a slow phone), and only then
 * does [watch] count [chatId]'s wait and the status say busy; both end with [block], however it ends.
 */
internal suspend fun <E, T> EngineStatusTracker.reply(watch: FirstTokenWatch, chatId: String?, load: suspend () -> E, block: suspend (E) -> T): T {
    val engine = load()
    busy(true)
    watch.started(chatId)
    try {
        return block(engine)
    } finally {
        watch.over()
        busy(false)
    }
}

package dev.locus.feature.chat.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Dictation's turn at the microphone, in the whole app: it gives way ([giveWay]) to voice mode, to a reply read aloud,
 * to dictation in another message box and to another text in the same box (an edit), whichever screen they are on.
 * Main thread only.
 */
internal object MicTurn {
    private var stop: (() -> Unit)? = null
    private val _dictating = MutableStateFlow(false)

    /** Dictation listens now: a reply being read aloud would end up in the box. */
    val dictating: StateFlow<Boolean> = _dictating

    /** Dictation begins to listen; [stop] ends it and lets go ([release]). */
    fun take(stop: () -> Unit) {
        giveWay()
        this.stop = stop
        _dictating.value = true
    }

    fun release() {
        stop = null
        _dictating.value = false
    }

    /** Ends dictation, its words kept; nothing when none is on. */
    fun giveWay() {
        stop?.invoke()
    }
}

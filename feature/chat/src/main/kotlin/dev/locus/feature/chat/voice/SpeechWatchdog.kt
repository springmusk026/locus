package dev.locus.feature.chat.voice

import android.os.Handler
import android.os.Looper

/**
 * Notices that the phone's speech engine died after it took a text (docs/design/voice-mode.md, "Exiting and pausing"):
 * Android then calls no listener, neither done nor error, so whoever waits for one would wait for ever.
 *
 * It asks the engine every [LOOK_MS] whether it is speaking. One "no" means little (there may be a gap between two
 * chunks, or a voice that is still loading), so the engine is dead only after several in a row with no callback in
 * between. Looks are counted, not time: a phone that slept, or a busy main thread, can't add up to a dead engine.
 * Main thread only.
 */
internal class SpeechWatchdog(private val main: Handler = Handler(Looper.getMainLooper())) {
    private var look: Runnable? = null
    private var silent = 0
    private var limit = LOOKS_BEFORE_START

    /** Watches the text an engine just took, instead of any before it. [dead] is called at most once, and ends the watch. */
    fun watch(isSpeaking: () -> Boolean, dead: () -> Unit) {
        stop()
        silent = 0
        limit = LOOKS_BEFORE_START
        val next = object : Runnable {
            override fun run() {
                // Stopped while this look was already on its way.
                if (look !== this) return
                silent = if (runCatching(isSpeaking).getOrDefault(false)) 0 else silent + 1
                if (silent < limit) {
                    main.postDelayed(this, LOOK_MS)
                } else {
                    stop()
                    dead()
                }
            }
        }
        look = next
        main.postDelayed(next, LOOK_MS)
    }

    /** The engine called back about the text: it is alive, and it has started speaking. */
    fun heard() {
        silent = 0
        limit = LOOKS_AFTER_START
    }

    /** The text was said, failed or was stopped. */
    fun stop() {
        look?.let(main::removeCallbacks)
        look = null
    }

    internal companion object {
        const val LOOK_MS = 1_250L

        /** 3.75 to 5 s of silence, once it has spoken. */
        const val LOOKS_AFTER_START = 4

        /** 15 s before its first word: a voice may have to load. */
        const val LOOKS_BEFORE_START = 12
    }
}

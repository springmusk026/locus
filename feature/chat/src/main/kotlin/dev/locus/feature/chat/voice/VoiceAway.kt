package dev.locus.feature.chat.voice

/**
 * Locus left the screen while a call had voice mode paused (docs/design/voice-mode.md, "Exiting and pausing"): often it
 * is the call's own screen, so voice mode goes on when Locus is back soon after the call. Opened again later than that,
 * the microphone doesn't turn on by itself.
 */
internal class VoiceAway(private val now: () -> Long) {
    private var left = false
    private var endedAt: Long? = null

    /** Locus left the screen during the call. */
    fun left() {
        left = true
    }

    /** Locus is in front again while the call goes on. */
    fun back() {
        left = false
    }

    /** The call ended, and Locus isn't in front. */
    fun callEnded() {
        if (left && endedAt == null) endedAt = now()
    }

    /** Locus was left, and the call ended too long ago to go on by itself. */
    val tooLong: Boolean get() = endedAt?.let { now() - it > BACK_MS } ?: false

    fun reset() {
        left = false
        endedAt = null
    }

    private companion object {
        /** From the call's end to its screen closing and Locus being in front. */
        const val BACK_MS = 10_000L
    }
}

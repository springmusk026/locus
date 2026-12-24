package dev.locus.feature.chat.voice

/**
 * Tells a leaving that Locus caused, by asking Clock for a timer or an alarm, from one the person chose
 * (docs/design/voice-mode.md, "Exiting and pausing"). Some clock apps show their own screen although they were asked
 * not to; Locus is then off screen without anyone having left voice mode, so it listens again once Locus is back in
 * front, as it does behind any other app, instead of waiting for a tap.
 */
internal class VoiceClock(private val now: () -> Long) {
    private var seen: String? = null
    private var askedAt: Long? = null
    private var backAt: Long? = null

    /** The chat's latest request to Clock is [key]; whether it's a new one. One already there when voice mode [started] isn't. */
    fun asked(key: String?, started: Boolean): Boolean {
        val fresh = started && key != null && key != seen
        seen = key
        if (fresh) askedAt = now()
        return fresh
    }

    /** Locus came back in front. */
    fun back() {
        backAt = now()
    }

    /** Locus leaves the screen now: whether Clock, asked a moment ago, is what covers it. */
    val covers: Boolean get() = askedAt.within(COVER_MS)

    /**
     * A request turned up while voice mode was paused for having left: whether it is why. The chat isn't read off
     * screen, so it can also turn up just after Locus came back; later than that, the person was back already.
     */
    fun explains(front: Boolean): Boolean = !front || backAt.within(BACK_MS)

    private fun Long?.within(ms: Long): Boolean = this != null && now() - this <= ms

    private companion object {
        /** From asking Clock to its screen covering Locus. */
        const val COVER_MS = 5_000L

        /** From coming back to the chat being read again. */
        const val BACK_MS = 2_000L
    }
}

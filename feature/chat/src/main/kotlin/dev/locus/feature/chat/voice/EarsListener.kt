package dev.locus.feature.chat.voice

/**
 * Who gets what [SystemEars] hears: voice mode ([VoiceSession]) or dictation in the message box. Always called on the
 * main thread. A session ends with exactly one of [heard], [heardEnd] and [hearFailed], unless it was cancelled.
 */
internal interface EarsListener {
    /** Someone started to talk. Not every recognizer says so. */
    fun heardSpeech() = Unit

    /** The microphone's level, 0–1. Not every recognizer gives it. */
    fun heardLevel(level: Float) = Unit

    /** What is being said, as far as it is recognized; it can still change. */
    fun heardPartial(text: String)

    /** A final part; the recognizer goes on listening ([VoiceEars.listen], patient). */
    fun heardSegment(text: String)

    /** The end of a session that gave its words in parts. */
    fun heardEnd()

    /** The session ended with [text]: all it heard. */
    fun heard(text: String)

    /** The session ended without words. */
    fun hearFailed(error: HearError)
}

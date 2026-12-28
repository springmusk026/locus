package dev.locus.feature.chat

import android.speech.tts.TextToSpeech

/**
 * The one place Locus hands text to the system's voice (docs/design/voice-mode.md, "What is never said"): voice mode
 * (SystemMouth) and Read aloud ([ReadAloud]) both speak through [say], and a test fails if anything else calls
 * [TextToSpeech.speak] or [TextToSpeech.synthesizeToFile].
 */
internal object SpeechOut {

    /**
     * Says [text] on [engine]. The whole text is cleaned first ([SpeechSecrets], credentials said as [secret]), so a key
     * that a chunk boundary would cut in two, or a password whose name ends one chunk, is gone before the cut. Then
     * it is cut into chunks the engine takes ([SpeechText.chunks]) and queued as `"$prefix-0"`, `"$prefix-1"`, …, the
     * first replacing whatever was being said. Nothing to say is a pause (" "), so its end still comes. [beforeQueue] gets
     * the last chunk's id before anything is queued, so that end can't come first. False when the engine didn't take a
     * chunk, as when its process has ended: it calls no listener then, and has to be made anew.
     */
    fun say(engine: TextToSpeech, text: String, secret: String, prefix: String, beforeQueue: (String) -> Unit = {}): Boolean {
        val clean = SpeechSecrets.clean(text, secret)
        val chunks = SpeechText.chunks(clean, MAX).ifEmpty { listOf(" ") }
        beforeQueue("$prefix-${chunks.lastIndex}")
        return queue(engine, chunks, prefix)
    }

    /** Queues [pieces] of a [SpokenText], which was cleaned whole, as [say] does its chunks. */
    fun say(engine: TextToSpeech, pieces: List<SpokenPiece>, prefix: String): Boolean = queue(engine, pieces.map { it.text }, prefix)

    private fun queue(engine: TextToSpeech, chunks: List<String>, prefix: String): Boolean = chunks.withIndex().all { (i, chunk) ->
        engine.speak(chunk, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "$prefix-$i") == TextToSpeech.SUCCESS
    }

    /** The most characters the engine is given at once. */
    val MAX: Int get() = TextToSpeech.getMaxSpeechInputLength() - 1
}

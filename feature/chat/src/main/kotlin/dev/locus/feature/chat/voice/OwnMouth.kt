package dev.locus.feature.chat.voice

import dev.locus.feature.chat.OwnSpeech
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Voice mode's voice: the user's own ([OwnSpeech]) when it's on, and [phone]'s for everything else, from the piece the
 * own one couldn't say on. [spoken] is told when the own voice said an utterance to the end; [phone] tells it itself.
 */
internal class OwnMouth(
    private val phone: VoiceMouth,
    private val own: OwnSpeech,
    private val scope: CoroutineScope,
    private val secret: String,
    private val spoken: (Int) -> Unit,
) : VoiceMouth {
    private var job: Job? = null

    override fun speak(text: String, id: Int) {
        job?.cancel()
        if (!own.on) return phone.speak(text, id)
        phone.stop()
        job = scope.launch {
            val rest = own.say(text, secret)
            if (rest == null) spoken(id) else phone.speak(rest, id)
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
        phone.stop()
    }
}

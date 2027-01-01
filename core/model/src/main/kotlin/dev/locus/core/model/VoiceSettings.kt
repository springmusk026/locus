package dev.locus.core.model

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

/**
 * Settings → Voice (docs/design/voice-mode.md). The phone's voice and speech engine are Android's
 * Text-to-speech settings, which Locus opens rather than copies; the speed and [own] are Locus's own.
 */
@Serializable
data class VoiceSettings(
    /** Text-to-speech speed for read-aloud and voice mode; 1.0 is the engine's normal speed. */
    val speechRate: Float = 1.0f,
    /** In voice mode, listen again as soon as a reply has been read. Off: tap to talk each time. */
    val autoListen: Boolean = true,
    /** In voice mode, say a short status while tools run ("Working on it. Running a command."). */
    val spokenStatus: Boolean = true,
    /** In voice mode, speaking while Locus talks stops it and starts listening (tapping always does). */
    val interruptByVoice: Boolean = true,
    /** In voice mode, when what the user says is sent. */
    val pause: VoicePause = VoicePause.LONGER,
    /**
     * Voice mode and dictation ask the phone's recognizer for the language Locus is shown in. Off: the recognizer's own,
     * since many people read Locus in one language and speak another.
     */
    val listenInAppLanguage: Boolean = false,
    /**
     * The speech recognition app voice mode and dictation use, as its service's name. Blank: on the phone when it can,
     * else the phone's own. One that is gone is never replaced by another, which would hear the user unasked.
     */
    val recognizer: String = "",
    /** A voice from one of the user's providers instead of the phone's. */
    val own: OwnVoice = OwnVoice(),
) {
    /** [speechRate] within what the speed control offers. */
    val rate: Float get() = speechRate.coerceIn(MIN_RATE, MAX_RATE)

    /**
     * These settings for a chat with [provider]: a chat on a model on this phone promises that nothing leaves it, so its
     * replies are never sent to [own]'s provider; nor while the chat's provider isn't known.
     */
    fun forChat(provider: ProviderConfig?): VoiceSettings =
        if (provider == null || provider.format == ApiFormat.ON_DEVICE) copy(own = OwnVoice()) else this

    companion object {
        const val MIN_RATE = 0.5f
        const val MAX_RATE = 2.0f
        private const val RATE_STEP = 0.25f
        private const val PERCENT = 100

        /** The speeds offered, slowest first: the slider's stops in Settings and the reading bar's choices. */
        val RATES: List<Float> = generateSequence(MIN_RATE) { it + RATE_STEP }.takeWhile { it <= MAX_RATE }.toList()

        /** "1×", "1.25×". */
        fun rateLabel(rate: Float): String = "${(rate * PERCENT).roundToInt() / PERCENT.toFloat()}".removeSuffix(".0") + "×"
    }
}

/** Settings → Voice → "When to send" (docs/design/voice-mode.md, "Pausing to think"). Approval answers never wait. */
@Serializable
enum class VoicePause {
    /** As soon as the phone's speech recognizer takes a pause for the end. */
    QUICK,

    /** After a few seconds of silence: what is said after a shorter pause joins the same message. */
    LONGER,

    /** Only when the user taps. */
    TAP,
}

/**
 * The user's own voice (docs/design/voice-mode.md, "Your own voice"): a speech model at one of their providers, over
 * OpenAI's `POST {base}/audio/speech`. Off by default. The address and key are the provider's; neither is kept here.
 */
@Serializable
data class OwnVoice(
    val on: Boolean = false,
    val providerId: String = "",
    val model: String = "",
    /** The voice's name at the provider; blank sends none, for models that have one voice. */
    val voice: String = "",
) {
    /** Enough is filled in to ask for speech. */
    val complete: Boolean get() = providerId.isNotBlank() && model.isNotBlank()

    val ready: Boolean get() = on && complete

    /** The one of [providers] it speaks through, or null when it's gone or can't. Never another one instead. */
    fun providerIn(providers: List<ProviderConfig>): ProviderConfig? = providers.firstOrNull { it.id == providerId && canSpeak(it) }

    companion object {
        /** Whether [provider] is reached in OpenAI's format with a key of its own, so `/audio/speech` can be asked of it. */
        fun canSpeak(provider: ProviderConfig): Boolean =
            provider.format == ApiFormat.OPENAI_CHAT || provider.format == ApiFormat.OPENAI_RESPONSES
    }
}

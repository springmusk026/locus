package dev.locus.feature.chat.voice

import android.icu.util.ULocale
import android.os.Build
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * Which recognizer [SystemEars] asks and for which language, and what it tries next when one can't (docs/design/voice-mode.md,
 * "The language it listens in"): the on-device recognizer, the system's kept offline, the system's; and when none of
 * them has the language asked for, the same three again with no language, as if none had been asked for. Each step is
 * taken once, so it always ends.
 */
internal class EarsRoute(
    private val onDeviceAvailable: () -> Boolean,
    /** Whether the phone has a recognizer besides the on-device one; without it, its steps are left out. */
    private val systemAvailable: () -> Boolean = { true },
    private val sdk: Int = Build.VERSION.SDK_INT,
) {
    private var asked: String? = null

    /** The language tag to ask for; null leaves it to the recognizer. */
    var language: String? = null
        private set

    /** The language asked for isn't there: listening goes on in the recognizer's own. */
    val languageRefused: Boolean get() = asked != null && language == null

    /** The on-device recognizer said it can't do this language. */
    private var fellBack = false

    var preferOffline = true
        private set

    val onDevice: Boolean get() = !fellBack && onDeviceAvailable()

    /** Asks for [tag] from now on (null: none), starting from the first recognizer. False when it was asked for already. */
    fun ask(tag: String?): Boolean {
        if (tag == asked) return false
        asked = tag
        startOver(tag)
        return true
    }

    /** Another app listens from now on: every step is open again. */
    fun again() = startOver(asked)

    /**
     * What to do about [error] from the recognizer [onDevice] or the system's; [ready]: it had started to listen.
     * True: something else is left to try.
     */
    fun next(error: Int, onDevice: Boolean, ready: Boolean): Boolean {
        val noLanguage = error in languageErrors
        // The language errors came with Android 12; before that a recognizer can only refuse to start.
        val refused = sdk < Build.VERSION_CODES.S && !ready && error in startErrors
        when {
            onDevice && noLanguage && systemAvailable() -> fellBack = true
            !onDevice && preferOffline && (noLanguage || error in networkErrors) -> preferOffline = false
            language != null && (noLanguage || refused) -> startOver(null)
            else -> return false
        }
        return true
    }

    private fun startOver(tag: String?) {
        language = tag
        fellBack = false
        preferOffline = true
    }

    private companion object {
        val languageErrors = setOf(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
        val networkErrors = setOf(SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT)
        val startErrors = setOf(SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_SERVER)
    }
}

/**
 * [locale] as recognizers name languages: with a region, which Locus's own languages lack ("es" → "es-ES", "zh-Hans" →
 * "zh-CN"). The region is that of the phone's own locale for the language when it has one ([phone]: "es-MX").
 */
internal fun recognizerLanguage(locale: Locale, phone: List<Locale> = emptyList()): String {
    val full = ULocale.addLikelySubtags(ULocale.forLocale(locale))
    val region = locale.country.ifEmpty {
        phone.firstOrNull { it.country.isNotEmpty() && ULocale.addLikelySubtags(ULocale.forLocale(it)).let { p -> p.language == full.language && p.script == full.script } }?.country
            ?: full.country
    }
    return if (region.isNullOrEmpty()) locale.language else "${full.language}-$region"
}

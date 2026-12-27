package dev.locus.feature.chat

import android.content.Context
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.voice.MicTurn
import dev.locus.feature.chat.voice.SpeechWatchdog
import dev.locus.feature.chat.voice.VoiceFocus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Reads replies aloud with the user's own voice ([own]) when it's on, else with the system's text-to-speech engine (no
 * extra library; the engine decides whether it needs the network). One reply at a time: starting another, [stop], or leaving the
 * chat ([shutdown]) stops it. [reading] is the key of the reply being read, for the "Reading…" state.
 */
@Stable
internal class ReadAloud(
    private val context: Context,
    private val scope: CoroutineScope,
    private val own: OwnSpeech? = null,
    private val report: (String) -> Unit,
) {

    var reading by mutableStateOf<String?>(null)
        private set

    /** Speed from Settings → Voice; 1.0 is the engine's normal speed. */
    var rate: Float = 1f

    /** Held only while the own voice reads: a call or another app's sound stops it. The system's voice reads as it always did. */
    private val focus by lazy { VoiceFocus(context) { stop() } }
    private var ownReading = false

    private var tts: TextToSpeech? = null
    private var job: Job? = null

    /** For an engine that dies in the middle of a reply: it calls nobody then. */
    private val watchdog = SpeechWatchdog()
    @Volatile
    private var session = 0

    /** The utterance whose end means the reply was read to the end. */
    @Volatile
    private var lastUtterance: String? = null

    fun toggle(key: String, markdown: String) = if (reading == key) stop() else start(key, markdown)

    fun start(key: String, markdown: String) {
        stop()
        // Dictation would write down what is read.
        MicTurn.giveWay()
        val id = ++session
        reading = key
        // From the start, so leaving the screen while the text is prepared stops it too.
        ownReading = own?.on == true
        job = scope.launch {
            val words = speechWords(context.resources)
            val rest = if (own != null && ownReading) readOwn(own, prepared(markdown, words), words.secret) ?: return@launch finish(id) else null
            val engine = engine()
            if (engine == null) return@launch fail(id, context.getString(R.string.chat_readaloud_no_engine))
            // Cleaned here too, so the language is guessed from what will be said (SpeechOut cleans it again, a no-op).
            val text = rest ?: prepared(markdown, words)
            if (text.isBlank()) return@launch finish(id)
            val guessed = withContext(Dispatchers.Default) { guessLanguage(context, text) }
            val device = context.resources.configuration.locales[0] ?: Locale.getDefault()
            val locale = listOfNotNull(guessed, device).firstOrNull { engine.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE }
            if (locale == null || engine.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE) {
                val name = (guessed ?: device).displayLanguage.ifBlank { context.getString(R.string.chat_readaloud_this_language) }
                return@launch fail(id, context.getString(R.string.chat_readaloud_no_voice, name))
            }
            engine.setSpeechRate(rate)
            // The engine's process ended: the next tap starts a new one.
            val ended = {
                shutdown()
                report(context.getString(R.string.chat_readaloud_failed))
            }
            if (SpeechOut.say(engine, text, words.secret, "locus-$id") { lastUtterance = it }) watchdog.watch(engine::isSpeaking, ended) else ended()
        }
    }

    private suspend fun prepared(markdown: String, words: SpeechWords): String =
        withContext(Dispatchers.Default) { SpeechSecrets.clean(SpeechText.prepare(markdown, words), words.secret) }

    /** Reads [text] with the own voice; what's left for the system's, or null when all was read ([OwnSpeech.say]). */
    private suspend fun readOwn(own: OwnSpeech, text: String, secret: String): String? {
        focus.request()
        return own.say(text, secret).also { ownDone() }
    }

    /** The own voice is done or was stopped (by [stop], at once: a cancelled read would do it after the next one began). */
    private fun ownDone() {
        if (!ownReading) return
        ownReading = false
        focus.abandon()
    }

    /**
     * Locus left the screen: Android 17 lets it start no sound from there without a service, so the own voice stops
     * rather than go on paying for speech nobody hears. The system's voice plays in the engine's app and goes on.
     */
    fun leftScreen() {
        if (ownReading) stop()
    }

    fun stop() {
        session++
        job?.cancel()
        job = null
        ownDone()
        lastUtterance = null
        watchdog.stop()
        tts?.stop()
        reading = null
    }

    /** Leaving the chat: stop and release the engine. */
    fun shutdown() {
        stop()
        tts?.shutdown()
        tts = null
    }

    private fun finish(id: Int) {
        if (id == session) reading = null
    }

    private fun fail(id: Int, message: String) {
        if (id != session) return
        reading = null
        report(message)
    }

    /** The engine, started on first use; null when the device has none or it fails to start. */
    private suspend fun engine(): TextToSpeech? {
        tts?.let { return it }
        val engine = suspendCancellableCoroutine<TextToSpeech?> { cont ->
            var created: TextToSpeech? = null
            created = TextToSpeech(context) { status ->
                val e = created
                // Stopped while the engine was starting: don't leak it.
                if (!cont.isActive) e?.shutdown()
                else cont.resume(if (status == TextToSpeech.SUCCESS) e else null.also { e?.shutdown() })
            }
        } ?: return null
        if (engine.engines.isEmpty()) {
            engine.shutdown()
            return null
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = current(utteranceId) { watchdog.heard() }

            override fun onDone(utteranceId: String?) = current(utteranceId) { if (utteranceId == lastUtterance) stop() else watchdog.heard() }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = onError(utteranceId, TextToSpeech.ERROR)

            override fun onError(utteranceId: String?, errorCode: Int) = current(utteranceId) {
                stop()
                report(
                    context.getString(
                        if (errorCode == TextToSpeech.ERROR_NOT_INSTALLED_YET) R.string.chat_readaloud_downloading else R.string.chat_readaloud_failed,
                    ),
                )
            }

            /** Runs [then] where the rest runs, when [utteranceId] is still a chunk of the reply being read. */
            private fun current(utteranceId: String?, then: () -> Unit) {
                scope.launch { if (utteranceId?.startsWith("locus-$session-") == true) then() }
            }
        })
        tts = engine
        return engine
    }
}

/** Below this the system is guessing. */
private const val SURE = 0.7f

/** Enough of a reply to tell its language. */
private const val SAMPLE = 1_000

/** The reply's language when the system can tell with some confidence (Android 10+); else null. */
private fun guessLanguage(context: Context, text: String): Locale? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    return runCatching {
        context.getSystemService(TextClassificationManager::class.java)?.textClassifier
            ?.detectLanguage(TextLanguage.Request.Builder(text.take(SAMPLE)).build())
            ?.takeIf { it.localeHypothesisCount > 0 && it.getConfidenceScore(it.getLocale(0)) >= SURE }
            ?.let { Locale.forLanguageTag(it.getLocale(0).toLanguageTag()) }
    }.getOrNull()
}

/** A [ReadAloud] for this screen, with [voice]'s speed and voice; released when the screen leaves composition. */
@Composable
internal fun rememberReadAloud(voice: VoiceSettings): ReadAloud {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val feedback = Locus.feedback
    val own = rememberOwnSpeech(voice)
    val readAloud = remember { ReadAloud(context, scope, own) { feedback.show(it, Tone.Critical) } }
    readAloud.rate = voice.rate
    DisposableEffect(readAloud) { onDispose { readAloud.shutdown() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { readAloud.leftScreen() }
    LaunchedEffect(readAloud) { MicTurn.dictating.collect { if (it) readAloud.stop() } }
    return readAloud
}

/** Under a reply being read: "Reading…" and a Stop button. */
@Composable
internal fun ReadingChip(onStop: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        LocusChip(stringResource(R.string.chat_readaloud_reading), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, tone = Tone.Brand, dot = true)
        TextButton(onClick = onStop, contentPadding = PaddingValues(horizontal = Spacing.sm)) { Text(stringResource(R.string.chat_readaloud_stop)) }
    }
}

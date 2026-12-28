package dev.locus.feature.chat

import android.content.Context
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import dev.locus.feature.chat.voice.SpeechWatchdog
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

/**
 * The phone's text-to-speech engine for [ReadAloud] (no extra library; the engine decides whether it needs the
 * network). [say] ends when the text was said; cancelling it silences the engine in the same call. Main thread only.
 */
internal class ReadAloudSystemVoice(private val context: Context, private val scope: CoroutineScope) {
    private var tts: TextToSpeech? = null

    /** For an engine that dies in the middle of a reply: it calls nobody then. */
    private val watchdog = SpeechWatchdog()
    private var said = 0

    /** Says [text] from sentence [from] on, telling [at] where it is. Null once all is said, else why it couldn't. */
    suspend fun say(text: SpokenText, from: Int, rate: Float, at: (first: Int, last: Int) -> Unit): String? {
        val engine = engine()
        val refused = if (engine == null) context.getString(R.string.chat_readaloud_no_engine) else speakLanguageOf(text, engine)
        if (engine == null || refused != null) return refused
        engine.setSpeechRate(rate)
        // Each paragraph on its own, so it is known which one is being said.
        val pieces = text.pieces(from, SpeechOut.MAX, joined = false)
        return when (val end = queued(engine, text, pieces, at)) {
            End.Said -> null
            is End.Error -> context.getString(if (end.code == TextToSpeech.ERROR_NOT_INSTALLED_YET) R.string.chat_readaloud_downloading else R.string.chat_readaloud_failed)
            // The engine's process ended: the next text starts a new one.
            End.Dead -> context.getString(R.string.chat_readaloud_failed).also { shutdown() }
        }
    }

    /** Lets the engine go. */
    fun shutdown() {
        tts?.shutdown()
        tts = null
    }

    private sealed interface End {
        data object Said : End
        data object Dead : End
        class Error(val code: Int) : End
    }

    private suspend fun queued(engine: TextToSpeech, text: SpokenText, pieces: List<SpokenPiece>, at: (Int, Int) -> Unit): End =
        suspendCancellableCoroutine { cont ->
            val id = "locus-${++said}"
            val end = { how: End ->
                watchdog.stop()
                if (cont.isActive) cont.resume(how)
            }
            engine.setOnUtteranceProgressListener(Progress(id, cont, text, pieces, at, end))
            cont.invokeOnCancellation {
                watchdog.stop()
                engine.stop()
            }
            if (SpeechOut.say(engine, pieces, id)) watchdog.watch(engine::isSpeaking) { end(End.Dead) } else end(End.Dead)
        }

    /** The engine calls from its own threads; everything runs on the main one, while this text is still being said. */
    private inner class Progress(
        private val id: String,
        private val cont: CancellableContinuation<End>,
        private val text: SpokenText,
        private val pieces: List<SpokenPiece>,
        private val at: (Int, Int) -> Unit,
        private val end: (End) -> Unit,
    ) : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = current(utteranceId) { at(pieces[it].first, pieces[it].first) }

        /** Only from engines that tell where they are; with the others a reply goes on from its paragraph's start. */
        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) = current(utteranceId) {
            val sentence = text.sentenceAt(pieces[it], start)
            at(sentence, sentence)
        }

        override fun onDone(utteranceId: String?) = current(utteranceId) { if (it == pieces.lastIndex) end(End.Said) }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = onError(utteranceId, TextToSpeech.ERROR)

        override fun onError(utteranceId: String?, errorCode: Int) = current(utteranceId) { end(End.Error(errorCode)) }

        private fun current(utteranceId: String?, then: (piece: Int) -> Unit) {
            val piece = utteranceId?.takeIf { it.startsWith("$id-") }?.substringAfterLast('-')?.toIntOrNull()?.takeIf { it in pieces.indices } ?: return
            scope.launch {
                if (!cont.isActive) return@launch
                watchdog.heard()
                then(piece)
            }
        }
    }

    /** Sets [engine] to the text's language, else the phone's; what to say when it has a voice for neither. */
    private suspend fun speakLanguageOf(text: SpokenText, engine: TextToSpeech): String? {
        val guessed = withContext(Dispatchers.Default) { guessLanguage(context, text.sample(SAMPLE)) }
        val device = context.resources.configuration.locales[0] ?: Locale.getDefault()
        val locale = listOfNotNull(guessed, device).firstOrNull { engine.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE }
        if (locale != null && engine.setLanguage(locale) >= TextToSpeech.LANG_AVAILABLE) return null
        val name = (guessed ?: device).displayLanguage.ifBlank { context.getString(R.string.chat_readaloud_this_language) }
        return context.getString(R.string.chat_readaloud_no_voice, name)
    }

    /** The engine, started on first use; null when the phone has none or it fails to start. */
    private suspend fun engine(): TextToSpeech? = tts ?: started()?.let { engine ->
        if (engine.engines.isEmpty()) {
            engine.shutdown()
            null
        } else {
            engine.also { tts = it }
        }
    }

    private suspend fun started(): TextToSpeech? = suspendCancellableCoroutine { cont ->
        var created: TextToSpeech? = null
        created = TextToSpeech(context) { status ->
            val e = created
            // Stopped while the engine was starting: don't leak it.
            if (!cont.isActive) e?.shutdown()
            else cont.resume(if (status == TextToSpeech.SUCCESS) e else null.also { e?.shutdown() })
        }
    }
}

/** Below this the system is guessing. */
private const val SURE = 0.7f

/** Enough of a reply to tell its language. */
private const val SAMPLE = 1_000

/** The text's language when the system can tell with some confidence (Android 10+); else null. */
private fun guessLanguage(context: Context, text: String): Locale? =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        null
    } else {
        runCatching {
            context.getSystemService(TextClassificationManager::class.java)?.textClassifier
                ?.detectLanguage(TextLanguage.Request.Builder(text).build())
                ?.takeIf { it.localeHypothesisCount > 0 && it.getConfidenceScore(it.getLocale(0)) >= SURE }
                ?.let { Locale.forLanguageTag(it.getLocale(0).toLanguageTag()) }
        }.getOrNull()
    }

package dev.locus.feature.chat

import android.content.Intent
import android.content.res.Resources
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalResources
import dev.locus.feature.chat.voice.recognizerLanguage

/** The box's text after dictation: the words heard, after what's typed; null when nothing was heard. */
internal fun dictatedText(result: ActivityResult, text: String): String? =
    result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { spoken ->
        if (text.isBlank()) spoken else "$text $spoken"
    }

/** Voice input through Android's own speech recognizer, free-form; in [language] (a BCP 47 tag), or null for the recognizer's own. */
internal fun speechIntent(language: String? = null): Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .apply { if (language != null) putExtra(RecognizerIntent.EXTRA_LANGUAGE, language) }

/** Whether the recognizer failed with [resultCode] after it was asked for a language: worth asking once more without. */
internal fun dictationRefused(resultCode: Int): Boolean =
    resultCode == RecognizerIntent.RESULT_CLIENT_ERROR || resultCode == RecognizerIntent.RESULT_SERVER_ERROR

/**
 * Settings → Voice → the language to listen for: Locus's own as recognizers name it when [inAppLanguage], else null,
 * which leaves it to the recognizer.
 */
@Composable
internal fun listeningLanguage(inAppLanguage: Boolean): String? {
    val locales = LocalResources.current.configuration.locales
    return remember(inAppLanguage, locales) {
        if (!inAppLanguage) return@remember null
        val phone = Resources.getSystem().configuration.locales
        recognizerLanguage(locales[0], List(phone.size()) { phone[it] })
    }
}

/**
 * Dictation into the box: the returned call starts it. The words land after [text] for review. A recognizer that fails
 * when asked for Locus's language ([listeningLanguage]) is asked again at once without one, and from then on.
 */
@Composable
internal fun rememberDictation(text: String, inAppLanguage: Boolean, onTextChange: (String) -> Unit): () -> Unit {
    val language = listeningLanguage(inAppLanguage)
    // Saved: the recognizer's screen covers Locus, which may be recreated meanwhile.
    var asked by rememberSaveable { mutableStateOf(false) }
    var refused by rememberSaveable(language) { mutableStateOf(false) }
    val again = remember { mutableStateOf<() -> Unit>({}) }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (asked && dictationRefused(result.resultCode)) {
            refused = true
            again.value()
        } else {
            dictatedText(result, text)?.let(onTextChange)
        }
    }
    val launch = { with: String? ->
        asked = with != null
        runCatching { speech.launch(speechIntent(with)) }
        Unit
    }
    again.value = { launch(null) }
    return { launch(language.takeIf { !refused }) }
}

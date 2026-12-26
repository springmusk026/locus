package dev.locus.feature.chat

import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import dev.locus.feature.chat.voice.recognizerLanguage

/** What [LocusComposer]'s bar goes by: whether it can be used, the task's state, and what Send does now. */
@Immutable
internal data class ComposerFlags(
    val enabled: Boolean,
    val running: Boolean,
    /** The agent waits on a question: Send answers it. */
    val answering: Boolean,
    /** The Aside switch is on. */
    val aside: Boolean,
    /** Send asks a side question ([composerAsking]). */
    val asking: Boolean,
    val canSend: Boolean,
    /** Android's speech recognizer is there, for the mic. */
    val canListen: Boolean,
    /** Send from the keyboard's action key (home). */
    val imeSend: Boolean,
    /** Send is held until the files being copied in are attached, so they go with the message and not with the next. */
    val waitsForFiles: Boolean = false,
) {
    /** The + sheet, model, thinking, tools and mode controls: off while the agent works. */
    val controlsEnabled: Boolean get() = enabled && !running
}

/**
 * A coding agent's composer; [filled]: its box holds something to send. Files being copied in ([importing]) go with this
 * message, so Send waits for them; with nothing else in the box, Stop keeps its place while the agent is [busy].
 * Never "running": the box's placeholder would say Locus takes messages mid-task, which an external agent doesn't.
 */
internal fun agentComposerFlags(enabled: Boolean, busy: Boolean, filled: Boolean, importing: Boolean, canListen: Boolean) = ComposerFlags(
    enabled, running = false, answering = false, aside = false, asking = false,
    canSend = enabled && filled && !importing, canListen = canListen, imeSend = false, waitsForFiles = importing && (filled || !busy),
)

/** A side question: the Aside switch is on, or the text is the `/btw` command; never where there are none ([hasAside] false). */
internal fun composerAsking(text: String, aside: Boolean, hasAside: Boolean): Boolean =
    hasAside && (aside || SideCommand.parse(text) != null)

/**
 * While the agent works, a typed message is queued for its next step (or answers its open question).
 * A side question needs words; attachments ([hasExtras]: files or a picked element) never go with it.
 * Not while files the message would take are still being copied in ([waitsForFiles]).
 */
internal fun composerCanSend(text: String, enabled: Boolean, running: Boolean, asking: Boolean, hasExtras: Boolean, waitsForFiles: Boolean = false): Boolean =
    enabled && !waitsForFiles && if (running || asking) text.isNotBlank() else text.isNotBlank() || hasExtras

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

/** Opens the camera app on a new file ([CameraCapture]), kept in [shot] until it returns; nothing when it can't. */
internal fun takePhoto(context: Context, shot: MutableState<String?>, camera: ManagedActivityResultLauncher<Uri, Boolean>) {
    runCatching {
        val uri = CameraCapture.newPhotoUri(context)
        shot.value = uri.toString()
        camera.launch(uri)
    }
}

/** The camera app returned: attach the photo it [saved] (its file goes once it's copied in, [CameraCapture.discard]), or delete what it left. */
internal fun attachShot(context: Context, saved: Boolean, shot: MutableState<String?>, onAttach: (List<Uri>) -> Unit) {
    val uri = shot.value?.let(Uri::parse)
    shot.value = null
    when {
        uri == null -> Unit
        saved -> onAttach(listOf(uri))
        else -> CameraCapture.discard(context, listOf(uri))
    }
}

/** The focus and listen keys last acted on, saved in [LocusComposer]: each key is acted on once. */
@Stable
internal class ComposerKeys(focusedState: MutableIntState, listenedState: MutableIntState) {
    var focused by focusedState
    var listened by listenedState
}

/** Each new [focusKey] above 0 puts the cursor in the box with the keyboard up (the quick settings tile). */
@Composable
internal fun FocusOnKey(focusKey: Int, keys: ComposerKeys, focus: FocusRequester) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(focusKey) {
        if (focusKey > keys.focused) {
            keys.focused = focusKey
            runCatching { focus.requestFocus() }
            keyboard?.show()
        }
    }
}

/** Each new [listenKey] above 0 starts dictation into the box (the Voice shortcut). */
@Composable
internal fun ListenOnKey(listenKey: Int, keys: ComposerKeys, canListen: Boolean, onListen: () -> Unit) {
    val listen by rememberUpdatedState(onListen)
    LaunchedEffect(listenKey) {
        if (listenKey > keys.listened && canListen) {
            keys.listened = listenKey
            listen()
        }
    }
}

package dev.locus.feature.chat

import android.content.Context
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController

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
    /** The phone can turn speech into text, for the mic. */
    val canListen: Boolean,
    /** Send from the keyboard's action key (home). */
    val imeSend: Boolean,
    /** Send is held until the files being copied in are attached, so they go with the message and not with the next. */
    val waitsForFiles: Boolean = false,
    /** Dictation is on: the mic stops it. */
    val listening: Boolean = false,
) {
    /** The + sheet, model, thinking, tools and mode controls: off while the agent works. */
    val controlsEnabled: Boolean get() = enabled && !running

    /**
     * The box holds something, so Send has the mic's place: the mic stands beside it, to add to what's there. So it does
     * beside Send or Stop while the agent waits for an answer. The strip has Stop while it listens.
     */
    val micBesideSend: Boolean get() = canListen && !listening && if (running) enabled && answering else canSend
}

/**
 * A coding agent's composer; [filled]: its box holds something to send. Files being copied in ([importing]) go with this
 * message, so Send waits for them; with nothing else in the box, Stop keeps its place while the agent is [busy].
 * Never "running": the box's placeholder would say Locus takes messages mid-task, which an external agent doesn't.
 */
internal fun agentComposerFlags(enabled: Boolean, busy: Boolean, filled: Boolean, importing: Boolean, canListen: Boolean, listening: Boolean = false) = ComposerFlags(
    enabled, running = false, answering = false, aside = false, asking = false,
    canSend = enabled && filled && !importing, canListen = canListen, imeSend = false, waitsForFiles = importing && (filled || !busy), listening = listening,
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

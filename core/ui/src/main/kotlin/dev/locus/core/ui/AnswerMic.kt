package dev.locus.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf

/** Dictation into one answer field of a question card (docs/design/voice-mode.md, "Dictation in the message box"). */
@Stable
interface AnswerMic {
    /** What is being said and isn't in the field yet: Send takes it along. */
    val partial: String

    /** Puts [partial] in the field and stops listening. */
    fun finish()

    /** The mic, inside the field. */
    @Composable
    fun Button()

    /** Over the field: that the microphone is on, with Stop and what is being said; or why it isn't. */
    @Composable
    fun Strip()
}

/** Makes the [AnswerMic] of a field. Null where nothing can be dictated: no recognizer, or a question for a secret. */
fun interface AnswerDictation {
    /** [asks]: the question's words. What is heard goes after [text] as it is then, through [onText]. */
    @Composable
    fun mic(asks: String, text: () -> String, onText: (String) -> Unit): AnswerMic?
}

/** The app's dictation for the question cards; null where there is none (voice mode, which listens itself, and previews). */
@Suppress("CompositionLocalAllowlist") // Set once by the app's host; a parameter would cross the chat and the browser down to the cards.
val LocalAnswerDictation = staticCompositionLocalOf<AnswerDictation?> { null }

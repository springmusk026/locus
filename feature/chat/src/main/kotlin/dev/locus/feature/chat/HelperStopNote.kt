package dev.locus.feature.chat

import dev.locus.core.designsystem.UiText
import dev.locus.core.model.HelperStop
import dev.locus.core.model.SettingsDestination

/** The note at the top of a partial helper's transcript: why it stopped and what the main agent got. */
internal fun partialNote(stop: HelperStop?): UiText = UiText.Res(
    R.string.chat_helper_note,
    UiText.Res(
        when (stop) {
            HelperStop.TIMEOUT -> R.string.chat_helper_note_timeout
            HelperStop.CANCELLED -> R.string.chat_helper_note_cancelled
            HelperStop.TOKEN_BUDGET -> R.string.chat_helper_note_tokens
            HelperStop.STEP_LIMIT -> R.string.chat_helper_note_steps
            HelperStop.TASK_BUDGET -> R.string.chat_helper_note_budget
            null -> R.string.chat_helper_note_early
        },
    ),
)

/** The settings page [partialNote] names: the helper time limit is on Settings → Agent. */
internal fun partialNoteSettings(stop: HelperStop?): SettingsDestination? = SettingsDestination.Agent.takeIf { stop == HelperStop.TIMEOUT }

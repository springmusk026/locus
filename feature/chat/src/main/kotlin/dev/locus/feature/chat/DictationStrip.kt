package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.ComposerSizes
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.voice.VoiceFix
import dev.locus.feature.chat.voice.openSpeechSettings

/**
 * Dictation, over the text box (docs/design/voice-mode.md, "Dictation in the message box"): that the microphone is on,
 * with Stop and the words being said, which go into the box once they are final; or why it stopped, and what to do.
 */
@Composable
internal fun DictationStrip(state: DictationState, actions: DictationActions) {
    when (state) {
        DictationState.Off -> Unit
        is DictationState.Listening -> DictationListening(state, actions.onStop)
        is DictationState.Stopped -> DictationNotice(state.message, actions.onDismiss) {
            if (state.fix == VoiceFix.SPEECH_SETTINGS) {
                val context = LocalContext.current
                TextButton(onClick = { openSpeechSettings(context) }) { Text(stringResource(R.string.chat_voice_speech_settings)) }
            }
            TextButton(onClick = actions.onAgain) { Text(stringResource(R.string.chat_voice_try_again)) }
        }
        DictationState.NeedsMic -> DictationNotice(stringResource(R.string.chat_dictation_needs_mic), actions.onDismiss) {
            TextButton(onClick = actions.onAllow) { Text(stringResource(R.string.chat_voice_allow_mic)) }
            actions.onPhoneScreen?.let { open -> TextButton(onClick = open) { Text(stringResource(R.string.chat_dictation_phone_screen)) } }
        }
    }
}

@Composable
private fun DictationListening(state: DictationState.Listening, onStop: () -> Unit) {
    val stop = stringResource(R.string.chat_dictation_stop)
    Column(Modifier.fillMaxWidth().padding(start = Spacing.lg, end = Spacing.sm, top = Spacing.sm).testTag(DICTATION_TAG)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            LocusChip(stringResource(R.string.chat_voice_mic_on), Modifier.weight(1f, fill = false), tone = Tone.Critical, icon = LocusIcons.Mic)
            TextButton(onClick = onStop, modifier = Modifier.semantics { contentDescription = stop }) { Text(stringResource(R.string.chat_composer_stop)) }
        }
        when {
            // The end of a long part stays in view: that is what is being said now. Not a live region: TalkBack would talk into the microphone.
            state.partial.isNotEmpty() -> SupportingText(
                state.partial,
                Modifier.fillMaxWidth().heightIn(max = ComposerSizes.dictation).verticalScroll(rememberScrollState(), reverseScrolling = true).padding(end = Spacing.sm),
                style = LocusType.body,
            )
            else -> SupportingText(stringResource(if (state.finishing) R.string.chat_dictation_finishing else R.string.chat_dictation_hint), Modifier.padding(end = Spacing.sm))
        }
    }
}

/** Why dictation is off, said once, with what helps. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DictationNotice(message: String, onDismiss: () -> Unit, buttons: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(end = Spacing.sm, top = Spacing.sm).testTag(DICTATION_TAG)) {
        Row(Modifier.padding(start = Spacing.lg), verticalAlignment = Alignment.Top) {
            SupportingText(message, Modifier.weight(1f).padding(top = Spacing.md).semantics { liveRegion = LiveRegionMode.Polite })
            BarButton(LocusIcons.Close, stringResource(dev.locus.core.designsystem.R.string.common_dismiss), onClick = onDismiss)
        }
        // A text button's own padding then lines its words up with the message.
        FlowRow(Modifier.padding(start = Spacing.xs), horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) { buttons() }
    }
}

/** The mic: tap to dictate or, while [listening], to stop; hold for voice mode. */
@Composable
internal fun ComposerMic(listening: Boolean, send: ComposerSendActions) {
    BarButton(
        LocusIcons.Mic,
        stringResource(if (listening) R.string.chat_dictation_stop else R.string.chat_composer_speak),
        active = listening,
        state = if (listening) stringResource(R.string.chat_voice_mic_on) else null,
        onLongClick = send.onVoiceMode,
        longClickLabel = stringResource(R.string.chat_composer_voice_mode),
        onClick = if (listening) send.onListenStop else send.onListen,
    )
}

/** Dictation's strip, for tests. */
internal const val DICTATION_TAG = "composer-dictation"

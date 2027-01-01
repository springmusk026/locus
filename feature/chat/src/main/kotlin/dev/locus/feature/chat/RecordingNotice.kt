package dev.locus.feature.chat

import android.content.res.Resources
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.durationLabel
import dev.locus.core.designsystem.usdEstimate
import dev.locus.core.llm.AudioInput
import dev.locus.core.llm.AudioRoute
import dev.locus.core.llm.ModelCapabilities
import dev.locus.core.llm.SoundPrices
import dev.locus.core.llm.Support
import dev.locus.core.model.AudioHold
import dev.locus.core.model.ModelNames
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.sound
import dev.locus.core.ui.providerName

/** What happens to the recordings waiting in the composer, said before they are sent (docs/design/audio-files.md). */
internal sealed interface RecordingNotice {
    /** [provider] gets the sound: [lengthMs] of it, [usd] to listen to once; null where not known. [unsure]: nobody says whether the model listens. */
    data class Goes(val provider: String, val model: String, val lengthMs: Long?, val usd: Double?, val unsure: Boolean) : RecordingNotice

    /** The sound stays here, for [why]; [longestMs] is the model's own limit when that is why. */
    data class Stays(val model: String, val why: AudioHold, val longestMs: Long? = null) : RecordingNotice
}

private fun Part.Attachment.isRecording() = sound != null || mimeType.startsWith("audio/")

/** What [model] of [provider] would do with the recordings in [pending]; null when there are none. */
internal fun recordingNotice(pending: List<Part.Attachment>, provider: ChatProvider, model: String, picker: ModelPickerData): RecordingNotice? {
    val recordings = pending.filter { it.isRecording() }
    if (recordings.isEmpty()) return null
    val title = ModelNames.display(model, listedName(picker.lists, provider.id, model))
    val listens = capabilitiesOf(provider, model, picker.lists, picker.catalog).audio
    val route = provider.hears(model)
    val why = if (listens == Support.NO) AudioHold.MODEL else holdFor(recordings, route)
    return if (why != null) RecordingNotice.Stays(title, why, route?.maxDurationMs) else goes(recordings, provider, model, title, picker).copy(unsure = listens == Support.UNKNOWN)
}

/** What [model] can be sent, without the kinds its server refused in the last half hour. */
private fun ChatProvider.hears(model: String): AudioRoute? = AudioInput.route(ProviderConfig(id, name, format, baseUrl, model))

/** Why [recordings] can't all be heard over [route], or null when they can. */
private fun holdFor(recordings: List<Part.Attachment>, route: AudioRoute?): AudioHold? = when {
    // A kind no provider takes (AMR, say): it was never read as sound.
    recordings.any { it.sound == null } -> AudioHold.TYPE
    else -> AudioInput.holds(recordings, route).firstNotNullOfOrNull { it }
}

private fun goes(recordings: List<Part.Attachment>, provider: ChatProvider, model: String, title: String, picker: ModelPickerData): RecordingNotice.Goes {
    val lengths = recordings.mapNotNull { it.sound?.durationMs }
    val length = lengths.sum().takeIf { lengths.size == recordings.size }
    val price = picker.catalog?.lookup(provider.baseUrl, provider.format, model)?.price
    val tokens = length?.let { SoundPrices.inputTokens(model, it) }
    val usd = if (price != null && tokens != null) tokens * (price.inputAudio ?: price.input) / TOKENS_PER_PRICE else null
    return RecordingNotice.Goes(provider.name, title, length, usd, unsure = false)
}

/** Prices are per million tokens. */
private const val TOKENS_PER_PRICE = 1_000_000.0

/** These abilities for a message carrying [pending]: a model that listens, but not to this kind of recording or one this long, or whose provider just refused one, can't hear it. */
internal fun ModelCapabilities.forRecordings(pending: List<Part.Attachment>, provider: ChatProvider, model: String): ModelCapabilities {
    val route = provider.hears(model)
    return if (pending.any { AudioInput.problem(it, route) in setOf(AudioHold.TYPE, AudioHold.LENGTH, AudioHold.REFUSED) }) copy(audio = Support.NO) else this
}

/**
 * Under the files waiting in the composer: who gets the recording, how long it is and about what it costs; or why the
 * model won't hear it, with the way to another model. Nothing for a coding agent, which gets files its own way.
 */
@Composable
internal fun ComposerRecordings(attachments: List<Part.Attachment>, settings: ComposerSettings, onSheet: (ControlSheet?) -> Unit) {
    val provider = settings.provider?.takeIf { settings.agents?.chosen == null } ?: return
    val notice = recordingNotice(attachments, provider, settings.controls.model.ifBlank { provider.model }, settings.picker) ?: return
    val resources = LocalResources.current
    val atMost = Formatter.formatShortFileSize(LocalContext.current, AudioInput.MAX_BYTES)
    Column(Modifier.fillMaxWidth().testTag(RECORDINGS_TAG)) {
        SupportingText(
            recordingWords(resources, notice, atMost),
            Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm).semantics { liveRegion = LiveRegionMode.Polite },
        )
        // More sound than one message takes is too much for any model.
        if (notice is RecordingNotice.Stays && notice.why != AudioHold.SIZE) {
            TextButton(onClick = { onSheet(ControlSheet.Model) }, modifier = Modifier.padding(start = Spacing.xs)) {
                Text(stringResource(R.string.chat_sendwarning_choose))
            }
        }
    }
}

/** [notice] in the user's language; [atMost] is the most sound one message takes, as a file size. */
internal fun recordingWords(resources: Resources, notice: RecordingNotice, atMost: String): String = when (notice) {
    is RecordingNotice.Goes -> {
        val provider = resources.providerName(notice.provider)
        val cost = notice.usd?.let { resources.getString(R.string.chat_audio_cost, usdEstimate(resources, it, partial = false)) }
        val details = listOfNotNull(notice.lengthMs?.let { durationLabel(resources, it) }, cost).joinToString(" · ")
        val goes = if (details.isEmpty()) resources.getString(R.string.chat_audio_goes, provider) else resources.getString(R.string.chat_audio_goes_details, provider, details)
        if (notice.unsure) goes + "\n" + resources.getString(R.string.chat_audio_unsure, notice.model) else goes
    }
    is RecordingNotice.Stays -> when (notice.why) {
        AudioHold.TYPE -> resources.getString(R.string.chat_audio_stays_type, notice.model)
        AudioHold.SIZE -> resources.getString(R.string.chat_audio_stays_size, atMost)
        AudioHold.LENGTH -> resources.getString(R.string.chat_audio_stays_length, notice.model, durationLabel(resources, notice.longestMs ?: 0))
        AudioHold.MODEL -> resources.getString(R.string.chat_audio_stays_model, notice.model)
        AudioHold.REFUSED -> resources.getString(R.string.chat_audio_stays_refused, notice.model)
    }
}

/** The line about a waiting recording, for tests. */
internal const val RECORDINGS_TAG = "composer-recordings"

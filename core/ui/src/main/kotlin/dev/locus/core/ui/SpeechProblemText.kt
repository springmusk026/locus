package dev.locus.core.ui

import android.content.res.Resources
import dev.locus.core.llm.SpeechProblem

/** Why the user's own voice couldn't speak, in the app's language (docs/design/voice-mode.md, "Your own voice"). */
fun SpeechProblem.text(resources: Resources): String = resources.getString(
    when (this) {
        SpeechProblem.NO_PROVIDER -> R.string.ui_speech_no_provider
        SpeechProblem.KEY -> R.string.ui_speech_key
        SpeechProblem.BALANCE -> R.string.ui_speech_balance
        SpeechProblem.BUSY -> R.string.ui_speech_busy
        SpeechProblem.NETWORK -> R.string.ui_speech_network
        SpeechProblem.TIMEOUT -> R.string.ui_speech_timeout
        SpeechProblem.NOT_AUDIO -> R.string.ui_speech_not_audio
        SpeechProblem.RETIRED -> R.string.ui_speech_retired
        SpeechProblem.REFUSED -> R.string.ui_speech_refused
    },
)

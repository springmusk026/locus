package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextRange
import dev.locus.core.data.acp.SecretAsk
import dev.locus.core.data.acp.SecretLevel
import dev.locus.core.model.VoiceSettings
import dev.locus.core.ui.AnswerDictation
import dev.locus.core.ui.AnswerMic

/**
 * The message box's dictation ([rememberComposerDictation]) for the answer fields of question cards, a Locus chat's, the
 * browser's and a coding agent's. A question that surely asks for a password or key gets no mic ([SecretAsk]).
 */
@Stable
internal class CardDictation(private val voice: () -> VoiceSettings) : AnswerDictation {
    @Composable
    override fun mic(asks: String, text: () -> String, onText: (String) -> Unit): AnswerMic? {
        if (remember(asks) { SecretAsk.level(asks) } == SecretLevel.CERTAIN) return null
        val dictation = rememberComposerDictation(voice()) { words ->
            val now = text()
            onText(now + dictatedPiece(now, TextRange(now.length), words).second)
        }
        return if (dictation.available) CardMic(dictation) else null
    }
}

private class CardMic(private val dictation: ComposerDictation) : AnswerMic {
    override val partial: String get() = dictation.partial

    override fun finish() {
        dictation.finish()
    }

    @Composable
    override fun Button() = ComposerMic(
        dictation.listening,
        ComposerSendActions(onSend = {}, onStop = {}, onListen = dictation.start, onVoiceMode = null, onListenStop = dictation.actions.onStop),
    )

    @Composable
    override fun Strip() = DictationStrip(dictation.state, dictation.actions)
}

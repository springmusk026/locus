package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.floatingSurface
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.ui.AnswerDictation
import dev.locus.core.ui.AnswerMic
import dev.locus.core.ui.LocalAnswerDictation
import dev.locus.core.ui.QuestionCard
import dev.locus.feature.chat.agents.ExternalQuestionActions
import dev.locus.feature.chat.agents.ExternalQuestionCard
import dev.locus.feature.chat.voice.VoiceFix
import dev.locus.feature.chat.voice.rememberVoiceWords
import org.junit.Test
import org.robolectric.annotation.Config

/** The message box while dictation listens, and what it says when it stopped (docs/design/voice-mode.md, "Dictation in the message box"). */
class DictationScreenshots : ScreenshotTest() {

    /** The composer's parts as [LocusComposer] puts them together, in a given state of dictation. */
    @Composable
    private fun Box(text: String, state: DictationState, canSend: Boolean = text.isNotEmpty()) {
        val listening = state is DictationState.Listening
        val flags = ComposerFlags(enabled = true, running = false, answering = false, aside = false, asking = false, canSend = canSend, canListen = true, imeSend = false, listening = listening)
        Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm).floatingSurface()) {
            DictationStrip(state, DictationActions(onPhoneScreen = {}))
            ComposerFieldRow(
                text, flags, ComposerPlaceholder(stringResource(R.string.chat_composer_placeholder), planMode = false), {}, remember { FocusRequester() },
                panels = emptyList(), state = rememberComposerTextState(text) {}, attach = {},
            )
            ComposerControlRow(Fx.settings, ComposerActions(), flags, {}, null, ComposerSendActions({}, {}, {}, null))
        }
    }

    @Composable
    private fun Listening(said: String, saying: String, long: String) = Surface {
        Column(Modifier.padding(vertical = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            Box("", DictationState.Listening())
            Box(said, DictationState.Listening(saying))
            Box("", DictationState.Listening(long), canSend = true)
        }
    }

    @Composable
    private fun Stopped(said: String) = Surface {
        val words = rememberVoiceWords()
        Column(Modifier.padding(vertical = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            Box(said, DictationState.Off)
            Box(said, DictationState.Stopped(stringResource(R.string.chat_dictation_interrupted)))
            Box("", DictationState.NeedsMic)
            Box("", DictationState.Stopped(words.noLanguage, VoiceFix.SPEECH_SETTINGS))
        }
    }

    private val english = Triple(
        "Move the meeting to Thursday.", "and ask Ana whether the room is free",
        "so what I would like is a short summary of the report, first the three numbers that changed since last month, then what we " +
            "decided about the budget, and at the end the open questions, each with the name of the person who said they would answer it",
    )

    @Test
    fun listening() = snap("dictation-listening", heightDp = 1000) { Listening(english.first, english.second, english.third) }

    @Test
    fun stopped() = snap("dictation-stopped", heightDp = 1800) { Stopped(english.first) }

    @Test
    @Config(qualifiers = "+ar")
    fun listeningArabic() = snap("dictation-listening-ar", heightDp = 1000) {
        Listening("انقل الاجتماع إلى يوم الخميس.", "واسأل Ana هل الغرفة متاحة", "أريد ملخصًا قصيرًا للتقرير، أولًا الأرقام الثلاثة التي تغيرت منذ الشهر الماضي، ثم ما قررناه بشأن الميزانية، وفي النهاية الأسئلة المفتوحة مع اسم الشخص الذي قال إنه سيجيب عنها")
    }

    @Test
    @Config(qualifiers = "+ar")
    fun stoppedArabic() = snap("dictation-stopped-ar", heightDp = 1800) { Stopped("انقل الاجتماع إلى يوم الخميس.") }

    /** The same mic in the question cards' answer fields: a Locus question in the browser, and a coding agent's form. */
    private fun mic(listening: DictationState) = object : AnswerDictation {
        @Composable
        override fun mic(asks: String, text: () -> String, onText: (String) -> Unit) = object : AnswerMic {
            override val partial = ""
            override fun finish() = Unit

            @Composable
            override fun Button() = ComposerMic(listening is DictationState.Listening, ComposerSendActions({}, {}, {}, null))

            @Composable
            override fun Strip() = DictationStrip(listening, DictationActions(onPhoneScreen = {}))
        }
    }

    @Composable
    private fun Cards(state: DictationState) = CompositionLocalProvider(LocalAnswerDictation provides mic(state)) {
        Surface {
            Column(Modifier.padding(vertical = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                QuestionCard(UserQuestion("c", "q", "What should the page say?"), onAnswer = { _, _ -> }, Modifier.padding(horizontal = Spacing.lg), composerBelow = false)
                val form = AcpElicitation(AcpElicitation.Mode.FORM, "How should it look?", sessionId = "s", fields = listOf(AcpElicitField.Text("t", "Title", required = true)))
                ExternalQuestionCard(ExternalQuestion(1, form), "Claude", ExternalQuestionActions())
            }
        }
    }

    @Test
    fun cards() = snap("dictation-cards", heightDp = 1100) { Cards(DictationState.Off) }

    @Test
    fun cardsListening() = snap("dictation-cards-listening", heightDp = 1400) { Cards(DictationState.Listening(english.second)) }

    @Test
    @Config(qualifiers = "+ar")
    fun cardsListeningArabic() = snap("dictation-cards-listening-ar", heightDp = 1400) { Cards(DictationState.Listening("واسأل Ana هل الغرفة متاحة")) }
}

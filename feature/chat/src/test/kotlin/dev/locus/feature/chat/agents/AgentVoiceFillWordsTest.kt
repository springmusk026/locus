package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.ExternalTranscript
import org.junit.Test
import kotlin.test.assertEquals

/** What [agentVoiceAgent] says it filled in (#828): the choice or the text as speech, in the app's words. */
class AgentVoiceFillWordsTest {

    private val transcript = ExternalTranscript(listOf(ExternalItem.User("u0", "Set up the app", 0)), next = 1)

    private fun choices(message: String, vararg titles: String) = AcpElicitation(
        AcpElicitation.Mode.FORM, message, sessionId = "s1",
        fields = listOf(
            AcpElicitField.Choice("question_0", "Choice", options = titles.map { AcpElicitOption(it, it) }),
            AcpElicitField.Text("question_0_custom", "Other"),
        ),
    )

    @Test
    fun `what voice says back for a fill is speech, uncapped, in the app's word for a link`() {
        val state = ExternalChatState(phase = ExternalPhase.Working(1), transcript = transcript, questions = listOf(ExternalQuestion(3, choices("Which?", "https://example.com/a", "SQLite"))))
        val agent = agentVoiceAgent({ state }, ExternalChatActions(), onSend = {}, words = AgentVoiceWords(link = "enlace", secret = "un secreto")) { _, _ -> }
        assertEquals("enlace", agent.fill(questionKey(state.questions.single()), "the first"))
        val long = "Postgres " + (1..40).joinToString(" ") { "word$it" }
        val other = state.copy(questions = listOf(ExternalQuestion(4, AcpElicitation(AcpElicitation.Mode.FORM, "Notes?", sessionId = "s1", fields = listOf(AcpElicitField.Text("notes", "Notes"))))))
        val notes = agentVoiceAgent({ other }, ExternalChatActions(), onSend = {}) { _, _ -> }
        assertEquals(long, notes.fill(questionKey(other.questions.single()), long), "not cut at 140 characters")
        assertEquals("the password is a secret", notes.fill(questionKey(other.questions.single()), "the password is hunter2"))
    }

    @Test
    fun `the echo of a picked option isn't read as Markdown (review 9)`() {
        val state = ExternalChatState(phase = ExternalPhase.Working(1), transcript = transcript, questions = listOf(ExternalQuestion(3, choices("Which?", "> 1 GB", "# of retries", "src/app/Main.kt"))))
        val agent = agentVoiceAgent({ state }, ExternalChatActions(), onSend = {}) { _, _ -> }
        val key = questionKey(state.questions.single())
        assertEquals("> 1 GB", agent.fill(key, "the first"))
        assertEquals("# of retries", agent.fill(key, "the second"))
        assertEquals("Main.kt", agent.fill(key, "the third"))
    }
}

package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.model.VoicePause
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.voice.SpeechKind
import dev.locus.feature.chat.voice.VoiceAgent
import dev.locus.feature.chat.voice.VoiceAgentView
import dev.locus.feature.chat.voice.VoiceEars
import dev.locus.feature.chat.voice.VoiceMouth
import dev.locus.feature.chat.voice.VoicePhase
import dev.locus.feature.chat.voice.VoiceRules
import dev.locus.feature.chat.voice.VoiceSession
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Voice mode opened (or recreated by a rotation) while a coding agent writes its answer: the answer being written is
 * the one awaited, through the chat's state as the screen serves it ([forScreen], which blanks the text being written).
 */
class AgentVoiceSessionTest {

    private class Ears : VoiceEars {
        override fun listen() = Unit
        override fun stop() = Unit
        override fun cancel() = Unit
    }

    private class Mouth : VoiceMouth {
        val said = mutableListOf<Pair<String, Int>>()
        override fun speak(text: String, id: Int) { said += text to id }
        override fun stop() = Unit
    }

    private class Agent : VoiceAgent {
        override fun send(text: String) = Unit
        override fun answer(callId: String, approved: Boolean) = Unit
    }

    private val name = "Claude Code"
    private val mouth = Mouth()

    private fun session(settings: VoiceSettings = VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false)) = VoiceSession(Ears(), mouth, Agent(), { 0L }, settings, rules = VoiceRules.AGENT)

    private fun view(state: ExternalChatState): VoiceAgentView = agentVoiceView(state.forScreen(), name)

    private fun state(vararg items: ExternalItem, phase: ExternalPhase = ExternalPhase.Ready) =
        ExternalChatState(phase = phase, transcript = ExternalTranscript(items.toList()))

    private val before = arrayOf(ExternalItem.User("u0", "first", 0), ExternalItem.Agent("a0", "The first answer."), ExternalItem.User("u1", "second", 1))

    @Test
    fun `the baseline is the reply before the running turn's own message`() {
        val writing = view(state(*before, ExternalItem.Agent("a1", "The second ans"), phase = ExternalPhase.Working(5)))
        assertEquals("a1", writing.replyKey)
        assertEquals("a0", writing.turnBaseline)
        assertNull(view(state(ExternalItem.User("u0", "first", 0), phase = ExternalPhase.Working(5))).turnBaseline)
    }

    @Test
    fun `opened while the agent writes its answer, that answer is read when the turn ends`() {
        val s = session()
        s.onAgent(view(state(*before, ExternalItem.Agent("a1", "The second ans"), phase = ExternalPhase.Working(5))))
        s.start()
        assertIs<VoicePhase.Working>(s.phase.value)
        s.onAgent(view(state(*before, ExternalItem.Agent("a1", "The second answer."))))
        assertEquals(VoicePhase.Speaking("The second answer.", SpeechKind.REPLY), s.phase.value)
    }

    @Test
    fun `opened while the agent writes, the answer is owed when the queue goes straight on`() {
        val s = session()
        s.onAgent(view(state(*before, ExternalItem.Agent("a1", "The second ans"), phase = ExternalPhase.Working(5))))
        s.start()
        s.onAgent(view(state(*before, ExternalItem.Agent("a1", "The second answer."), ExternalItem.User("u2", "third", 2), phase = ExternalPhase.Working(9))))
        assertEquals(VoicePhase.Speaking("The second answer.", SpeechKind.REPLY), s.phase.value)
    }

    @Test
    fun `a turn started from the chat while voice mode waits reads that turn's answer`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, autoListen = false, spokenStatus = false))
        val idle = state(ExternalItem.User("u0", "first", 0), ExternalItem.Agent("a0", "The first answer."))
        s.onAgent(view(idle))
        s.start()
        // Sent from the chat's box, and its first words already in the same update.
        s.onAgent(view(state(*before, ExternalItem.Agent("a1", "The sec"), phase = ExternalPhase.Working(5))))
        s.onAgent(view(state(*before, ExternalItem.Agent("a1", "The second answer."))))
        assertEquals("The second answer.", mouth.said.last().first)
    }
}

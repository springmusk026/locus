package dev.locus.feature.chat.voice

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.VoicePause
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.OwnSpeech
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Pausing to think (docs/design/voice-mode.md): speech joined across recognition sessions, on virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoicePauseTest {

    private class Mouth : VoiceMouth {
        val said = mutableListOf<Pair<String, Int>>()
        override fun speak(text: String, id: Int) { said += text to id }
        override fun stop() = Unit
    }

    private class Agent : VoiceAgent {
        val sent = mutableListOf<String>()
        val answers = mutableListOf<Boolean>()
        var stops = 0
        override fun send(text: String) { sent += text }
        override fun answer(callId: String, approved: Boolean) { answers += approved }
        override fun stop() { stops++ }
    }

    private class Ears : VoiceEars {
        var open = false
        var patient = false
        var listens = 0
        var stops = 0
        var onStop: () -> Unit = {}
        override fun listen() = listen(false)
        override fun listen(patient: Boolean) {
            this.patient = patient
            open = true
            listens++
        }
        override fun stop() {
            stops++
            onStop()
        }
        override fun cancel() { open = false }
    }

    private val ears = Ears()
    private val mouth = Mouth()
    private val agent = Agent()

    private fun TestScope.session(pause: VoicePause = VoicePause.LONGER, rules: VoiceRules = VoiceRules()): VoiceSession {
        val s = VoiceSession(ears, mouth, agent, { currentTime }, VoiceSettings(spokenStatus = false, pause = pause), rules = rules)
        backgroundScope.launch { s.keepTime() }
        s.start()
        return s
    }

    /** Someone says [text] over [ms], and the recognizer ends its session [endsAfter] ms into the silence. */
    private fun TestScope.say(s: VoiceSession, text: String, ms: Long = 1_000, endsAfter: Long = 1_200) {
        s.heardSpeech()
        advanceTimeBy(ms)
        s.heardPartial(text)
        advanceTimeBy(endsAfter)
        ears.open = false
        s.heard(text)
    }

    private val VoiceSession.shown get() = (phase.value as VoicePhase.Listening).partial

    @Test
    fun `two minutes of talking with 3 second pauses is one message`() = runTest {
        val s = session()
        val parts = List(20) { "part number $it" }
        parts.forEach { part ->
            say(s, part, ms = 3_000)
            // The rest of the 3 s pause: the microphone is open for whatever comes next.
            assertTrue(ears.open && ears.patient)
            advanceTimeBy(1_800)
            assertTrue(agent.sent.isEmpty(), "sent at $currentTime")
        }
        assertTrue(currentTime >= 119_000)
        assertEquals(parts.joinToString(" "), s.shown)
        advanceTimeBy(VoiceTurn.PAUSE_MS)
        assertEquals(listOf(parts.joinToString(" ")), agent.sent)
        assertFalse(ears.open)
        // What the recognizer still had to say about it isn't a second message.
        s.heard("part number 19")
        s.hearFailed(HearError.NoSpeech)
        advanceTimeBy(60_000)
        assertEquals(1, agent.sent.size)
    }

    @Test
    fun `the pause counts from the last word, not from when the recognizer noticed it`() = runTest {
        val s = session()
        say(s, "what's the weather", endsAfter = 1_200)
        advanceTimeBy(VoiceTurn.PAUSE_MS - 1_200 - 1)
        assertTrue(agent.sent.isEmpty())
        advanceTimeBy(VoiceSession.TICK_MS + 1)
        assertEquals(listOf("what's the weather"), agent.sent)
    }

    @Test
    fun `a recognizer that sits through the whole pause itself isn't waited for twice`() = runTest {
        val s = session()
        say(s, "What's the weather?", endsAfter = 3_999)
        advanceTimeBy(VoiceSession.TICK_MS + 1)
        assertEquals(listOf("What's the weather?"), agent.sent)
    }

    @Test
    fun `sending as soon as I pause is as before`() = runTest {
        val s = session(VoicePause.QUICK)
        assertFalse(ears.patient)
        say(s, "what's the weather")
        assertEquals(listOf("what's the weather"), agent.sent)
    }

    @Test
    fun `waiting for a tap sends nothing by itself, and the words outlive the microphone`() = runTest {
        val s = session(VoicePause.TAP)
        say(s, "first")
        advanceTimeBy(20_000)
        say(s, "second")
        advanceTimeBy(VoiceTurn.SILENCE_MS)
        assertEquals(VoicePhase.Paused(VoiceWords().pausedSilence, "first second"), s.phase.value)
        assertFalse(ears.open)
        assertTrue(agent.sent.isEmpty())
        s.tap()
        assertEquals("first second", s.shown)
        say(s, "third")
        s.tap()
        assertEquals(listOf("first second third"), agent.sent)
    }

    @Test
    fun `a tap in the pause sends at once, and once`() = runTest {
        val s = session()
        say(s, "call mum")
        s.tap()
        s.tap()
        assertEquals(listOf("call mum"), agent.sent)
    }

    @Test
    fun `a tap mid-word waits for the recognizer's last words, but not for long`() = runTest {
        val s = session()
        say(s, "call mum")
        s.heardPartial("and da")
        s.tap()
        assertEquals(1, ears.stops)
        assertTrue(agent.sent.isEmpty())
        s.heard("and dad")
        assertEquals(listOf("call mum and dad"), agent.sent)

        // One that never answers: what was seen on screen goes.
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Done."))
        s.spoken(mouth.said.last().second)
        s.heardPartial("thank you")
        s.tap()
        advanceTimeBy(2_300)
        assertEquals("thank you", agent.sent.last())
    }

    @Test
    fun `a tap before anything was said doesn't cut the next sentence short`() = runTest {
        val s = session()
        s.tap()
        s.hearFailed(HearError.NoSpeech)
        say(s, "remind me")
        assertTrue(agent.sent.isEmpty())
        assertEquals("remind me", s.shown)
    }

    @Test
    fun `someone who starts again just before the time is up isn't cut off`() = runTest {
        val s = session()
        say(s, "book a table")
        advanceTimeBy(2_700)
        s.heardSpeech()
        advanceTimeBy(3_000)
        assertTrue(agent.sent.isEmpty())
        s.heardPartial("for four")
        s.heard("for four")
        advanceTimeBy(VoiceTurn.PAUSE_MS + VoiceSession.TICK_MS)
        assertEquals(listOf("book a table for four"), agent.sent)
    }

    @Test
    fun `a noise after the message doesn't hold it forever`() = runTest {
        val s = session()
        say(s, "book a table")
        s.heardSpeech()
        ears.onStop = { s.hearFailed(HearError.NoSpeech) }
        advanceTimeBy(11_000)
        assertEquals(listOf("book a table"), agent.sent)
    }

    @Test
    fun `a recognizer that says nothing about sounds is asked for its words before the message goes`() = runTest {
        val s = session()
        // No partials and no start of speech: only results.
        s.heard("book a table")
        ears.onStop = { s.heard("for four") }
        advanceTimeBy(VoiceTurn.PAUSE_MS + VoiceSession.TICK_MS)
        assertTrue(agent.sent.isEmpty())
        ears.onStop = { s.hearFailed(HearError.NoSpeech) }
        advanceTimeBy(VoiceTurn.PAUSE_MS + VoiceSession.TICK_MS)
        assertEquals(listOf("book a table for four"), agent.sent)
    }

    @Test
    fun `a television that never stops talking ends in a pause, not in a message`() = runTest {
        val s = session()
        while (currentTime < VoiceTurn.LONGEST_MS + 5_000 && s.phase.value is VoicePhase.Listening) say(s, "and now the news")
        assertIs<VoicePhase.Paused>(s.phase.value)
        assertFalse(ears.open)
        assertTrue(agent.sent.isEmpty())
    }

    @Test
    fun `a noisy room without words turns the microphone off`() = runTest {
        val s = session()
        s.heardSpeech()
        advanceTimeBy(VoiceTurn.STUCK_MS + 3_000)
        assertEquals(VoicePhase.Idle(VoiceWords().nothingHeard), s.phase.value)
        assertFalse(ears.open)
    }

    @Test
    fun `a recognizer that is busy or fails between two parts loses nothing`() = runTest {
        val s = session()
        say(s, "call mum")
        s.hearFailed(HearError.Busy)
        val listens = ears.listens
        advanceTimeBy(VoiceSession.TICK_MS * 2)
        assertEquals(listens + 1, ears.listens)
        say(s, "at six")
        s.hearFailed(HearError.Failed("No connection."))
        assertIs<VoicePhase.Failed>(s.phase.value)
        s.tap()
        assertEquals("call mum at six", s.shown)
        // Kept words don't go by themselves: only with more words, or a tap.
        advanceTimeBy(10_000)
        assertTrue(agent.sent.isEmpty())
        s.tap()
        assertEquals(listOf("call mum at six"), agent.sent)
    }

    @Test
    fun `words shown but refused at the end count`() = runTest {
        val s = session()
        s.heardPartial("call mum")
        s.hearFailed(HearError.NoSpeech)
        advanceTimeBy(VoiceTurn.PAUSE_MS + VoiceSession.TICK_MS)
        assertEquals(listOf("call mum"), agent.sent)
    }

    @Test
    fun `a call mid-sentence keeps the words`() = runTest {
        val s = session()
        say(s, "call mum")
        advanceTimeBy(2_100)
        s.focusLost(transient = true)
        assertEquals(VoicePhase.Paused(VoiceWords().pausedTransient, "call mum"), s.phase.value)
        advanceTimeBy(600_000)
        s.focusGained()
        advanceTimeBy(10_000)
        assertTrue(agent.sent.isEmpty())
        say(s, "at six")
        advanceTimeBy(VoiceTurn.PAUSE_MS)
        assertEquals(listOf("call mum at six"), agent.sent)
    }

    @Test
    fun `words not sent yet survive the screen being recreated`() = runTest {
        val old = session()
        say(old, "call mum")
        val saved = old.unsent
        old.end()
        val s = VoiceSession(ears, mouth, agent, { currentTime }, VoiceSettings(spokenStatus = false))
        s.start(saved)
        assertEquals("call mum", s.shown)
    }

    @Test
    fun `a recognizer that gives parts keeps its one session open`() = runTest {
        val s = session()
        s.heardPartial("call mum")
        s.heardSegment("Call mum.")
        advanceTimeBy(3_000)
        s.heardPartial("at six")
        s.heardSegment("At six.")
        assertEquals("Call mum. At six.", s.shown)
        assertEquals(1, ears.listens)
        s.heardEnd()
        assertEquals(2, ears.listens)
        advanceTimeBy(VoiceTurn.PAUSE_MS + VoiceSession.TICK_MS)
        assertEquals(listOf("Call mum. At six."), agent.sent)
    }

    @Test
    fun `a recognizer that repeats its parts in the whole result isn't heard twice`() = runTest {
        val s = session()
        s.heardSegment("Call mum at six")
        s.heard("Call mum at six and bring cake")
        assertEquals("Call mum at six and bring cake", s.shown)
    }

    @Test
    fun `parts are joined as the language writes them`() {
        assertEquals("no no", Heard(before = "no", partial = "no").text)
        assertEquals("明天提醒我浇花", Heard(before = "明天提醒我", partial = "浇花").text)
        assertEquals("offen ist", Heard(parts = "offen", partial = "ist").text)
    }

    @Test
    fun `holding the circle waits however long, and letting go sends`() = runTest {
        for (pause in VoicePause.entries) {
            agent.sent.clear()
            val s = session(pause)
            s.hold()
            say(s, "let me think")
            advanceTimeBy(15_000)
            say(s, "yes, Lisbon")
            assertTrue(agent.sent.isEmpty(), "$pause")
            s.release()
            assertEquals(listOf("let me think yes, Lisbon"), agent.sent, "$pause")
            s.end()
        }
    }

    @Test
    fun `an approval's answer never waits or joins, whatever the setting`() = runTest {
        for (pause in VoicePause.entries) {
            agent.answers.clear()
            val s = session(pause)
            s.onAgent(VoiceAgentView(running = true, approval = ApprovalRequest("chat", "c1", "run_command", ToolRisk.EXECUTE, "Run `ls`", "{}", flags = emptySet(), lineSaysAll = true)))
            s.spoken(mouth.said.last().second)
            assertFalse(ears.patient)
            s.hold()
            s.heard("no")
            assertEquals(listOf(false), agent.answers, "$pause")
            s.end()
        }
    }

    @Test
    fun `a stop word stops a coding agent at once`() = runTest {
        val s = session(rules = VoiceRules.AGENT)
        s.onAgent(VoiceAgentView(running = true, turn = 1))
        s.tap()
        s.heardPartial("stop")
        s.heard("stop")
        assertEquals(1, agent.stops)
        assertTrue(agent.sent.isEmpty())
    }

    @Test
    fun `talking over a reply joins its pauses too, with the phone's voice and the user's own`() = runTest {
        for (own in listOf(false, true)) {
            agent.sent.clear()
            var s: VoiceSession? = null
            val speech = OwnSpeech({ _, _ -> ByteArray(1) }, object : dev.locus.core.data.speech.SpeechPlayer {
                override suspend fun play(audio: ByteArray, rate: Float) = kotlinx.coroutines.awaitCancellation()
            }) {}.apply { settings = VoiceSettings(own = OwnVoice(on = own, providerId = "p", model = "m")) }
            s = VoiceSession(ears, OwnMouth(mouth, speech, backgroundScope, "a secret") { s?.spoken(it) }, agent, { currentTime }, VoiceSettings(spokenStatus = false))
            backgroundScope.launch { s.keepTime() }
            s.start()
            say(s, "hi")
            s.tap()
            s.onAgent(VoiceAgentView(running = true))
            s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "The weather is sunny."))
            runCurrent()
            assertIs<VoicePhase.Speaking>(s.phase.value)
            s.heardPartial("what about")
            s.heard("what about")
            advanceTimeBy(2_000)
            say(s, "Lisbon tomorrow")
            advanceTimeBy(VoiceTurn.PAUSE_MS)
            assertEquals(listOf("hi", "what about Lisbon tomorrow"), agent.sent, "own voice: $own")
            s.end()
        }
    }
}

package dev.locus.feature.chat.voice

import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.VoicePause
import dev.locus.core.model.VoiceSettings
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VoiceSessionTest {

    private class Ears : VoiceEars {
        var listens = 0
        var stops = 0
        var cancels = 0
        override fun listen() { listens++ }
        override fun stop() { stops++ }
        override fun cancel() { cancels++ }
    }

    private class Mouth : VoiceMouth {
        val said = mutableListOf<Pair<String, Int>>()
        var stops = 0
        val lastId get() = said.last().second
        val lastText get() = said.last().first
        override fun speak(text: String, id: Int) { said += text to id }
        override fun stop() { stops++ }
    }

    private class Agent : VoiceAgent {
        val sent = mutableListOf<String>()
        val answers = mutableListOf<Pair<String, Boolean>>()
        override fun send(text: String) { sent += text }
        override fun answer(callId: String, approved: Boolean) { answers += callId to approved }
    }

    private var clock = 0L
    private val ears = Ears()
    private val mouth = Mouth()
    private val agent = Agent()

    private fun session(settings: VoiceSettings = VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false)) =
        VoiceSession(ears, mouth, agent, { clock }, settings)

    private fun approval(id: String = "c1", flags: Set<ApprovalFlag>? = emptySet(), note: String? = null) =
        ApprovalRequest("chat", id, "run_command", ToolRisk.EXECUTE, "Run `npm test`", "{}", reviewerNote = note, flags = flags, lineSaysAll = true)

    /** Finishes whatever is being said. */
    private fun VoiceSession.done() = spoken(mouth.lastId)

    @Test
    fun `the loop listens, sends, speaks the reply and listens again`() {
        val s = session()
        s.onAgent(VoiceAgentView(replyKey = "r0", replyText = "Old"))
        s.start()
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
        s.heardPartial("what's the")
        assertEquals(VoicePhase.Listening("what's the", ListenFor.MESSAGE), s.phase.value)
        s.heard("what's the weather")
        assertEquals(listOf("what's the weather"), agent.sent)
        assertIs<VoicePhase.Working>(s.phase.value)
        s.onAgent(VoiceAgentView(running = true, replyKey = "r0", replyText = "Old"))
        s.onAgent(VoiceAgentView(running = false, replyKey = "r1", replyText = "**Sunny**, 20 degrees.\n\n```\ncode\n```"))
        val speaking = assertIs<VoicePhase.Speaking>(s.phase.value)
        assertEquals(SpeechKind.REPLY, speaking.kind)
        assertEquals("Sunny, 20 degrees.", mouth.lastText)
        s.done()
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
    }

    @Test
    fun `with auto-listen off it waits for a tap after the reply`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, autoListen = false, spokenStatus = false))
        s.start()
        assertEquals(VoicePhase.Idle(VoiceWords().tapToTalk), s.phase.value)
        s.tap()
        assertIs<VoicePhase.Listening>(s.phase.value)
    }

    @Test
    fun `an earlier run's error isn't read as this message's`() {
        val s = session()
        s.onAgent(VoiceAgentView(error = "old failure", replyKey = "r0"))
        s.start()
        s.heard("hello")
        // The runner hasn't started yet; the stale error must not be spoken.
        s.onAgent(VoiceAgentView(error = "old failure", replyKey = "r0"))
        assertEquals(VoicePhase.Working("Sending"), s.phase.value)
        assertTrue(mouth.said.isEmpty())
    }

    @Test
    fun `a run that never starts points at the chat screen`() {
        val s = session()
        s.start()
        s.heard("hello")
        clock += VoiceSession.START_WAIT_MS
        s.tick()
        assertIs<VoicePhase.Failed>(s.phase.value)
    }

    @Test
    fun `an error ending the run is spoken`() {
        val s = session()
        s.start()
        s.heard("hello")
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(running = false, error = "Rate limited"))
        assertTrue("Rate limited" in mouth.lastText)
    }

    @Test
    fun `a run without a reply ends after a wait`() {
        val s = session()
        s.start()
        s.heard("hello")
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(running = false))
        assertEquals(VoicePhase.Working("Finishing"), s.phase.value)
        clock += VoiceSession.REPLY_WAIT_MS
        s.tick()
        assertEquals(VoiceWords().noReply, mouth.lastText)
    }

    @Test
    fun `tapping while Locus talks stops it and listens (barge-in by tap)`() {
        val s = session()
        s.start()
        s.heard("hi")
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "A long answer."))
        assertIs<VoicePhase.Speaking>(s.phase.value)
        val stops = mouth.stops
        s.tap()
        assertEquals(stops + 1, mouth.stops)
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
    }

    @Test
    fun `speaking over Locus interrupts it, but its own echo doesn't`() {
        val s = session()
        s.start()
        s.heard("hi")
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "The weather in Paris is sunny today."))
        val listensBefore = ears.listens
        assertTrue(listensBefore > 0)
        // Its own words through the speaker: ignored.
        s.heardPartial("weather in Paris")
        assertIs<VoicePhase.Speaking>(s.phase.value)
        // The user: two words not in the reply.
        val stops = mouth.stops
        s.heardPartial("stop, what about London")
        assertEquals(stops + 1, mouth.stops)
        assertEquals(VoicePhase.Listening("stop, what about London", ListenFor.MESSAGE), s.phase.value)
        s.heard("what about London")
        assertEquals("what about London", agent.sent.last())
    }

    @Test
    fun `barge-in by voice can be switched off`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, interruptByVoice = false, spokenStatus = false))
        s.start()
        s.heard("hi")
        s.onAgent(VoiceAgentView(running = true))
        val listens = ears.listens
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Answer."))
        assertEquals(listens, ears.listens)
    }

    @Test
    fun `speaking while the agent works sends a mid-task note`() {
        val s = session()
        s.start()
        s.heard("build the app")
        s.onAgent(VoiceAgentView(running = true, activeTool = "run_command"))
        assertEquals(VoicePhase.Working("Running a command"), s.phase.value)
        s.tap()
        s.heard("also run the tests")
        assertEquals(listOf("build the app", "also run the tests"), agent.sent)
        assertEquals(VoiceWords().noteAck, mouth.lastText)
        s.done()
        assertIs<VoicePhase.Working>(s.phase.value)
    }

    @Test
    fun `spoken status says what tools run, not too often`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, spokenStatus = true))
        s.start()
        s.heard("build it")
        s.onAgent(VoiceAgentView(running = true, activeTool = "run_command"))
        assertEquals("Working on it. Running a command.", mouth.lastText)
        s.done()
        s.onAgent(VoiceAgentView(running = true, activeTool = "web_search"))
        assertEquals(1, mouth.said.size)
        clock += VoiceSession.STATUS_GAP_MS
        s.onAgent(VoiceAgentView(running = true, activeTool = "web_read"))
        assertEquals("Reading a page.", mouth.lastText)
    }

    @Test
    fun `a plain Ask approval is answered by allow then confirm`() {
        val s = session()
        s.start()
        s.heard("list files")
        s.onAgent(VoiceAgentView(running = true, approval = approval()))
        assertEquals("Locus wants to: Run npm test. Say allow, or deny.", mouth.lastText)
        s.done()
        assertEquals(VoicePhase.Listening("", ListenFor.APPROVAL), s.phase.value)
        s.heard("yes allow it")
        assertTrue(agent.answers.isEmpty(), "allow alone never approves")
        assertEquals(VoiceWords().confirmPrompt, mouth.lastText)
        s.done()
        assertEquals(VoicePhase.Listening("", ListenFor.CONFIRM), s.phase.value)
        s.heard("confirm")
        assertEquals(listOf("chat/c1" to true), agent.answers)
    }

    @Test
    fun `deny needs no confirmation`() {
        val s = session()
        s.start()
        s.onAgent(VoiceAgentView(running = true, approval = approval()))
        s.done()
        s.heard("no, don't")
        assertEquals(listOf("chat/c1" to false), agent.answers)
    }

    @Test
    fun `yes at the confirm step is not enough, and unclear answers go to the screen`() {
        val s = session()
        s.start()
        s.onAgent(VoiceAgentView(running = true, approval = approval()))
        s.done()
        s.heard("allow")
        s.done()
        s.heard("yes")
        assertTrue(agent.answers.isEmpty())
        s.done()
        s.heard("banana")
        assertTrue(agent.answers.isEmpty())
        assertEquals(VoiceWords().unclearTap, mouth.lastText)
        s.done()
        assertIs<VoicePhase.TapApproval>(s.phase.value)
    }

    @Test
    fun `a tainted, reviewer-flagged, payment-like or unknown approval refuses voice`() {
        for (request in listOf(
            approval(flags = setOf(ApprovalFlag.TAINTED)),
            approval(note = "Sends the file to an unknown host"),
            approval(flags = setOf(ApprovalFlag.MUST_CONFIRM)),
            approval(flags = null),
        )) {
            val e = Ears()
            val m = Mouth()
            val a = Agent()
            val s = VoiceSession(e, m, a, { clock }, VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false))
            s.start()
            s.onAgent(VoiceAgentView(running = true, approval = request))
            assertTrue("Tap Allow or Deny" in m.lastText, m.lastText)
            s.spoken(m.lastId)
            assertIs<VoicePhase.TapApproval>(s.phase.value)
            // Whatever is said now changes nothing.
            s.heard("allow")
            s.heard("confirm")
            assertTrue(a.answers.isEmpty())
            assertIs<VoicePhase.TapApproval>(s.phase.value)
        }
    }

    @Test
    fun `a memory approval is left on the screen, pending, whatever is said`() {
        // "Ask before saving to memory = Always" makes memory_save a plain Ask (no flags): voice still won't answer it.
        val memory = ApprovalRequest(
            "chat", "m1", "memory_save", ToolRisk.WRITE, "Remember “coffee”", "{}", flags = emptySet(),
            preview = dev.locus.core.agent.ApprovalPreview(
                emptyList(),
                memory = dev.locus.core.agent.MemoryChange(dev.locus.core.agent.MemoryChange.Kind.NEW, "coffee", summary = "Likes oat milk", content = "Oat milk."),
            ),
        )
        val s = session()
        s.start()
        s.onAgent(VoiceAgentView(running = true, approval = memory))
        assertTrue("what Locus remembers" in mouth.lastText && "Tap Allow or Deny on the screen." in mouth.lastText, mouth.lastText)
        s.done()
        assertIs<VoicePhase.TapApproval>(s.phase.value)
        for (said in listOf("allow", "confirm", "yes go ahead", "deny", "no")) s.heard(said)
        // Nothing answered: the card waits for a tap.
        assertTrue(agent.answers.isEmpty())
        assertIs<VoicePhase.TapApproval>(s.phase.value)
    }

    @Test
    fun `the approval prompt's own allow coming back through the mic can't approve`() {
        val s = session()
        s.start()
        s.onAgent(VoiceAgentView(running = true, approval = approval()))
        // Barge-in ear open while the prompt plays; it hears the prompt.
        s.heard("allow")
        s.heardPartial("say allow or deny")
        assertIs<VoicePhase.Speaking>(s.phase.value)
        assertTrue(agent.answers.isEmpty())
    }

    @Test
    fun `an approval answered on screen drops the voice prompt`() {
        val s = session()
        s.start()
        s.onAgent(VoiceAgentView(running = true, approval = approval()))
        s.done()
        assertEquals(VoicePhase.Listening("", ListenFor.APPROVAL), s.phase.value)
        s.onAgent(VoiceAgentView(running = true))
        assertIs<VoicePhase.Working>(s.phase.value)
    }

    @Test
    fun `long silence turns the microphone off and waits for a tap`() {
        val s = session()
        s.start()
        clock += 5_000
        s.hearFailed(HearError.NoSpeech)
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
        clock += VoiceSession.SILENCE_END_MS
        s.hearFailed(HearError.NoSpeech)
        assertEquals(VoicePhase.Idle(VoiceWords().nothingHeard), s.phase.value)
        s.tap()
        assertIs<VoicePhase.Listening>(s.phase.value)
    }

    @Test
    fun `recognizer errors stop the loop until a tap, busy retries once`() {
        val s = session()
        s.start()
        val listens = ears.listens
        s.hearFailed(HearError.Busy)
        s.tick()
        assertEquals(listens, ears.listens, "not at once: it would only be busy again")
        assertIs<VoicePhase.Listening>(s.phase.value)
        clock += VoiceSession.TICK_MS
        s.tick()
        s.tick()
        assertEquals(listens + 1, ears.listens)
        s.hearFailed(HearError.Busy)
        assertIs<VoicePhase.Failed>(s.phase.value)
        s.tap()
        assertIs<VoicePhase.Listening>(s.phase.value)
        s.hearFailed(HearError.Permission)
        assertEquals(VoicePhase.Failed(VoiceWords().micNeeded, VoiceFix.MIC_PERMISSION), s.phase.value)
    }

    @Test
    fun `speech failure stops the loop`() {
        val s = session()
        s.start()
        s.heard("hi")
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Answer."))
        s.speakFailed(mouth.lastId, "No engine")
        assertEquals(VoicePhase.Failed("No engine"), s.phase.value)
    }

    @Test
    fun `losing audio focus to a call pauses and resumes the reply when it ends`() {
        val s = session()
        s.start()
        s.heard("hi")
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Answer."))
        clock += 10_000
        s.focusLost(transient = true)
        assertIs<VoicePhase.Paused>(s.phase.value)
        s.focusGained()
        assertEquals("Answer.", mouth.lastText)
        assertIs<VoicePhase.Speaking>(s.phase.value)
    }

    @Test
    fun `a permanent focus loss waits for a tap`() {
        val s = session()
        s.start()
        clock += 10_000
        s.focusLost(transient = false)
        s.focusGained()
        assertIs<VoicePhase.Paused>(s.phase.value)
        s.tap()
        assertIs<VoicePhase.Listening>(s.phase.value)
    }

    @Test
    fun `the recognizer taking focus as it starts isn't a pause`() {
        val s = session()
        s.start()
        s.focusLost(transient = true)
        assertIs<VoicePhase.Listening>(s.phase.value)
    }

    @Test
    fun `going to the background pauses and ending stops everything`() {
        val s = session()
        s.start()
        s.backgrounded()
        assertIs<VoicePhase.Paused>(s.phase.value)
        s.end()
        assertEquals(VoicePhase.Ended, s.phase.value)
        s.onAgent(VoiceAgentView(running = true, approval = approval()))
        assertEquals(VoicePhase.Ended, s.phase.value)
    }

    @Test
    fun `another app in front lets go of the microphone and Locus in front again listens again`() {
        val s = session()
        s.start()
        assertEquals(1, ears.listens)
        s.inFront(false)
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBehind), s.phase.value)
        assertEquals(1, ears.cancels)
        s.inFront(true)
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
        assertEquals(2, ears.listens)
    }

    @Test
    fun `a reply cut off by another app in front is said again when Locus is back`() {
        val s = session()
        s.start()
        s.heard("hi")
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Answer."))
        assertEquals(1, mouth.said.size)
        s.inFront(false)
        assertEquals(1, mouth.stops)
        assertIs<VoicePhase.Paused>(s.phase.value)
        s.inFront(true)
        assertEquals(2, mouth.said.size)
        assertEquals("Answer.", mouth.lastText)
        assertIs<VoicePhase.Speaking>(s.phase.value)
    }

    @Test
    fun `opened while another app is in front, the microphone waits for Locus`() {
        val s = session()
        s.inFront(false)
        s.start()
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBehind), s.phase.value)
        assertEquals(0, ears.listens)
        s.inFront(true)
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
    }

    @Test
    fun `going to the background from behind another app still waits for a tap`() {
        val s = session()
        s.start()
        s.inFront(false)
        s.backgrounded()
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBackground), s.phase.value)
        s.inFront(true)
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBackground), s.phase.value)
        s.tap()
        assertIs<VoicePhase.Listening>(s.phase.value)
    }

    /** Clock, asked by Locus, showed its own screen: [asked] reaches voice mode before or after Locus leaves the screen. */
    private fun coveredByClock(askedFirst: Boolean): VoiceSession {
        val s = session()
        s.onAgent(VoiceAgentView(replyKey = "r0"))
        s.start()
        s.heard("set a timer for ten minutes")
        s.onAgent(VoiceAgentView(running = true, replyKey = "r0"))
        val asked = VoiceAgentView(running = true, replyKey = "r0", clockAsked = "k1")
        if (askedFirst) s.onAgent(asked)
        clock += 500
        s.inFront(false)
        s.backgrounded()
        assertIs<VoicePhase.Paused>(s.phase.value)
        clock += 60_000
        s.inFront(true)
        if (!askedFirst) s.onAgent(asked)
        return s
    }

    @Test
    fun `after a Clock that showed its screen it goes on by itself and listens again`() {
        for (askedFirst in listOf(true, false)) {
            val s = coveredByClock(askedFirst)
            assertIs<VoicePhase.Working>(s.phase.value, "$askedFirst")
            s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "I asked Clock for it.", clockAsked = "k1"))
            assertEquals("I asked Clock for it.", mouth.lastText)
            s.done()
            assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
        }
    }

    @Test
    fun `leaving long after a timer, or before one asked with the person back, still waits for a tap`() {
        val s = session()
        s.onAgent(VoiceAgentView(clockAsked = "old"))
        s.start()
        // One already in the chat when voice mode opened isn't why it's left now.
        s.inFront(false)
        s.backgrounded()
        s.inFront(true)
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBackground), s.phase.value)
        // Back for a while and still paused: a task's timer doesn't turn the microphone on.
        clock += 10_000
        s.onAgent(VoiceAgentView(running = true, clockAsked = "k1"))
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBackground), s.phase.value)
        s.tap()
        clock += 10_000
        s.inFront(false)
        s.backgrounded()
        s.inFront(true)
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBackground), s.phase.value)
    }

    /** Voice mode opened during a call, and Locus left before the call ends. */
    private fun leftDuringACall(): VoiceSession {
        val s = session()
        s.start()
        s.focusDelayed()
        s.inFront(false)
        s.backgrounded()
        clock += 3_600_000
        s.focusGained()
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBehind), s.phase.value)
        return s
    }

    @Test
    fun `left during a call, it goes on only when Locus is back soon after the call`() {
        // The call's own screen covered Locus and closes with the call.
        leftDuringACall().let { s ->
            clock += 2_000
            s.inFront(true)
            assertIs<VoicePhase.Listening>(s.phase.value)
        }
        leftDuringACall().let { s ->
            val listens = ears.listens
            clock += 3_600_000
            s.inFront(true)
            assertEquals(VoicePhase.Paused(VoiceWords().pausedBackground), s.phase.value)
            assertEquals(listens, ears.listens)
            s.tap()
            assertIs<VoicePhase.Listening>(s.phase.value)
        }
    }

    @Test
    fun `back on screen during the call, it goes on when the call ends however long that takes`() {
        val s = session()
        s.start()
        s.focusDelayed()
        s.inFront(false)
        s.backgrounded()
        s.inFront(true)
        assertEquals(VoicePhase.Paused(VoiceWords().pausedTransient), s.phase.value)
        clock += 3_600_000
        s.focusGained()
        assertIs<VoicePhase.Listening>(s.phase.value)
    }

    @Test
    fun `an open question cut off by a call is asked again after it`() {
        val s = session()
        s.onAgent(VoiceAgentView(running = true, questionId = "q1", question = "Which one?"))
        s.start()
        assertEquals("Which one?", mouth.lastText)
        val said = mouth.lastId
        s.focusDelayed()
        s.focusGained()
        assertEquals(VoicePhase.Speaking("Which one?", SpeechKind.PROMPT), s.phase.value)
        assertTrue(mouth.lastId != said)
        s.done()
        assertIs<VoicePhase.Listening>(s.phase.value)
        // Asked, and the call comes before the answer.
        clock += 10_000
        s.focusLost(transient = true)
        s.focusGained()
        assertEquals(VoicePhase.Speaking("Which one?", SpeechKind.PROMPT), s.phase.value)
    }

    @Test
    fun `a call that ends while another app is in front waits for Locus to be in front`() {
        val s = session()
        s.start()
        clock += 10_000
        s.inFront(false)
        s.focusLost(transient = true)
        assertEquals(VoicePhase.Paused(VoiceWords().pausedTransient), s.phase.value)
        s.focusGained()
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBehind), s.phase.value)
        val listens = ears.listens
        s.inFront(true)
        assertIs<VoicePhase.Listening>(s.phase.value)
        assertEquals(listens + 1, ears.listens)
    }

    @Test
    fun `a pause that needs a tap isn't ended by Locus coming back to the front`() {
        val s = session()
        s.start()
        clock += 10_000
        s.focusLost(transient = false)
        s.inFront(false)
        s.inFront(true)
        assertEquals(VoicePhase.Paused(VoiceWords().pausedFocus), s.phase.value)
    }

    @Test
    fun `waiting for a tap after silence, a switch to another app and back leaves the microphone off`() {
        val s = session()
        s.start()
        s.hearFailed(HearError.NothingHeard)
        val idle = VoicePhase.Idle(VoiceWords().nothingHeard)
        assertEquals(idle, s.phase.value)
        val listens = ears.listens
        s.inFront(false)
        s.inFront(true)
        assertEquals(idle, s.phase.value)
        assertEquals(listens, ears.listens)
    }

    @Test
    fun `a failure that points at the chat stays after a switch to another app and back`() {
        val s = session()
        s.start()
        s.needsScreen("The model can't take this message.")
        val failed = s.phase.value
        assertIs<VoicePhase.Failed>(failed)
        val listens = ears.listens
        s.inFront(false)
        s.inFront(true)
        assertEquals(failed, s.phase.value)
        assertEquals(listens, ears.listens)
    }

    @Test
    fun `an approval only a tap answers isn't read again after a switch to another app and back`() {
        val s = session()
        s.start()
        s.onAgent(VoiceAgentView(running = true, approval = approval(flags = setOf(ApprovalFlag.MUST_CONFIRM))))
        s.done()
        assertIs<VoicePhase.TapApproval>(s.phase.value)
        val said = mouth.said.size
        val listens = ears.listens
        s.inFront(false)
        s.inFront(true)
        assertIs<VoicePhase.TapApproval>(s.phase.value)
        assertEquals(said, mouth.said.size)
        assertEquals(listens, ears.listens)
    }

    @Test
    fun `a reply that arrives while another app is in front waits for Locus, and then is said`() {
        // Waiting for a tap, behind another app; a task started in the chat finishes meanwhile.
        val s = session(VoiceSettings(pause = VoicePause.QUICK, autoListen = false, spokenStatus = false))
        s.start()
        s.inFront(false)
        assertEquals(VoicePhase.Idle(VoiceWords().tapToTalk), s.phase.value)
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Answer."))
        assertTrue(mouth.said.isEmpty())
        assertEquals(0, ears.listens)
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBehind), s.phase.value)
        s.inFront(true)
        assertEquals("Answer.", mouth.lastText)
        assertIs<VoicePhase.Speaking>(s.phase.value)
    }

    @Test
    fun `a tap made before Locus is in front listens once it is`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, autoListen = false, spokenStatus = false))
        s.start()
        s.inFront(false)
        s.tap()
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBehind), s.phase.value)
        assertEquals(0, ears.listens)
        s.inFront(true)
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
        assertEquals(1, ears.listens)
    }

    @Test
    fun `a tap made behind another app while a reply waits listens after the reply is said`() {
        // #706: the reply cut off by another app in front was said again, and the tap was forgotten.
        val s = session(VoiceSettings(pause = VoicePause.QUICK, autoListen = false, spokenStatus = false))
        s.start()
        s.inFront(false)
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Answer."))
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBehind), s.phase.value)
        s.tap()
        assertEquals(VoicePhase.Paused(VoiceWords().pausedBehind), s.phase.value)
        assertEquals(0, ears.listens)
        s.inFront(true)
        assertEquals("Answer.", mouth.lastText)
        assertIs<VoicePhase.Speaking>(s.phase.value)
        s.done()
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
    }

    @Test
    fun `a reply cut off while speaking, then a tap behind another app, is said again and then listens`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, autoListen = false, spokenStatus = false))
        s.start()
        s.tap()
        s.heard("hi")
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Answer."))
        s.inFront(false)
        s.tap()
        s.inFront(true)
        assertEquals("Answer.", mouth.lastText)
        s.done()
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
        // The tap was used: the next reply ends waiting for a tap again.
        s.heard("thanks")
        s.onAgent(VoiceAgentView(running = true, replyKey = "r1", replyText = "Answer."))
        s.onAgent(VoiceAgentView(replyKey = "r2", replyText = "You're welcome."))
        s.done()
        assertEquals(VoicePhase.Idle(VoiceWords().tapToTalk), s.phase.value)
    }

    @Test
    fun `without a tap, a reply said again after another app was in front still waits for one`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, autoListen = false, spokenStatus = false))
        s.start()
        s.inFront(false)
        s.onAgent(VoiceAgentView(running = true))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Answer."))
        s.inFront(true)
        s.done()
        assertEquals(VoicePhase.Idle(VoiceWords().tapToTalk), s.phase.value)
    }

    @Test
    fun `an open question is read and the answer sent`() {
        val s = session()
        s.start()
        s.heard("plan a trip")
        s.onAgent(VoiceAgentView(running = true, question = "Which city?", questionId = "q1"))
        assertEquals("Which city?", mouth.lastText)
        s.done()
        s.heard("Lisbon")
        assertEquals("Lisbon", agent.sent.last())
        assertIs<VoicePhase.Working>(s.phase.value)
    }

    @Test
    fun `recognizer error codes map to voice errors`() {
        assertEquals(HearError.NoSpeech, hearError(7))
        assertEquals(HearError.NoSpeech, hearError(6))
        assertEquals(HearError.Busy, hearError(8))
        assertEquals(HearError.Permission, hearError(9))
        assertIs<HearError.Failed>(hearError(2))
        assertEquals(HearError.NothingHeard, hearError(5))
        assertEquals(VoiceFix.SPEECH_SETTINGS, (hearError(12) as HearError.Failed).fix)
        // A code Android adds later still gets words a person can act on.
        assertIs<HearError.Failed>(hearError(99))
    }

    @Test
    fun `nothing heard waits for a tap without calling it a failure`() {
        val s = session()
        s.start()
        s.hearFailed(HearError.NothingHeard)
        assertEquals(VoicePhase.Idle(VoiceWords().nothingHeard), s.phase.value)
        s.tap()
        assertIs<VoicePhase.Listening>(s.phase.value)
    }

    @Test
    fun `every recognizer error says what to do`() {
        (0..20).map(::hearError).filterIsInstance<HearError.Failed>().forEach { e ->
            assertTrue(e.message.endsWith(".") && e.message.split(". ").size >= 2, "no next step in: ${e.message}")
        }
    }
}

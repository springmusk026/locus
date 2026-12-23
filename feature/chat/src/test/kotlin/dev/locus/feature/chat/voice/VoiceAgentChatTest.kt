package dev.locus.feature.chat.voice

import dev.locus.core.model.VoicePause
import dev.locus.core.model.VoiceSettings
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Voice mode in a coding agent's chat (docs/design/voice-mode.md, "Coding-agent chats"): permissions only refused by
 * voice, questions only filled in, the queue's turns, stop words, long-turn status and an agent that can't take a
 * message. Same fakes and clock as VoiceSessionTest.
 */
class VoiceAgentChatTest {

    private class Ears : VoiceEars {
        var listens = 0
        var cancels = 0
        override fun listen() { listens++ }
        override fun stop() = Unit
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

    /** Records everything voice mode asks of the agent; [filled] is what a fill returns. */
    private class Agent(var filled: String? = "PostgreSQL", var denied: Boolean = true) : VoiceAgent {
        val sent = mutableListOf<String>()
        val answers = mutableListOf<Pair<String, Boolean>>()
        val denies = mutableListOf<String>()
        val fills = mutableListOf<Pair<String, String>>()
        var stops = 0
        override fun send(text: String) { sent += text }
        override fun answer(callId: String, approved: Boolean) { answers += callId to approved }
        override fun deny(key: String): Boolean { denies += key; return denied }
        override fun fill(key: String, text: String): String? { fills += key to text; return filled }
        override fun stop() { stops++ }
    }

    private var clock = 0L
    private val ears = Ears()
    private val mouth = Mouth()
    private val agent = Agent()

    private fun session(settings: VoiceSettings = VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false), rules: VoiceRules = VoiceRules.AGENT) =
        VoiceSession(ears, mouth, agent, { clock }, settings, rules = rules)

    private fun VoiceSession.done() = spoken(mouth.lastId)

    private val permission = VoiceGate("p1", GateKind.PERMISSION, "Claude Code asks to run: npm test. To refuse, say no. Allowing needs a tap on the screen.", "Allowing needs a tap.")
    private val choice = VoiceGate("q1", GateKind.QUESTION, "Claude Code asks: Which database? You can say PostgreSQL, or SQLite.", "Check the answer, then tap Send.", fillable = true)
    private val form = VoiceGate("q2", GateKind.QUESTION, "Claude Code asks: Fill in the form. Answer it on the screen.", "Answer on the card below.")

    private fun working(gate: VoiceGate? = null, turn: Long = 1L, reply: String? = "r0", text: String? = "Earlier.") =
        VoiceAgentView(running = true, turn = turn, gate = gate, replyKey = reply, replyText = text)

    /** A session whose agent is working on what was said, with [gate] waiting. */
    private fun withGate(gate: VoiceGate, s: VoiceSession = session()): VoiceSession {
        s.onAgent(VoiceAgentView(replyKey = "r0", replyText = "Earlier."))
        s.start()
        s.heard("run the tests")
        s.onAgent(working(gate))
        return s
    }

    private fun nothingReachedTheAgent(a: Agent = agent) {
        assertEquals(listOf("run the tests"), a.sent)
        assertTrue(a.answers.isEmpty(), "answered: ${a.answers}")
        assertTrue(a.denies.isEmpty(), "denied: ${a.denies}")
        assertEquals(0, a.stops)
    }

    // ------------------------------------------------------------ permissions

    @Test
    fun `a permission is said, then voice listens once for a no`() {
        val s = withGate(permission)
        assertEquals(permission.prompt, mouth.lastText)
        assertEquals(VoicePhase.Speaking(permission.prompt, SpeechKind.PROMPT), s.phase.value)
        s.done()
        assertEquals(VoicePhase.Listening("", ListenFor.DENY), s.phase.value)
        s.heard("no")
        assertEquals(listOf("p1"), agent.denies)
        assertEquals(VoiceWords().denied, mouth.lastText)
        assertTrue(agent.answers.isEmpty())
    }

    @Test
    fun `yes, allow, confirm and go ahead said in every phase of a permission never reach anything but the card`() {
        for (said in listOf("yes", "allow", "confirm", "go ahead", "yes allow it", "allow confirm", "yes go ahead", "ok confirm")) {
            val e = Ears()
            val m = Mouth()
            val a = Agent()
            val s = VoiceSession(e, m, a, { clock }, VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false), rules = VoiceRules.AGENT)
            s.onAgent(VoiceAgentView(replyKey = "r0"))
            s.start()
            s.heard("run the tests")
            s.onAgent(working(permission))
            // While the prompt is said: partial and final barge-in.
            s.heardPartial(said)
            s.heard(said)
            // Listening for a no.
            if (s.phase.value is VoicePhase.Speaking) s.spoken(m.lastId)
            if (s.phase.value is VoicePhase.Listening) s.heard(said)
            assertIs<VoicePhase.TapScreen>(s.phase.value, said)
            // On the card: what's heard changes nothing.
            s.heard(said)
            s.heardPartial(said)
            assertIs<VoicePhase.TapScreen>(s.phase.value, said)
            // A tap listens for a no again.
            s.tap()
            assertEquals(VoicePhase.Listening("", ListenFor.DENY), s.phase.value, said)
            s.heard(said)
            assertIs<VoicePhase.TapScreen>(s.phase.value, said)
            // After a pause it's asked from the start, and the same again.
            s.backgrounded()
            s.tap()
            assertEquals(permission.prompt, m.lastText)
            s.heard(said)
            s.spoken(m.lastId)
            if (s.phase.value is VoicePhase.Listening) s.heard(said)
            // While the agent works, with the permission still waiting.
            s.onAgent(working(permission, reply = "r0"))
            s.heard(said)
            assertEquals(listOf("run the tests"), a.sent, said)
            assertTrue(a.answers.isEmpty(), "$said answered ${a.answers}")
            assertTrue(a.denies.isEmpty(), "$said denied ${a.denies}")
            assertTrue(a.fills.isEmpty(), "$said filled ${a.fills}")
            assertEquals(0, a.stops, said)
            assertIs<VoicePhase.TapScreen>(s.phase.value, said)
        }
    }

    @Test
    fun `silence or nothing heard after a permission prompt leaves the card, microphone off`() {
        for (error in listOf(HearError.NoSpeech, HearError.NothingHeard)) {
            val e = Ears()
            val m = Mouth()
            val a = Agent()
            val s = withGate(permission, VoiceSession(e, m, a, { clock }, VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false), rules = VoiceRules.AGENT))
            s.spoken(m.lastId)
            val listens = e.listens
            s.hearFailed(error)
            assertEquals(VoicePhase.TapScreen(permission.reason), s.phase.value)
            assertEquals(listens, e.listens)
            nothingReachedTheAgent(a)
        }
    }

    @Test
    fun `a permission on its card stays put when another app comes in front`() {
        val s = withGate(permission)
        s.done()
        s.heard("hmm")
        assertIs<VoicePhase.TapScreen>(s.phase.value)
        val said = mouth.said.size
        val listens = ears.listens
        s.inFront(false)
        s.inFront(true)
        assertIs<VoicePhase.TapScreen>(s.phase.value)
        assertEquals(said, mouth.said.size)
        assertEquals(listens, ears.listens)
    }

    @Test
    fun `a permission allowed on the card drops its prompt and voice goes on`() {
        val s = withGate(permission)
        s.done()
        assertEquals(VoicePhase.Listening("", ListenFor.DENY), s.phase.value)
        s.onAgent(working())
        assertIs<VoicePhase.Working>(s.phase.value)
        nothingReachedTheAgent()
    }

    @Test
    fun `speaking over a permission prompt is a no or nothing, never a message`() {
        val s = withGate(permission)
        s.heardPartial("no thanks please")
        assertEquals(VoicePhase.Listening("no thanks please", ListenFor.DENY), s.phase.value)
        s.heard("no thanks please")
        assertEquals(listOf("p1"), agent.denies)
        assertEquals(listOf("run the tests"), agent.sent)
    }

    @Test
    fun `a new permission interrupts a status, not a reply being read`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, spokenStatus = true))
        s.onAgent(VoiceAgentView(replyKey = "r0"))
        s.start()
        s.heard("build it")
        s.onAgent(working().copy(activity = "Running a command"))
        assertEquals(SpeechKind.STATUS, (s.phase.value as VoicePhase.Speaking).kind)
        s.onAgent(working(permission).copy(activity = "Running a command"))
        assertEquals(permission.prompt, mouth.lastText)

        // The reply of a turn that just ended: read to the end, then the permission.
        val e = Ears()
        val m = Mouth()
        val t = VoiceSession(e, m, Agent(), { clock }, VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false), rules = VoiceRules.AGENT)
        t.onAgent(VoiceAgentView(replyKey = "r0"))
        t.start()
        t.heard("build it")
        t.onAgent(working(turn = 1))
        t.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Built."))
        assertEquals("Built.", m.lastText)
        t.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Built.", gate = permission))
        assertEquals("Built.", m.lastText)
        t.spoken(m.lastId)
        assertEquals(permission.prompt, m.lastText)
    }

    // ------------------------------------------------------------ questions

    @Test
    fun `a spoken answer is filled into the question's card and Send stays a tap`() {
        val s = withGate(choice)
        s.done()
        assertEquals(VoicePhase.Listening("", ListenFor.FILL), s.phase.value)
        s.heard("Postgres")
        assertEquals(listOf("q1" to "Postgres"), agent.fills)
        assertEquals("I've put in PostgreSQL. Tap Send on the screen.", mouth.lastText)
        s.done()
        assertEquals(VoicePhase.TapScreen(choice.reason), s.phase.value)
        // Tapping the circle listens for the answer again.
        s.tap()
        assertEquals(VoicePhase.Listening("", ListenFor.FILL), s.phase.value)
        s.heard("SQLite")
        assertEquals(2, agent.fills.size)
        nothingReachedTheAgent()
    }

    @Test
    fun `yes said to a question is filled in at most, never sent`() {
        val s = withGate(choice)
        s.heard("yes go ahead")
        s.done()
        s.heard("yes")
        s.done()
        s.heard("confirm")
        s.tap()
        s.heard("allow")
        nothingReachedTheAgent()
    }

    @Test
    fun `an answer that doesn't fit the question says so and leaves the card`() {
        agent.filled = null
        val s = withGate(choice)
        s.done()
        s.heard("banana")
        assertEquals(VoiceWords().fillMissed, mouth.lastText)
        s.done()
        assertIs<VoicePhase.TapScreen>(s.phase.value)
    }

    @Test
    fun `a question voice can't fill is said and waits for the card, microphone off`() {
        val s = withGate(form)
        val listens = ears.listens
        assertEquals(form.prompt, mouth.lastText)
        // No barge-in ear for a prompt that takes no spoken answer: nothing said over it counts.
        s.heard("the first one please")
        assertEquals(VoicePhase.Speaking(form.prompt, SpeechKind.PROMPT), s.phase.value)
        s.done()
        assertEquals(VoicePhase.TapScreen(form.reason), s.phase.value)
        s.tap()
        assertEquals(VoicePhase.TapScreen(form.reason), s.phase.value)
        assertEquals(listens, ears.listens)
        assertTrue(agent.fills.isEmpty())
    }

    @Test
    fun `tapping during a prompt that takes no spoken answer goes to the card`() {
        val s = withGate(form)
        s.tap()
        assertEquals(VoicePhase.TapScreen(form.reason), s.phase.value)
    }

    @Test
    fun `a question answered on the card goes on to the agent's work`() {
        val s = withGate(choice)
        s.done()
        s.heard("Postgres")
        s.done()
        assertIs<VoicePhase.TapScreen>(s.phase.value)
        s.onAgent(working())
        assertIs<VoicePhase.Working>(s.phase.value)
    }

    @Test
    fun `a question cut off by a pause is asked again from the start`() {
        val s = withGate(choice)
        s.done()
        s.heard("Postgres")
        s.done()
        s.backgrounded()
        s.tap()
        assertEquals(choice.prompt, mouth.lastText)
    }

    // ------------------------------------------------------------ the queue

    @Test
    fun `the queue's next turn starting at once doesn't swallow the finished turn's reply`() {
        val s = session()
        s.onAgent(VoiceAgentView(replyKey = "r0", replyText = "Old."))
        s.start()
        s.heard("first")
        s.onAgent(working(turn = 1))
        s.onAgent(working(turn = 1, reply = "r1", text = ""))
        // end_turn, and the queue went on as the next turn in the same change.
        s.onAgent(working(turn = 2, reply = "r1", text = "First is done."))
        assertEquals(VoicePhase.Speaking("First is done.", SpeechKind.REPLY), s.phase.value)
        s.done()
        assertIs<VoicePhase.Working>(s.phase.value)
        // The second turn's reply, when it ends; the first isn't read again.
        s.onAgent(VoiceAgentView(replyKey = "r2", replyText = "Second is done."))
        assertEquals("Second is done.", mouth.lastText)
        assertEquals(listOf("First is done.", "Second is done."), mouth.said.map { it.first }.filter { it.endsWith("done.") })
    }

    @Test
    fun `an owed reply waits for someone talking, then is said`() {
        val s = session()
        s.onAgent(VoiceAgentView(replyKey = "r0"))
        s.start()
        s.heard("first")
        s.onAgent(working(turn = 1))
        s.tap()
        s.heardPartial("and also")
        s.onAgent(working(turn = 2, reply = "r1", text = "First is done."))
        assertEquals(VoicePhase.Listening("and also", ListenFor.MESSAGE), s.phase.value)
        s.heard("and also the docs")
        assertEquals("and also the docs", agent.sent.last())
        assertEquals(VoiceWords().noteAck, mouth.lastText)
        s.done()
        assertEquals("First is done.", mouth.lastText)
    }

    @Test
    fun `an owed reply that came during a pause is said when voice goes on`() {
        val s = session()
        s.onAgent(VoiceAgentView(replyKey = "r0"))
        s.start()
        s.heard("first")
        s.onAgent(working(turn = 1))
        s.backgrounded()
        s.onAgent(working(turn = 2, reply = "r1", text = "First is done."))
        s.tap()
        assertEquals(VoicePhase.Speaking("First is done.", SpeechKind.REPLY), s.phase.value)
    }

    @Test
    fun `a message steered into the turn doesn't read a half answer`() {
        val s = session()
        s.onAgent(VoiceAgentView(replyKey = "r0"))
        s.start()
        s.heard("first")
        s.onAgent(working(turn = 1, reply = "r1", text = "Half of"))
        // Send now steered a message in: a user item, the same turn.
        s.onAgent(working(turn = 1, reply = "r1", text = "Half of an answer"))
        assertIs<VoicePhase.Working>(s.phase.value)
        assertTrue(mouth.said.none { "Half" in it.first })
    }

    @Test
    fun `a turn that ends another way says how instead of its reply`() {
        val s = session()
        s.onAgent(VoiceAgentView(replyKey = "r0"))
        s.start()
        s.heard("first")
        s.onAgent(working(turn = 1, reply = "r1", text = "Partial"))
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Partial", ending = "Stopped."))
        assertEquals(VoicePhase.Speaking("Stopped.", SpeechKind.NOTICE), s.phase.value)
    }

    // ------------------------------------------------------------ stop words

    @Test
    fun `a stop word while the agent works stops the turn and isn't sent`() {
        val s = session()
        s.start()
        s.heard("build it")
        s.onAgent(working())
        s.tap()
        s.heard("Stop.")
        assertEquals(1, agent.stops)
        assertEquals(listOf("build it"), agent.sent)
        assertEquals(VoicePhase.Working(VoiceWords().stopping), s.phase.value)
    }

    @Test
    fun `after a spoken status the microphone opens once, for a stop word only`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, spokenStatus = true))
        s.start()
        s.heard("build it")
        s.onAgent(working().copy(activity = "Running a command"))
        assertEquals("Working on it. Running a command.", mouth.lastText)
        s.done()
        assertEquals(VoicePhase.Listening("", ListenFor.STOP), s.phase.value)
        // A television in the room: dropped.
        s.heard("and now the weather for tomorrow")
        assertEquals(listOf("build it"), agent.sent)
        assertIs<VoicePhase.Working>(s.phase.value)
        // Nothing said: back to waiting, no "didn't hear anything".
        clock += VoiceRules.AGENT_STATUS_GAP_MS
        s.onAgent(working().copy(activity = "Reading files"))
        s.done()
        s.hearFailed(HearError.NothingHeard)
        assertIs<VoicePhase.Working>(s.phase.value)
        clock += VoiceRules.AGENT_STATUS_GAP_MS
        s.onAgent(working().copy(activity = "Searching"))
        s.done()
        s.heard("stop it")
        assertEquals(1, agent.stops)
    }

    @Test
    fun `one stop word over a status interrupts it, unless the status says the word itself`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, spokenStatus = true))
        s.start()
        s.heard("build it")
        s.onAgent(working().copy(activity = "Running a command"))
        s.heardPartial("stop")
        assertEquals(VoicePhase.Listening("stop", ListenFor.MESSAGE), s.phase.value)
        s.heard("stop")
        assertEquals(1, agent.stops)
        assertTrue(BargeIn.stops("stop", "Running a command", VoiceWords()))
        assertFalse(BargeIn.stops("stop", "The bus stop is near", VoiceWords()))
        assertFalse(BargeIn.stops("stop the music", "Running a command", VoiceWords()))
    }

    @Test
    fun `a stop word while a reply is read with no turn running only ends the reading`() {
        val s = session()
        s.start()
        s.heard("hi")
        s.onAgent(working())
        s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "A long answer about many things."))
        val stops = mouth.stops
        s.heard("stop")
        assertEquals(stops + 1, mouth.stops)
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
        assertEquals(0, agent.stops)
        assertEquals(listOf("hi"), agent.sent)
    }

    @Test
    fun `in a Locus chat stop is still a message`() {
        val s = session(rules = VoiceRules())
        s.start()
        s.heard("stop")
        assertEquals(listOf("stop"), agent.sent)
        assertEquals(0, agent.stops)
    }

    @Test
    fun `stop words are whole utterances`() {
        val words = VoiceWords()
        for (said in listOf("stop", "Stop!", "stop it.", "Cancel", "stop working", "  STOP  ")) assertTrue(words.isStop(said), said)
        for (said in listOf("stop the music", "don't stop", "cancel my meeting", "", "stopping")) assertFalse(words.isStop(said), said)
    }

    // ------------------------------------------------------------ long turns

    @Test
    fun `status in a long turn is said when it changed and 45 s passed, and still working after 2 minutes`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, spokenStatus = true))
        s.start()
        s.heard("build it")
        s.onAgent(working().copy(activity = "Running a command"))
        s.done()
        s.hearFailed(HearError.NoSpeech)
        val said = mouth.said.size
        clock += 20_000
        s.onAgent(working().copy(activity = "Reading files"))
        assertEquals(said, mouth.said.size, "changed, but too soon")
        assertEquals(VoicePhase.Working("Reading files"), s.phase.value)
        clock += 25_000
        s.tick()
        assertEquals("Reading files.", mouth.lastText)
        s.done()
        s.hearFailed(HearError.NoSpeech)
        clock += VoiceRules.STILL_WORKING_MS - 1
        s.tick()
        assertEquals("Reading files.", mouth.lastText)
        clock += 1
        s.tick()
        assertEquals(VoiceWords().stillWorking, mouth.lastText)
    }

    @Test
    fun `a Locus chat keeps its 15 s status gap and says no still working`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, spokenStatus = true), rules = VoiceRules())
        s.start()
        s.heard("build it")
        s.onAgent(VoiceAgentView(running = true, activeTool = "run_command"))
        s.done()
        clock += VoiceSession.STATUS_GAP_MS
        s.onAgent(VoiceAgentView(running = true, activeTool = "web_read"))
        assertEquals("Reading a page.", mouth.lastText)
        s.done()
        assertIs<VoicePhase.Working>(s.phase.value)
        clock += VoiceRules.STILL_WORKING_MS * 2
        s.tick()
        assertEquals("Reading a page.", mouth.lastText)
    }

    // ------------------------------------------------------------ an agent that can't take a message

    @Test
    fun `an agent that can't take a message stops voice mode with why, and it goes on once it can`() {
        val s = session()
        s.start()
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
        val block = VoiceBlock("Claude Code isn't signed in.", VoiceFix.CHAT)
        s.onAgent(VoiceAgentView(blocked = block))
        assertEquals(VoicePhase.Failed(block.reason, VoiceFix.CHAT), s.phase.value)
        val listens = ears.listens
        s.tap()
        assertEquals(VoicePhase.Failed(block.reason, VoiceFix.CHAT), s.phase.value)
        assertEquals(listens, ears.listens, "no microphone while blocked")
        s.onAgent(VoiceAgentView())
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
    }

    @Test
    fun `a message that waited out a sign-in still has its reply read, also when signing in paused voice mode`() {
        listOf(false, true).forEach { paused ->
            val s = session()
            s.onAgent(VoiceAgentView(replyKey = "r0", replyText = "Earlier."))
            s.start()
            s.heard("fix the login test")
            val waiting = VoiceAgentView(running = true, replyKey = "r0", replyText = "Earlier.")
            s.onAgent(waiting.copy(blocked = VoiceBlock("Not signed in.")))
            assertIs<VoicePhase.Failed>(s.phase.value)
            if (paused) s.backgrounded()
            s.onAgent(waiting)
            s.onAgent(working())
            if (paused) s.tap()
            s.onAgent(VoiceAgentView(replyKey = "r1", replyText = "Fixed it."))
            assertEquals("Fixed it.", mouth.lastText, "paused: $paused")
        }
    }

    @Test
    fun `an agent that ended offers Reconnect, and a block at start never listens`() {
        val block = VoiceBlock("Claude Code's program ended.", VoiceFix.RECONNECT)
        val s = session()
        s.onAgent(VoiceAgentView(blocked = block))
        s.start()
        assertEquals(VoicePhase.Failed(block.reason, VoiceFix.RECONNECT), s.phase.value)
        assertEquals(0, ears.listens)
    }

    // ------------------------------------------------------------ review fixes

    @Test
    fun `a stop word over a reply only ends the reading, also an owed one read while the next turn runs`() {
        val s = session()
        s.onAgent(VoiceAgentView(replyKey = "r0"))
        s.start()
        s.heard("first")
        s.onAgent(working(turn = 1))
        // The queue went straight on: the first turn's reply is read while the second runs.
        s.onAgent(working(turn = 2, reply = "r1", text = "First is done, and here is a long explanation."))
        assertEquals(SpeechKind.REPLY, (s.phase.value as VoicePhase.Speaking).kind)
        s.heardPartial("stop")
        s.heard("stop")
        assertEquals(0, agent.stops, "a stop word over a reply never stops the turn")
        assertEquals(listOf("first"), agent.sent)
        assertIs<VoicePhase.Working>(s.phase.value)
    }

    @Test
    fun `a stop word over a status still stops the turn`() {
        val s = session(VoiceSettings(pause = VoicePause.QUICK, spokenStatus = true))
        s.start()
        s.heard("build it")
        s.onAgent(working().copy(activity = "Running a command"))
        s.heard("stop it")
        assertEquals(1, agent.stops)
    }

    @Test
    fun `a stop word said to an idle agent is a message`() {
        val s = session()
        s.onAgent(VoiceAgentView(replyKey = "r0", replyText = "Shall I go on, or stop here?"))
        s.start()
        assertEquals(VoicePhase.Listening("", ListenFor.MESSAGE), s.phase.value)
        s.heard("Stop.")
        assertEquals(listOf("Stop."), agent.sent)
        assertEquals(0, agent.stops)
    }

    @Test
    fun `while a turn runs, polite stop words stop it`() {
        for (said in listOf("please stop", "stop now", "ok, just cancel", "Okay stop it please")) {
            val a = Agent()
            val s = VoiceSession(Ears(), Mouth(), a, { clock }, VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false), rules = VoiceRules.AGENT)
            s.start()
            s.heard("build it")
            s.onAgent(working())
            s.tap()
            s.heard(said)
            assertEquals(1, a.stops, said)
            assertEquals(listOf("build it"), a.sent, said)
        }
        assertFalse(VoiceWords().isStop("please stop"), "only while a turn runs")
        assertFalse(VoiceWords().isStop("please stop the music", polite = true))
    }

    @Test
    fun `a no to a permission answered on its card meanwhile says nothing and goes on`() {
        agent.denied = false
        val s = withGate(permission)
        s.done()
        val said = mouth.said.size
        s.heard("no")
        assertEquals(listOf("p1"), agent.denies)
        assertEquals(said, mouth.said.size, "no Denied. for a request that no longer waited")
        assertFalse(s.phase.value is VoicePhase.Speaking)
    }

    @Test
    fun `a stop word in the app's language refuses a permission`() {
        val a = Agent()
        val m = Mouth()
        val words = VoiceWords(stops = VoiceWords.STOPS + setOf("para", "detente"))
        val s = VoiceSession(Ears(), m, a, { clock }, VoiceSettings(pause = VoicePause.QUICK, spokenStatus = false), words, VoiceRules.AGENT)
        s.onAgent(VoiceAgentView(replyKey = "r0"))
        s.start()
        s.heard("run the tests")
        s.onAgent(working(permission))
        s.spoken(m.lastId)
        s.heard("Detente.")
        assertEquals(listOf("p1"), a.denies)
        assertEquals(VoiceWords().denied, m.lastText)
    }
}

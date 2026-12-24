package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * What a turn cut by a dropped SSH connection missed, merged from session/load's replay ([withMissed];
 * docs/design/external-agents.md, "When the SSH connection drops").
 */
class ExternalMissedTest {
    private fun call(id: String, status: AcpToolStatus, title: String = "Run $id", content: List<AcpToolContent> = emptyList()) =
        AcpToolCall(id, title, AcpToolKind.EXECUTE, status, content)

    private fun ExternalTranscript.agent(text: String, id: String? = null) = add({ ExternalItem.Agent(it, text, id) }, "a")
    private fun ExternalTranscript.thought(text: String) = add({ ExternalItem.Thought(it, text) }, "t")
    private fun ExternalTranscript.tool(c: AcpToolCall) = add({ ExternalItem.Tool(it, c) }, "c")

    /** The texts of [t]'s items, in order, as one line each: what the chat shows. */
    private fun shown(t: ExternalTranscript): List<String> = t.items.map {
        when (it) {
            is ExternalItem.User -> "user: ${it.text}"
            is ExternalItem.Agent -> "agent: ${it.text}"
            is ExternalItem.Thought -> "thought: ${it.text}"
            is ExternalItem.Tool -> "tool ${it.call.id}: ${it.call.status.wire}"
            is ExternalItem.Notice -> "notice: ${it.kind}"
            is ExternalItem.Handoff -> "handoff: ${it.chatId}"
        }
    }

    /** A turn as the phone saw it before the drop, settled: the tool still running at the drop is failed now. */
    private val local = ExternalTranscript()
        .user("Earlier question", 1).agent("Earlier answer")
        .user("Fix the build", 2).agent("I'll look at the build.", "m1").tool(call("t1", AcpToolStatus.IN_PROGRESS)).agent("The build fails becau", "m2")
        .settle().notice(ExternalItem.Notice.Kind.DROPPED)

    @Test
    fun `a tool call is updated in place, the cut text completed in place, and what came after is added in order`() {
        val replay = ExternalTranscript()
            .user("Earlier question", 0).agent("Earlier answer")
            .user("Fix the build", 0).agent("I'll look at the build.", "m1").tool(call("t1", AcpToolStatus.COMPLETED, "Run gradle", listOf(AcpToolContent.Text("BUILD FAILED"))))
            .agent("The build fails because of a missing import.", "m2").tool(call("t2", AcpToolStatus.COMPLETED)).agent("Fixed it.", "m3")
        val merged = local.withMissed(replay)
        assertEquals(
            listOf(
                "user: Earlier question", "agent: Earlier answer", "user: Fix the build", "agent: I'll look at the build.", "tool t1: completed",
                "agent: The build fails because of a missing import.", "notice: DROPPED", "tool t2: completed", "agent: Fixed it.",
            ),
            shown(merged),
        )
        val t1 = merged.items.filterIsInstance<ExternalItem.Tool>().single { it.call.id == "t1" }
        assertEquals("Run gradle", t1.call.title)
        assertEquals(listOf<AcpToolContent>(AcpToolContent.Text("BUILD FAILED")), t1.call.content)
        // Local items keep their keys; new ones get keys of their own.
        assertEquals(local.items.map { it.key }, merged.items.take(local.items.size).map { it.key })
        assertEquals(merged.items.size, merged.items.map { it.key }.distinct().size)
    }

    @Test
    fun `applying the same replay twice changes nothing more`() {
        val replay = ExternalTranscript()
            .user("Fix the build", 0).agent("I'll look at the build.", "m1").tool(call("t1", AcpToolStatus.COMPLETED))
            .thought("Maybe the import.").agent("The build fails because of a missing import.", "m2").agent("Fixed it.", "m3")
        val once = local.withMissed(replay)
        assertEquals(once, once.withMissed(replay))
    }

    @Test
    fun `without an anchor nothing is added`() {
        val replay = ExternalTranscript().user("Something else entirely", 0).agent("Another answer")
        assertSame(local, local.withMissed(replay))
        val noUser = ExternalTranscript().agent("Text without a turn")
        assertSame(local, local.withMissed(noUser))
        val empty = ExternalTranscript()
        assertSame(empty, empty.withMissed(replay))
    }

    @Test
    fun `the anchor is the last replayed message containing the user's words, blanks squeezed (Codex adds its context)`() {
        val mine = ExternalTranscript().user("Fix   the\nbuild", 1).settle().notice(ExternalItem.Notice.Kind.DROPPED)
        // Codex-like: the user's message comes back with the environment it added before it, the reply without message ids.
        val replay = ExternalTranscript()
            .user("<environment_context>cwd: /home/me/app</environment_context>\nFix the build", 0)
            .thought("Reading the build file.").tool(call("call_1", AcpToolStatus.COMPLETED)).agent("Done: the import was missing.")
        assertEquals(
            listOf("user: Fix   the\nbuild", "notice: DROPPED", "thought: Reading the build file.", "tool call_1: completed", "agent: Done: the import was missing."),
            shown(mine.withMissed(replay)),
        )
    }

    @Test
    fun `a message of pictures alone anchors on the last replayed user message`() {
        val mine = ExternalTranscript().user("Earlier", 0).user("", 1).settle()
        val replay = ExternalTranscript().user("Earlier", 0).user("[image]", 0).agent("A cat.")
        assertEquals(listOf("user: Earlier", "user: ", "agent: A cat."), shown(mine.withMissed(replay)))
    }

    @Test
    fun `a replayed text contained in the text here, joined or split another way, is skipped`() {
        val mine = ExternalTranscript().user("Go", 1).agent("First part. Second part.").settle()
        val replay = ExternalTranscript().user("Go", 0).agent("First part.", "x1").agent("Second part.", "x2").agent("Third part.", "x3")
        assertEquals(listOf("user: Go", "agent: First part. Second part.", "agent: Third part."), shown(mine.withMissed(replay)))
        val split = ExternalTranscript().user("Go", 1).agent("First part.").agent("Second part.").settle()
        val joined = ExternalTranscript().user("Go", 0).agent("First part. Second part.").agent("Third part.")
        assertEquals(listOf("user: Go", "agent: First part.", "agent: Second part.", "agent: Third part."), shown(split.withMissed(joined)))
    }

    @Test
    fun `thoughts are never doubled and only added after the last match`() {
        val mine = ExternalTranscript().user("Go", 1).thought("Thinking about it.").agent("Answer one.").settle()
        val replay = ExternalTranscript().user("Go", 0).thought("Thinking about it.").thought("An unseen early thought.").agent("Answer one.")
            .thought("Thinking about it.").thought("A later thought.").agent("Answer two.")
        assertEquals(
            listOf("user: Go", "thought: Thinking about it.", "agent: Answer one.", "thought: A later thought.", "agent: Answer two."),
            shown(mine.withMissed(replay)),
        )
    }

    @Test
    fun `when the turn here has the agent's items and none matches, only texts not here are added`() {
        val mine = ExternalTranscript().user("Go", 1).tool(call("local-1", AcpToolStatus.IN_PROGRESS)).agent("Working on it").settle()
        val replay = ExternalTranscript().user("Go", 0).tool(call("other-1", AcpToolStatus.COMPLETED)).thought("Hmm.").agent("All done now.")
        assertEquals(listOf("user: Go", "tool local-1: failed", "agent: Working on it", "agent: All done now."), shown(mine.withMissed(replay)))
    }

    @Test
    fun `nothing here is removed or moved, a later message in the replay and its answer aren't added, and a call that finished here keeps its own`() {
        val mine = ExternalTranscript().user("Go", 1).tool(call("t1", AcpToolStatus.COMPLETED, "Mine")).agent("Here.").settle().notice(ExternalItem.Notice.Kind.DROPPED)
        val replay = ExternalTranscript().user("Go", 0).tool(call("t1", AcpToolStatus.FAILED, "Theirs")).agent("Here.").user("A later message", 0).agent("Later answer.")
        val merged = mine.withMissed(replay)
        assertEquals(listOf("user: Go", "tool t1: completed", "agent: Here.", "notice: DROPPED"), shown(merged), "a later message's answer isn't this turn's")
        assertEquals("Mine", (merged.items[1] as ExternalItem.Tool).call.title)
    }

    @Test
    fun `a message not sent isn't the anchor, the last one sent is`() {
        val mine = ExternalTranscript().user("Fix it", 1).agent("On it").user("Not sent", 2).let { it.markNotSent(listOf(it.turnKey!!), notSent = true) }
        val replay = ExternalTranscript().user("Fix it", 0).agent("On it").agent("Fixed.")
        assertEquals(listOf("user: Fix it", "agent: On it", "user: Not sent", "agent: Fixed."), shown(mine.withMissed(replay)))
    }

    @Test
    fun `a repeated message that never reached the agent doesn't bring the earlier turn back`() {
        val here = ExternalTranscript()
            .user("continue", 1).agent("Step one is done.").tool(call("t1", AcpToolStatus.COMPLETED))
            .user("continue", 2).settle().notice(ExternalItem.Notice.Kind.DROPPED)
        val replay = ExternalTranscript().user("continue", 0).agent("Step one is done.").tool(call("t1", AcpToolStatus.COMPLETED))
        assertEquals(shown(here), shown(here.withMissed(replay)))
        // The second one did reach it: its answer is what was missed.
        val reached = replay.user("continue", 0).agent("Step two is done.")
        assertEquals(shown(here) + "agent: Step two is done.", shown(here.withMissed(reached)))
    }

    @Test
    fun `a thought cut while it streamed is completed in place`() {
        val mine = ExternalTranscript().user("Go", 1).agent("Looking.").thought("Checking depen").settle()
        val replay = ExternalTranscript().user("Go", 0).agent("Looking.").thought("Checking dependencies.").agent("Done.")
        assertEquals(listOf("user: Go", "agent: Looking.", "thought: Checking dependencies.", "agent: Done."), shown(mine.withMissed(replay)))
    }
}

package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.AcpUpdate
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalFile
import dev.locus.core.data.acp.ExternalFailure
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.repository.TrackedChange
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * How an agent's session/update stream becomes the normal chat's rows: steps cards for its tool calls and the
 * narration between them, the reply after, file cards, and the `/` and `@` pieces of the composer.
 */
class ExternalRowsTest {
    private fun parse(json: String) = AcpUpdate.parse(Json.parseToJsonElement(json).jsonObject)

    private fun fixture(name: String): JsonObject =
        Json.parseToJsonElement(javaClass.getResourceAsStream("/acp/$name.json")!!.readBytes().decodeToString()).jsonObject

    /**
     * One turn as the ACP spec's prompt-turn examples send it (schema v1.36.1: agent_thought_chunk, agent_message_chunk,
     * tool_call, tool_call_update with diff content, then the reply). The phone probe sent no prompts, so the turn's
     * updates follow the schema rather than a capture.
     */
    private val turn = listOf(
        """{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Look at the config first."}}""",
        """{"sessionUpdate":"agent_message_chunk","messageId":"m1","content":{"type":"text","text":"I'll read the config."}}""",
        """{"sessionUpdate":"tool_call","toolCallId":"call_1","title":"Reading configuration file","kind":"read","status":"pending","locations":[{"path":"/workspace/app/config.json","line":3}]}""",
        """{"sessionUpdate":"tool_call_update","toolCallId":"call_1","status":"completed","content":[{"type":"content","content":{"type":"text","text":"{\"debug\": false}"}}]}""",
        """{"sessionUpdate":"agent_message_chunk","messageId":"m2","content":{"type":"text","text":"Now I'll turn debug on."}}""",
        """{"sessionUpdate":"tool_call","toolCallId":"call_2","title":"Edit config.json","kind":"edit","status":"in_progress","content":[{"type":"diff","path":"/workspace/app/config.json","oldText":"{\"debug\": false}","newText":"{\"debug\": true}"}]}""",
        """{"sessionUpdate":"tool_call_update","toolCallId":"call_2","status":"completed"}""",
        """{"sessionUpdate":"agent_message_chunk","messageId":"m3","content":{"type":"text","text":"Done: debug is on."}}""",
    )

    private fun transcript(updates: List<String>): ExternalTranscript =
        updates.fold(ExternalTranscript().user("Turn debug on", 0)) { t, u -> t.apply(parse(u)) }

    @Test
    fun `a turn's tool calls and the narration between them share one steps card, and the last words are the reply`() {
        val t = transcript(turn)
        val change = TrackedChange(1, "u0", "app/config.json", TrackedChange.Kind.MODIFIED, 1, 1, "", binary = false, isDirectory = false, undone = false, canUndo = true)
        val rows = externalRows(ExternalChatState(phase = ExternalPhase.Ready, transcript = t), mapOf("u0" to listOf(change)))
        assertEquals(listOf(ExternalRow.User::class, ExternalRow.Steps::class, ExternalRow.Reply::class, ExternalRow.Changes::class), rows.map { it::class })
        val steps = rows[1] as ExternalRow.Steps
        assertEquals(listOf("t1", "a2", "c3", "a4", "c5"), steps.steps.map { it.key })
        assertEquals(2, steps.calls.size)
        assertEquals("Done: debug is on.", (rows[2] as ExternalRow.Reply).text)
        // The location keeps its line, for opening the file there.
        assertEquals(3, steps.calls.first().call.locations.single().line)
    }

    @Test
    fun `how a finished turn went heads the files it changed`() {
        val t = transcript(turn)
        fun change(id: Long, path: String, undone: Boolean) =
            TrackedChange(id, "u0", path, TrackedChange.Kind.MODIFIED, 1, 1, "", binary = false, isDirectory = false, undone = undone, canUndo = true)
        val record = dev.locus.core.data.acp.AgentTurnRecord("r", "u0", 0, 252_000, dev.locus.core.model.TaskOutcome.DONE, null, 0.04, "USD")
        val changes = mapOf("u0" to listOf(change(1, "a.kt", undone = false), change(2, "b.kt", undone = true)))
        val rows = externalRows(ExternalChatState(phase = ExternalPhase.Ready, transcript = t), changes, mapOf("u0" to record))
        // How the turn went heads the files it changed.
        assertEquals(ExternalRow.Receipt("u0", record), (rows.last() as ExternalRow.Changes).result)
        assertTrue(rows.none { it is ExternalRow.Receipt })
        // A turn that changed none has it as a row of its own.
        assertEquals(ExternalRow.Receipt("u0", record), externalRows(ExternalChatState(phase = ExternalPhase.Ready, transcript = t), emptyMap(), mapOf("u0" to record)).last())
        // While the turn runs again (sent again), or before it ended, there's no receipt.
        val running = record.copy(endedAt = null, outcome = null)
        assertTrue(externalRows(ExternalChatState(phase = ExternalPhase.Ready, transcript = t), changes, mapOf("u0" to running)).none { it is ExternalRow.Receipt || (it is ExternalRow.Changes && it.result != null) })
    }

    @Test
    fun `an error the banner shows is said once, and stays in the chat when the banner goes`() {
        val failure = ExternalFailure("Out of credits", "Hi")
        val t = ExternalTranscript().user("Hi", 0).notice(ExternalItem.Notice.Kind.FAILED, failure.message)
        val banner = ExternalChatState(phase = ExternalPhase.Ready, transcript = t, failed = failure)
        assertTrue(externalRows(banner, emptyMap()).none { it is ExternalRow.Notice })
        assertTrue(externalRows(banner.copy(failed = null), emptyMap()).last() is ExternalRow.Notice)
    }

    @Test
    fun `while the agent works the reply streams, and with nothing moving the working line shows`() {
        val t = transcript(turn)
        val working = externalRows(ExternalChatState(phase = ExternalPhase.Working(0), transcript = t), emptyMap())
        assertTrue((working.last() as ExternalRow.Reply).streaming)
        val waiting = externalRows(ExternalChatState(phase = ExternalPhase.Working(0), transcript = ExternalTranscript().user("Hi", 0)), emptyMap())
        assertEquals(ExternalRow.Working, waiting.last())
        val running = externalRows(ExternalChatState(phase = ExternalPhase.Working(0), transcript = transcript(turn.take(3))), emptyMap())
        assertEquals(ExternalRow.Live("Reading configuration file"), running.last())
        // While it waits for the user nothing moves, whatever tool it left running.
        val asks = ExternalChatState(phase = ExternalPhase.Working(0), transcript = transcript(turn.take(3)), permissions = listOf(ExternalPermission(1, AcpToolCall("call_1", "Read"), emptyList())))
        assertEquals(ExternalRow.Waiting, externalRows(asks, emptyMap()).last())
    }

    @Test
    fun `a thought before a plain answer is its own row, and replies keep their files and named files`() {
        val t = transcript(
            listOf(
                """{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Easy."}}""",
                """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Here: ![panda](/root/p.png)"}}""",
            ),
        ).apply(AcpUpdate.AgentFile(ExternalFile("a.png", "image/png", "inbox/agents/c/a.png", stored = true), null))
        val rows = externalRows(ExternalChatState(transcript = t), emptyMap())
        assertIs<ExternalRow.Thought>(rows[1])
        val reply = assertIs<ExternalRow.Reply>(rows[2])
        assertEquals("Here:", reply.text)
        assertEquals("/root/p.png", reply.refs.single().path)
        assertEquals(setOf("stored:inbox/agents/c/a.png", "agent:/root/p.png"), fileRefs(ExternalChatState(transcript = t)).keys)
    }

    @Test
    fun `narration that names a file stays a reply, so its card shows`() {
        val t = ExternalTranscript().user("x", 0)
            .apply(parse("""{"sessionUpdate":"agent_message_chunk","messageId":"m1","content":{"type":"text","text":"See [log](/tmp/build.log)"}}"""))
            .apply(parse("""{"sessionUpdate":"tool_call","toolCallId":"c","title":"Run","kind":"execute","status":"completed"}"""))
        val rows = externalRows(ExternalChatState(transcript = t), emptyMap())
        assertEquals(listOf(ExternalRow.User::class, ExternalRow.Reply::class, ExternalRow.Steps::class), rows.map { it::class })
    }

    @Test
    fun `the agent's slash commands from Codex's and Claude's real lists match by prefix, then by contains`() {
        fun commands(name: String) = (AcpUpdate.parse(fixture(name)["updates"]!!.jsonArray.first().jsonObject) as AcpUpdate.Commands).commands
        val codex = commands("codex")
        assertEquals(listOf("review", "review-branch"), agentCommandMatches(codex, "rev").map { it.word })
        assertEquals(codex.map { it.word }, agentCommandMatches(codex, "").map { it.word })
        assertEquals(listOf("status"), agentCommandMatches(codex, "STAT").map { it.word })
        val claude = commands("claude")
        // "crawl" starts none of them: the ones that contain it are offered, in the agent's order.
        assertEquals(claude.filter { "crawl" in it.word }.map { it.word }, agentCommandMatches(claude, "crawl").map { it.word })
        assertEquals("deep-research", agentCommandMatches(claude, "deep").single().word)
        assertTrue(agentCommandMatches(claude, "zzz").isEmpty())
    }

    @Test
    fun `mentions are the paths the at-list put in quotes, once each, never absolute or climbing out`() {
        assertEquals(listOf("src/a.kt", "my file.md", "we`ird.txt"), mentionedPaths("Compare `src/a.kt` with `my file.md` and `` we`ird.txt `` and `src/a.kt` again"))
        assertEquals(emptyList(), mentionedPaths("Run `/etc/passwd` and `../secret` please"))
    }
}

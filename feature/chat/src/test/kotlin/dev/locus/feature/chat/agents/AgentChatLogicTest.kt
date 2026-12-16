package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AcpUpdate
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTerminalView
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalUnsent
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.feature.chat.ChatItem
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The agent chat's logic behind the audit's fixes (docs/design/unified-agent-chats.md, "One frame"). */
class AgentChatLogicTest {
    private val phone = ExternalWhere.Phone("projects/garden-app")
    private val mac = ExternalWhere.Ssh("h1", "mac-mini", "/Users/sam/garden-app")

    private fun tool(key: String, title: String, kind: AcpToolKind = AcpToolKind.READ) = ExternalItem.Tool(key, AcpToolCall("id-$key", title, kind, AcpToolStatus.COMPLETED))

    @Test
    fun `narration keeps every character for the Markdown renderer, and long narration stays a reply`() {
        val note = "Let me check `__init__` and **kwargs** first."
        val long = "## What I found\n\n- The build caches nothing\n- Tests run twice\n\nI'll fix both, then run the tests again."
        val t = ExternalTranscript(
            items = listOf(
                ExternalItem.User("u0", "Why is the build slow?", 0),
                ExternalItem.Agent("a1", note), tool("c2", "Read build.gradle"),
                ExternalItem.Agent("a3", long), tool("c4", "Run tests", AcpToolKind.EXECUTE),
            ),
        )
        val rows = externalRows(ExternalChatState(phase = ExternalPhase.Ready, transcript = t), emptyMap())
        assertEquals(listOf(ExternalRow.User::class, ExternalRow.Steps::class, ExternalRow.Reply::class, ExternalRow.Steps::class), rows.map { it::class })
        // The short note goes into the steps whole, not with its emphasis and code marks stripped.
        assertEquals(note, ((rows[1] as ExternalRow.Steps).steps.first() as ExternalItem.Agent).text)
        assertEquals(long, (rows[2] as ExternalRow.Reply).text)
        assertTrue(isNote(note))
        assertFalse(isNote(long))
        assertFalse(isNote("x".repeat(400)))
    }

    @Test
    fun `a reply being written is left as the agent writes it, and its files are found once it's done`() {
        val text = "See [a.kt](/root/a.kt) and"
        val t = ExternalTranscript(items = listOf(ExternalItem.User("u0", "Hi", 0), ExternalItem.Agent("a1", text)))
        val live = externalRows(ExternalChatState(phase = ExternalPhase.Working(0), transcript = t), emptyMap()).last() as ExternalRow.Reply
        assertTrue(live.streaming)
        assertEquals(text, live.text)
        assertTrue(live.refs.isEmpty())
        val done = externalRows(ExternalChatState(phase = ExternalPhase.Ready, transcript = t), emptyMap()).last() as ExternalRow.Reply
        assertEquals(listOf("/root/a.kt"), done.refs.map { it.path })
    }

    @Test
    fun `the screen's state doesn't change from one streamed chunk to the next, the stream does`() {
        val base = ExternalTranscript().user("Hi", 0)
        val one = ExternalChatState(phase = ExternalPhase.Working(0), transcript = base.apply(AcpUpdate.AgentText("Hel", null)))
        val two = one.copy(transcript = one.transcript.apply(AcpUpdate.AgentText("lo", null)), terminals = mapOf("t" to ExternalTerminalView("t", "npm test", "out", false, null)))
        assertEquals(one.forScreen(), two.forScreen())
        assertEquals("Hel", one.streamingText)
        assertEquals("Hello", two.streamingText)
        // Once the turn is done, the text is the state's again.
        val done = two.copy(phase = ExternalPhase.Ready)
        assertEquals("", done.streamingText)
        assertEquals("Hello", (done.forScreen().transcript.items.last() as ExternalItem.Agent).text)
    }

    @Test
    fun `a message that didn't reach the agent is marked on its bubble`() {
        val t = ExternalTranscript().user("Fix it", 0)
        val state = ExternalChatState(transcript = t, unsent = ExternalUnsent(listOf("u0"), "Fix it"))
        assertTrue((externalRows(state, emptyMap()).single() as ExternalRow.User).notSent)
        assertFalse((externalRows(state.copy(unsent = null), emptyMap()).single() as ExternalRow.User).notSent)
    }

    @Test
    fun `replies after the agent ran a command or fetched a page count as outside content, before it they don't`() {
        val t = ExternalTranscript(
            items = listOf(
                ExternalItem.User("u0", "Hi", 0), ExternalItem.Agent("a1", "Plain answer."),
                ExternalItem.User("u2", "Read it", 0), tool("c3", "Read a.kt"), ExternalItem.Agent("a4", "Read."),
                ExternalItem.User("u5", "Fetch it", 0), tool("c6", "Fetch https://example.com", AcpToolKind.FETCH), ExternalItem.Agent("a7", "Fetched."),
            ),
        )
        val replies = externalRows(ExternalChatState(transcript = t), emptyMap()).filterIsInstance<ExternalRow.Reply>()
        assertEquals(listOf(false, false, true), replies.map { it.outside })
        assertEquals(setOf("example.org"), userHosts(listOf(ExternalItem.User("u", "Look at https://example.org/docs", 0))))
    }

    @Test
    fun `relative file links resolve against the session's folder`() {
        assertEquals(AgentLink.Workspace("projects/garden-app/src/Foo.kt", 12), AgentLink.of("src/Foo.kt:12", phone))
        assertEquals(AgentLink.Workspace("projects/garden-app/src/Foo.kt", 3), AgentLink.of("./src/Foo.kt#L3", phone))
        assertEquals(AgentLink.Workspace("projects/garden-app/Foo.kt", null), AgentLink.of("Foo.kt", phone))
        assertEquals(AgentLink.Workspace("projects/other/a.md", null), AgentLink.of("../other/a.md", phone))
        assertEquals(AgentLink.Workspace("projects/garden-app/a.kt", 4), AgentLink.of("/workspace/projects/garden-app/a.kt:4", phone))
        assertEquals(AgentLink.Workspace("projects/garden-app/a b.kt", null), AgentLink.of("file:///workspace/projects/garden-app/a%20b.kt", phone))
        // On a computer it's there, not here: said, not opened.
        assertEquals(AgentLink.Remote("/Users/sam/garden-app/src/Foo.kt", "mac-mini"), AgentLink.of("src/Foo.kt:12", mac))
        // Outside the workspace, or climbing out of it: said, not opened.
        assertIs<AgentLink.Unreachable>(AgentLink.of("/root/.bashrc", phone))
        assertIs<AgentLink.Unreachable>(AgentLink.of("../../../../etc/passwd", phone))
        // Web links and anchors keep the normal chat's handling.
        assertEquals(AgentLink.Web, AgentLink.of("https://example.com/a.kt", phone))
        assertEquals(AgentLink.Web, AgentLink.of("mailto:sam@example.com", phone))
        assertEquals(AgentLink.Web, AgentLink.of("#usage", phone))
    }

    @Test
    fun `the export speaks the agent's chat in the normal chat's shapes`() {
        val items = listOf(
            ExternalItem.User("u0", "Fix it", 0), ExternalItem.Thought("t1", "private"), tool("c2", "Run `npm test`", AcpToolKind.EXECUTE),
            ExternalItem.Agent("a3", "Done."), ExternalItem.Notice("n4", ExternalItem.Notice.Kind.STOPPED),
        )
        val out = exportItems(items)
        assertEquals(listOf(ChatItem.User::class, ChatItem.Note::class, ChatItem.Assistant::class), out.map { it::class })
        assertEquals("Run `npm test`", (out[1] as ChatItem.Note).text)
    }

    @Test
    fun `Discard puts the message back after what the box already holds`() {
        assertEquals("Fix the build", restoredDraft("", "Fix the build"))
        assertEquals("Fix the build", restoredDraft("   ", "Fix the build"))
        assertEquals("and the tests\n\nFix the build", restoredDraft("and the tests", "Fix the build"))
        assertEquals("draft", restoredDraft("draft", ""))
    }

    @Test
    fun `Share during a turn includes the reply being written`() {
        val items = listOf(ExternalItem.User("u0", "Fix it", 0), ExternalItem.Agent("a1", ""))
        // The screen's state has the live reply's text blanked; the stream has it.
        val out = exportItems(items, streaming = "Halfway through the fix")
        assertEquals("Halfway through the fix", (out.last() as ChatItem.Assistant).text)
        assertEquals(1, exportItems(items).size, "nothing written yet: no empty reply")
    }

    @Test
    fun `relative links are percent-decoded, and over SSH a home path stays the computer's`() {
        assertEquals(AgentLink.Workspace("projects/garden-app/src/a b.kt", 2), AgentLink.of("src/a%20b.kt:2", phone))
        assertEquals(AgentLink.Workspace("projects/garden-app/notes/été.md", null), AgentLink.of("./notes/%C3%A9t%C3%A9.md", phone))
        assertEquals(AgentLink.Remote("~/notes/todo.md", "mac-mini"), AgentLink.of("~/notes/todo.md", mac))
        assertEquals(AgentLink.Remote("/Users/sam/garden-app/my file.md", "mac-mini"), AgentLink.of("my%20file.md", mac))
    }
}

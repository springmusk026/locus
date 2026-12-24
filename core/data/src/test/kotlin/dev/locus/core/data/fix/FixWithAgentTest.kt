package dev.locus.core.data.fix

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalChatInfo
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.updates.UpdateBuild
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.FixRequest
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Fix with …" (docs/design/fix-with-agent.md): which agent it picks, and that it only ever makes a chat with a
 * draft: nothing is sent, in Locus's chat or the agent's, and the vault's values never reach the draft.
 */
class FixWithAgentTest {
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val codex = AgentCatalog.builtIn.first { it.id == "codex-acp" }
    private val kiro = AgentCatalog.builtIn.first { it.id == "kiro" }
    private val specs = listOf(claude, codex, kiro)

    private fun chat(agent: String, at: Long, host: String? = null) = ExternalChatInfo("c$at", "t", null, agent, host, at)

    @Test
    fun `the agent used last wins when it's installed and signed in`() {
        val statuses = mapOf("claude-acp" to AgentPhoneStatus.READY, "codex-acp" to AgentPhoneStatus.READY)
        val chats = listOf(chat("claude-acp", 1), chat("codex-acp", 5))
        assertEquals(FixTarget("codex-acp", codex.name), FixWithAgent.choose(specs, statuses, chats))
        // A connected agent counts as ready.
        assertEquals("codex-acp", FixWithAgent.choose(specs, statuses + ("codex-acp" to AgentPhoneStatus.RUNNING), chats)?.agentId)
    }

    @Test
    fun `an agent used last that isn't ready is passed over`() {
        val chats = listOf(chat("codex-acp", 5), chat("kiro", 3))
        for (state in listOf(AgentPhoneStatus.NEEDS_SIGN_IN, AgentPhoneStatus.NOT_INSTALLED, AgentPhoneStatus.INSTALLED, AgentPhoneStatus.CHECKING, AgentPhoneStatus.LINUX_MISSING)) {
            val statuses = mapOf("codex-acp" to state, "kiro" to AgentPhoneStatus.READY)
            assertEquals("kiro", FixWithAgent.choose(specs, statuses, chats)?.agentId, "$state")
        }
    }

    @Test
    fun `a chat on a computer over SSH does not count, the failure is on the phone`() {
        val statuses = mapOf("claude-acp" to AgentPhoneStatus.READY, "codex-acp" to AgentPhoneStatus.READY)
        val chats = listOf(chat("codex-acp", 9, host = "mac"), chat("claude-acp", 2))
        assertEquals("claude-acp", FixWithAgent.choose(specs, statuses, chats)?.agentId)
    }

    @Test
    fun `with no chats a signed-in agent goes before one on its free models only`() {
        val opencode = AgentCatalog.builtIn.first { it.id == "opencode" }
        val statuses = mapOf("opencode" to AgentPhoneStatus.READY_NO_SIGN_IN, "kiro" to AgentPhoneStatus.READY)
        assertEquals("kiro", FixWithAgent.choose(listOf(claude, opencode, kiro), statuses, emptyList())?.agentId)
        assertEquals("opencode", FixWithAgent.choose(listOf(claude, opencode, kiro), statuses - "kiro", emptyList())?.agentId)
        assertEquals("opencode", FixWithAgent.choose(listOf(claude, opencode, kiro), statuses, listOf(chat("opencode", 3)))?.agentId)
    }

    @Test
    fun `with no chats the first ready agent, with none ready Locus`() {
        assertEquals("codex-acp", FixWithAgent.choose(specs, mapOf("codex-acp" to AgentPhoneStatus.READY), emptyList())?.agentId)
        assertNull(FixWithAgent.choose(specs, mapOf("codex-acp" to AgentPhoneStatus.NEEDS_SIGN_IN), listOf(chat("codex-acp", 1))))
        assertNull(FixWithAgent.choose(specs, emptyMap(), emptyList()))
        // An agent that can't run on the phone is never picked.
        assertNull(FixWithAgent.choose(listOf(codex.copy(phoneInstall = null)), mapOf("codex-acp" to AgentPhoneStatus.READY), emptyList()))
        // Antigravity on x86, where it has no build, is still picked where a copy there is ready, never where it's SSH only.
        val agy = AgentCatalog.builtInFor(x86 = true).first { it.id == "antigravity-acp" }
        assertEquals("antigravity-acp", FixWithAgent.choose(listOf(agy), mapOf("antigravity-acp" to AgentPhoneStatus.READY), emptyList())?.agentId)
        assertNull(FixWithAgent.choose(listOf(agy), mapOf("antigravity-acp" to AgentPhoneStatus.DESKTOP_ONLY), emptyList()))
    }

    @Test
    fun `Android's ABI reads as uname would`() {
        assertEquals("aarch64", FixWithAgent.archOf("arm64-v8a"))
        assertEquals("armv7", FixWithAgent.archOf("armeabi-v7a"))
        assertEquals("x86_64", FixWithAgent.archOf("x86_64"))
        assertNull(FixWithAgent.archOf(null))
    }

    private val drafts = ChatDrafts(null)

    /** [vault]: the values the vault holds; null, a vault that can't be read. */
    private fun TestScope.fixer(vault: (TestGraph) -> (suspend () -> Collection<String>?) = { g -> { g.secrets.valuesForScrubbing() } }): Pair<TestGraph, FixWithAgent> {
        val g = TestGraph(backgroundScope)
        return g to FixWithAgent(
            g.externalAgents, g.conversations, g.settingsRepository, vault(g), g.linux, drafts,
            UpdateBuild(enabled = false, debug = false, versionName = "9.9.9"),
        ) { FixWithAgent.Platform("aarch64", "15") }
    }

    private val vaultValue = "vault-only-value-7f3a9c2e"

    private val failure = FixRequest(
        FixRequest.Kind.MCP_SERVER,
        "Files: Failed: it exited with code 1",
        command = "npx -y server --token $vaultValue",
        exitCode = 1,
        log = "Error: bad key $vaultValue\nAuthorization: Bearer abcdefghijklmnop123456",
        agentId = "codex-acp",
    )

    @Test
    fun `with no agent ready, a new Locus chat with the scrubbed draft, and nothing sent`() = runTest {
        val (g, fix) = fixer()
        g.secrets.put(SecretStore.connectorSecret("files"), vaultValue)
        val opened = fix.open(failure, FixDraft.Words(), agent = null)
        assertNull(opened.agent)
        val chat = assertNotNull(g.conversations.get(opened.chatId))
        assertFalse(chat.external)
        assertEquals(0, g.database.messageDao.observeVersion(opened.chatId).first().count)
        // The draft waits as the chat's own unsent text, which both chats read; the route carries none.
        assertEquals(opened.draft, drafts.get(opened.chatId))
        assertFalse(vaultValue in opened.draft)
        assertFalse("abcdefghijklmnop123456" in opened.draft)
        assertTrue("Exit code: 1" in opened.draft)
        assertTrue("- Android 15" in opened.draft)
        assertTrue("- Locus 9.9.9" in opened.draft)
        // Linux isn't installed here, so no Alpine version is claimed.
        assertFalse("Alpine" in opened.draft)
        // The agent being installed is named with its package versions.
        assertTrue(codex.phoneInstall.orEmpty().mapNotNull { it.subject }.all { it in opened.draft })
    }

    @Test
    fun `with an agent picked, the new chat is that agent's, empty, and its draft waits in the box`() = runTest {
        val (g, fix) = fixer()
        val opened = fix.open(failure, FixDraft.Words(), agent = FixTarget("codex-acp", codex.name))
        assertEquals("codex-acp", opened.agent?.agentId)
        assertTrue(assertNotNull(g.conversations.get(opened.chatId)).external)
        val row = assertNotNull(g.database.externalAgentChatDao.get(opened.chatId))
        assertEquals("codex-acp", row.agentId)
        assertNull(row.hostId)
        // Nothing was written to the agent: no user item in its transcript, and no Locus message either.
        assertFalse("\"user\"" in row.transcript)
        assertEquals(0, g.database.messageDao.observeVersion(opened.chatId).first().count)
        assertEquals(opened.draft, drafts.get(opened.chatId))
    }

    @Test
    fun `an agent that can't take the chat leaves it Locus's`() = runTest {
        val (g, fix) = fixer()
        val opened = fix.open(failure, FixDraft.Words(), agent = FixTarget("no-such-agent", "Nope"))
        assertNull(opened.agent)
        // Asked for, so the app can say the chat stayed Locus's.
        assertEquals("no-such-agent", opened.wanted?.agentId)
        assertFalse(assertNotNull(g.conversations.get(opened.chatId)).external)
    }

    @Test
    fun `a service's draft reads its log when the screen had none`() = runTest {
        val (_, fix) = fixer()
        // No such service: the draft still builds, with no output.
        val draft = fix.draft(FixRequest(FixRequest.Kind.SERVICE, "web: Crashed", command = "python app.py", exitCode = 2, serviceId = "web"), FixDraft.Words())
        assertTrue("It printed nothing." in draft)
        assertTrue("Exit code: 2" in draft)
    }

    @Test
    fun `with the vault unreadable, a server's stderr and a service's log are left out, and the terminal's kept`() = runTest {
        val (_, fix) = fixer { { null } }
        val mcp = fix.draft(failure, FixDraft.Words())
        assertFalse("bad key" in mcp)
        assertTrue(FixDraft.Words().withheld in mcp)
        // The command's flag value is still masked by shape.
        assertFalse(vaultValue in mcp)
        val terminal = fix.draft(FixRequest(FixRequest.Kind.TERMINAL, "A command", log = "make: Error 2"), FixDraft.Words())
        assertTrue("make: Error 2" in terminal)
    }

    @Test
    fun `a failure of Linux itself always goes to Locus`() {
        assertTrue(FixRequest.Kind.LINUX_SETUP in FixWithAgent.LOCUS_ONLY)
        assertFalse(FixRequest.Kind.AGENT_INSTALL in FixWithAgent.LOCUS_ONLY)
    }
}

package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Codex on the phone, where its own sandbox can't start (#880): the modes offered, a chat that comes back in one that fails, and an older Codex. */
class PhoneModesTest {
    private val codex = AgentCatalog.builtIn.first { it.id == "codex-acp" }
    private val phone = ExternalWhere.Phone("projects/app")
    private val ssh = ExternalWhere.Ssh("h", "mac", "/src")

    private object NoStore : ExternalChatStore {
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) = Unit
        override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
    }

    /** codex-acp's mode option, as 2.17.0 lists it with Host sandbox on, or as 2.16.1 does. */
    private fun modes(current: String, all: List<String> = WITH_HOST) = JsonArray(
        listOf(
            buildJsonObject {
                put("id", "mode"); put("name", "Mode"); put("category", "mode"); put("type", "select"); put("currentValue", current)
                put("options", JsonArray(all.map { buildJsonObject { put("value", it); put("name", it) } }))
            },
        ),
    )

    private fun FakeAcpAgent.codex(version: String, opensIn: String, all: List<String> = WITH_HOST) {
        loadSession = true
        val hello = on.getValue("initialize")
        on["initialize"] = { p -> JsonObject((hello(p) as JsonObject) + ("agentInfo" to buildJsonObject { put("name", "codex-acp"); put("version", version) })) }
        on["session/new"] = { buildJsonObject { put("sessionId", "s1"); put("configOptions", modes(opensIn, all)) } }
        on["session/load"] = { buildJsonObject { put("configOptions", modes(opensIn, all)) } }
        on["session/set_config_option"] = { p -> buildJsonObject { put("configOptions", modes(p.getValue("value").jsonPrimitive.content, all)) } }
    }

    private fun TestScope.session(where: ExternalWhere, agent: MutableList<FakeAcpAgent>, previous: String? = null, script: FakeAcpAgent.() -> Unit) = ExternalAgentSession(
        chatId = "chat-1234567890", spec = codex, where = where, initial = ExternalTranscript(), sessionId = previous,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { it.script(); agent += it } },
        store = NoStore, files = null, parent = backgroundScope, persistDelayMs = 10,
    )

    private suspend fun ExternalAgentSession.opened(): ExternalChatState {
        connect()
        return state.first { it.phase is ExternalPhase.Ready || (it.phase as? ExternalPhase.Offline)?.problem != null }
    }

    private val ExternalChatState.mode: String? get() = modeOption?.current
    private val ExternalChatState.offered: List<String> get() = modeOption?.choices.orEmpty().map { it.value }

    @Test
    fun `on the phone only the modes that work are offered, over SSH all of them`() = runTest {
        val here = session(phone, mutableListOf()) { codex("2.17.0", "external-sandbox") }.opened()
        assertEquals(listOf("agent-full-access", "external-sandbox"), here.offered)
        assertNull(here.modeTrouble)
        val there = session(ssh, mutableListOf()) { codex("2.17.0", "agent", WITHOUT_HOST) }.opened()
        assertEquals(WITHOUT_HOST to "agent", there.offered to there.mode)
        assertNull(there.modeTrouble)
    }

    @Test
    fun `a chat saved in a mode that no longer works goes on in Host sandbox before its message is sent`() = runTest {
        for (saved in listOf("read-only", "workspace-write", "agent", "permission-profile:mine")) {
            val agents = mutableListOf<FakeAcpAgent>()
            val s = session(phone, agents, previous = "s1") { codex("2.17.0", saved, WITH_HOST + "permission-profile:mine") }
            s.send("run pwd")
            val after = s.state.first { it.phase is ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
            assertEquals("external-sandbox", after.mode, saved)
            val sent = agents.single().received.mapNotNull { (it["method"] as? JsonPrimitive)?.content }
            assertTrue(sent.indexOf("session/set_config_option") in 0 until sent.indexOf("session/prompt"), "$saved: $sent")
            assertEquals("external-sandbox", agents.single().sent("session/set_config_option").single().params().getValue("value").jsonPrimitive.content)
        }
    }

    @Test
    fun `a chat Codex won't move out of a mode that fails doesn't open in it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(phone, agents, previous = "s1") {
            codex("2.17.0", "agent")
            on["session/set_config_option"] = { error(received.last().getValue("id"), -32602, "Invalid params"); null }
        }
        assertIs<ExternalPhase.Offline>(s.opened().phase)
        assertTrue(agents.single().sent("session/prompt").isEmpty())
    }

    @Test
    fun `Codex changing to a mode that fails by itself is brought back`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(phone, agents) { codex("2.17.0", "external-sandbox") }
        s.opened()
        agents.single().update(buildJsonObject { put("sessionUpdate", "config_option_update"); put("configOptions", modes("agent")) })
        // Moved once the agent was asked, not only on the screen.
        testScheduler.runCurrent()
        assertEquals("external-sandbox", agents.single().sent("session/set_config_option").single().params().getValue("value").jsonPrimitive.content)
        assertEquals("external-sandbox", s.state.value.mode)
    }

    @Test
    fun `Full access is only ever the user's own choice, and stays while the chat is open`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(phone, agents) { codex("2.17.0", "external-sandbox") }
        s.opened()
        assertTrue(agents.single().sent("session/set_config_option").isEmpty())
        s.setOption("mode", "agent-full-access")
        assertEquals("agent-full-access", s.state.first { it.mode == "agent-full-access" }.mode)
        testScheduler.runCurrent()
        assertEquals(listOf("agent-full-access"), agents.single().sent("session/set_config_option").map { it.params().getValue("value").jsonPrimitive.content })
    }

    @Test
    fun `an older Codex is said to need the update, and never gets full access from Locus`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val old = session(phone, agents) { codex("2.16.1", "agent", WITHOUT_HOST) }.opened()
        assertEquals(ModeTrouble.OUTDATED, old.modeTrouble)
        assertEquals("agent", old.mode)
        assertEquals(listOf("agent", "agent-full-access"), old.offered)
        assertTrue(agents.single().sent("session/set_config_option").isEmpty())
        assertNull(session(ssh, mutableListOf()) { codex("2.16.1", "agent", WITHOUT_HOST) }.opened().modeTrouble)
    }

    @Test
    fun `a new Codex that doesn't offer Host sandbox isn't said to be old`() = runTest {
        for (version in listOf("2.17.0", "2.18.1", "3.0.0")) {
            assertEquals(ModeTrouble.NOT_ALLOWED, session(phone, mutableListOf()) { codex(version, "agent", WITHOUT_HOST) }.opened().modeTrouble, version)
        }
        // Commands do run in Full access.
        assertNull(session(phone, mutableListOf()) { codex("2.17.0", "agent-full-access", WITHOUT_HOST) }.opened().modeTrouble)
    }

    @Test
    fun `a command the sandbox stopped is told from any other failure`() {
        val words = "error building bubblewrap command: cannot establish app-server socket mount isolation\n"
        val failed = AcpToolCall("c1", "pwd", AcpToolKind.EXECUTE, AcpToolStatus.FAILED, listOf(AcpToolContent.Text("```\n$words```")))
        assertTrue(PhoneModes.sandboxFailed(failed))
        assertTrue(PhoneModes.sandboxFailed(failed.copy(content = listOf(AcpToolContent.Terminal("t1", words, exitCode = 1)))))
        // A command that printed the words and worked (a search in Codex's own source, say) isn't one.
        assertFalse(PhoneModes.sandboxFailed(failed.copy(status = AcpToolStatus.COMPLETED)))
        assertFalse(PhoneModes.sandboxFailed(failed.copy(content = listOf(AcpToolContent.Text("sh: pwdd: not found")))))
    }

    private companion object {
        val WITHOUT_HOST = listOf("read-only", "workspace-write", "agent", "agent-full-access")
        val WITH_HOST = WITHOUT_HOST + "external-sandbox"
    }
}

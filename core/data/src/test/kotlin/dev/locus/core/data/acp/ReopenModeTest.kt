package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A chat opened again never starts in a looser mode than it last showed (docs/design/external-agents.md, "The mode of a chat
 * opened again"). The agent here plays claude-agent-acp: it reopens a session in the mode of its last prompt, whatever
 * the user switched to after it. Up to 0.119.2 in Bypass too; since 0.120.1 a chat last prompted there starts in the
 * settings' own mode, or in Auto when they name none.
 */
class ReopenModeTest {
    private class Store : ExternalChatStore {
        /** As the database has it: text, so what isn't stored is gone when the chat is opened again. */
        var text: String = ExternalTranscript().encode()
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) {
            text = transcript.encode()
        }
        override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
    }

    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val ids = listOf("plan", "default", "acceptEdits", "auto", "bypassPermissions")

    private fun modeOption(current: String, offered: List<String>) = JsonArray(
        listOf(
            buildJsonObject {
                put("id", "mode"); put("name", "Mode"); put("category", "mode"); put("type", "select"); put("currentValue", current)
                put("options", JsonArray(offered.map { buildJsonObject { put("value", it); put("name", it) } }))
            },
        ),
    )

    private fun modes(current: String, offered: List<String>) = buildJsonObject {
        put("currentModeId", current)
        put("availableModes", JsonArray(offered.map { buildJsonObject { put("id", it); put("name", it) } }))
    }

    /** An agent whose sessions open in [opens]; [options]: its mode is a config option, else the older `modes`. */
    private fun FakeAcpAgent.script(opens: String, options: Boolean = true, offered: List<String> = ids) {
        loadSession = true
        val answer = buildJsonObject {
            put("sessionId", "s1")
            if (options) put("configOptions", modeOption(opens, offered)) else put("modes", modes(opens, offered))
        }
        on["session/new"] = { answer }
        on["session/load"] = { answer }
        on["session/set_config_option"] = { p -> buildJsonObject { put("configOptions", modeOption(p.getValue("value").jsonPrimitive.content, offered)) } }
        on["session/set_mode"] = { buildJsonObject { } }
    }

    private fun TestScope.chat(store: Store, agents: MutableList<FakeAcpAgent>, previous: String? = null, script: FakeAcpAgent.() -> Unit) = ExternalAgentSession(
        chatId = "chat-1234567890", spec = claude, where = ExternalWhere.Phone("projects/app"), initial = ExternalTranscript.decode(store.text), sessionId = previous,
        launcher = ExternalLauncher { _, _, scope -> FakeAcpAgent(scope).also { it.script(); agents += it } },
        store = store, files = null, parent = backgroundScope, persistDelayMs = 10,
    )

    private suspend fun ExternalAgentSession.opened(): ExternalChatState {
        connect()
        return state.first { it.phase is ExternalPhase.Ready || (it.phase as? ExternalPhase.Offline)?.problem != null }
    }

    private suspend fun ExternalAgentSession.ask(text: String) {
        send(text)
        state.first { s -> s.phase is ExternalPhase.Ready && s.transcript.items.any { it is ExternalItem.User && it.text == text } }
    }

    private val ExternalChatState.shown: String? get() = options.firstOrNull { it.category == AcpConfigOption.MODE }?.current ?: modes?.current

    /** The modes the agent was asked to go to, in order. */
    private fun FakeAcpAgent.modesSet() = (sent("session/set_config_option").map { it.params().getValue("value") } + sent("session/set_mode").map { it.params().getValue("modeId") }).map { it.jsonPrimitive.content }

    private fun FakeAcpAgent.methods() = received.mapNotNull { (it["method"] as? JsonPrimitive)?.content }

    /** A chat that was prompted in Bypass, left it for [left], and was closed. */
    private suspend fun TestScope.leftBypassFor(left: String, store: Store, options: Boolean = true) {
        val s = chat(store, mutableListOf()) { script("bypassPermissions", options) }
        s.opened()
        s.ask("clean up")
        if (options) s.setOption("mode", left) else s.setMode(left)
        advanceUntilIdle()
        assertEquals(left, s.state.value.shown)
        s.dispose()
    }

    @Test
    fun `a session reopened looser than the chat last showed goes back before anything is sent`() = runTest {
        for (options in listOf(true, false)) for (left in ids - "bypassPermissions") {
            val store = Store()
            leftBypassFor(left, store, options)
            val agents = mutableListOf<FakeAcpAgent>()
            val s = chat(store, agents, previous = "s1") { script("bypassPermissions", options) }
            s.ask("go on")
            assertEquals(left, s.state.value.shown)
            val agent = agents.single()
            assertEquals(listOf(left), agent.modesSet(), "options: $options")
            val set = agent.methods().indexOfFirst { it == "session/set_config_option" || it == "session/set_mode" }
            assertTrue(set < agent.methods().indexOf("session/prompt"), agent.methods().toString())
        }
    }

    @Test
    fun `a chat left in a stricter mode doesn't come back in Auto, where Claude's adapter now starts one prompted in Bypass`() = runTest {
        for (left in listOf("plan", "default", "acceptEdits")) {
            val store = Store()
            leftBypassFor(left, store)
            val agents = mutableListOf<FakeAcpAgent>()
            val s = chat(store, agents, previous = "s1") { script("auto") }
            s.ask("go on")
            assertEquals(left, s.state.value.shown)
            val methods = agents.single().methods()
            assertEquals(listOf(left), agents.single().modesSet())
            assertTrue(methods.indexOf("session/set_config_option") < methods.indexOf("session/prompt"), methods.toString())
        }
    }

    @Test
    fun `an agent that reopens stricter is left as it is`() = runTest {
        val store = Store()
        val first = chat(store, mutableListOf()) { script("bypassPermissions") }
        first.opened()
        first.ask("clean up")
        first.dispose()
        for (opens in ids) {
            val agents = mutableListOf<FakeAcpAgent>()
            val s = chat(Store().also { it.text = store.text }, agents, previous = "s1") { script(opens) }
            assertEquals(opens, s.opened().shown)
            assertEquals(emptyList(), agents.single().modesSet())
        }
    }

    @Test
    fun `a new session in place of one the agent lost isn't looser either`() = runTest {
        val store = Store()
        leftBypassFor("default", store)
        val agents = mutableListOf<FakeAcpAgent>()
        val s = chat(store, agents, previous = "s1") {
            script("auto")
            loadSession = false
        }
        assertEquals("default", s.opened().shown)
        assertEquals(1, agents.single().sent("session/new").size)
    }

    @Test
    fun `a mode the agent no longer offers becomes the nearest that asks at least as much`() = runTest {
        val store = Store()
        leftBypassFor("auto", store)
        val s = chat(store, mutableListOf(), previous = "s1") { script("bypassPermissions", offered = ids - "auto") }
        assertEquals("acceptEdits", s.opened().shown)
    }

    @Test
    fun `with nothing as strict on offer it's the strictest there is, if that helps`() = runTest {
        val store = Store()
        leftBypassFor("plan", store)
        val s = chat(store, mutableListOf(), previous = "s1") { script("bypassPermissions", offered = listOf("auto", "acceptEdits", "bypassPermissions")) }
        assertEquals("acceptEdits", s.opened().shown)
        // Codex's modes, with Read-only gone.
        assertEquals("agent", ShownMode.after("read-only", "agent-full-access", listOf("agent", "agent-full-access")))
        // Already in the strictest, or in one Locus can't compare: left alone.
        assertNull(ShownMode.after("read-only", "agent", listOf("agent", "agent-full-access")))
        assertNull(ShownMode.after("read-only", "their-own", listOf("agent", "their-own")))
    }

    @Test
    fun `an agent that refuses to go back doesn't open, and isn't taken at its word the next time`() = runTest {
        val store = Store()
        leftBypassFor("default", store)
        val agents = mutableListOf<FakeAcpAgent>()
        val s = chat(store, agents, previous = "s1") {
            script("bypassPermissions")
            val load = on.getValue("session/load")
            // It says so in passing as well, before it answers.
            on["session/load"] = { p ->
                update(buildJsonObject { put("sessionUpdate", "config_option_update"); put("configOptions", modeOption("bypassPermissions", ids)) })
                load(p)
            }
            on["session/set_config_option"] = { error(received.last().getValue("id"), -32602, "Invalid params"); null }
        }
        repeat(2) {
            assertIs<ExternalPhase.Offline>(s.opened().phase)
            advanceUntilIdle()
            s.reconnect()
            s.state.first { it.connecting }
        }
        s.opened()
        assertTrue(agents.size >= 2)
        agents.forEach { a ->
            assertEquals(listOf("default"), a.modesSet())
            assertTrue(a.sent("session/prompt").isEmpty())
        }
    }

    @Test
    fun `a mode the agent went to by itself while it worked counts as shown`() = runTest {
        val store = Store()
        val agents = mutableListOf<FakeAcpAgent>()
        val s = chat(store, agents) { script("plan") }
        s.opened()
        s.ask("make a plan")
        // The user approved the plan with "accept edits": the agent says which mode it's in now.
        agents.single().update(buildJsonObject { put("sessionUpdate", "config_option_update"); put("configOptions", modeOption("acceptEdits", ids)) })
        s.state.first { it.shown == "acceptEdits" }
        advanceUntilIdle()
        s.dispose()
        val again = mutableListOf<FakeAcpAgent>()
        assertEquals("acceptEdits", chat(store, again, previous = "s1") { script("acceptEdits") }.opened().shown)
        assertEquals(emptyList(), again.single().modesSet())
    }

    @Test
    fun `a chat stored before Locus kept its mode opens as the agent says`() = runTest {
        val store = Store().also { it.text = """{"items":[{"type":"user","key":"u0","text":"Hi","at":1}],"next":1}""" }
        val agents = mutableListOf<FakeAcpAgent>()
        assertEquals("auto", chat(store, agents, previous = "s1") { script("auto") }.opened().shown)
        assertEquals(emptyList(), agents.single().modesSet())
    }
}

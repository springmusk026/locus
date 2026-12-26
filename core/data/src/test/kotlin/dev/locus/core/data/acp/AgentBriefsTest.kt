package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultAccess
import dev.locus.core.datastore.VaultState
import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.SshHost
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What an agent is told about where it runs (docs/design/external-agents.md, "What an agent is told"). */
class AgentBriefsTest {
    private val agent = CustomAgent("fake-agent", "Fake", "fake-acp")

    private fun TestScope.graph(vararg refuse: String, takes: Boolean = true, agents: MutableList<FakeAcpAgent> = mutableListOf()): TestGraph =
        TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent))).also { g ->
            g.externalAgents.launcher = ExternalLauncher { _, _, scope: CoroutineScope ->
                FakeAcpAgent(scope).also { a ->
                    a.on["initialize"] = {
                        buildJsonObject {
                            put("protocolVersion", 1)
                            putJsonObject("agentCapabilities") {
                                put("loadSession", true)
                                putJsonObject("sessionCapabilities") { if (takes) putJsonObject("systemPrompt") { } }
                            }
                        }
                    }
                    a.on["session/load"] = { buildJsonObject { } }
                    for (method in refuse) {
                        val normal = a.on[method]
                        a.on[method] = { p -> if ("systemPrompt" in p) null.also { error(sent(method).last().getValue("id"), AcpException.INVALID_PARAMS, "no") } else normal?.invoke(this, p) }
                    }
                    agents += a
                }
            }
        }

    private fun prompt(request: JsonElement): JsonObject? = request.jsonObject.params()["systemPrompt"]?.jsonObject

    private suspend fun TestGraph.ready(chat: String): ExternalAgentSession =
        assertNotNull(externalAgents.show(chat)).also { s -> s.state.first { it.phase == ExternalPhase.Ready } }

    private suspend fun TestGraph.project(instructions: String): String =
        assertNotNull(projects.create("Garden", "garden")).id.also { projects.setInstructions(it, instructions) }

    @Test
    fun `an agent that takes it is told where it runs, after its own prompt`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents = agents)
        g.ready(g.externalAgents.create(agent.id, projectId = null, hostId = null))
        val sent = assertNotNull(prompt(agents.single().sent("session/new").single()))
        assertEquals(setOf("mode", "content"), sent.keys)
        assertEquals("append", sent.getValue("mode").jsonPrimitive.content)
        val block = sent.getValue("content").jsonArray.single().jsonObject
        assertEquals("text", block.getValue("type").jsonPrimitive.content)
        assertEquals(AgentBriefs.ON_PHONE, block.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun `a chat on the phone tells the list its agent's version, and an update's isn't undone by the chat still open`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent)))
        g.externalAgents.launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope) }
        val session = g.ready(g.externalAgents.create(agent.id, projectId = null, hostId = null))
        assertEquals("1.0", g.externalAgents.versions.states.first { it.isNotEmpty() }[agent.id])
        g.externalAgents.versions.heard(agent.id, "2.0")
        session.send("Hi")
        session.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.isNotEmpty() }
        testScheduler.runCurrent()
        assertEquals("2.0", g.externalAgents.versions.states.value[agent.id])
    }

    @Test
    fun `a chat on a machine tells its agent's version, and an update's isn't undone by the chat still open`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent), sshHosts = listOf(SshHost(id = "h1", alias = "studio", host = "10.0.0.2", user = "sam"))))
        g.externalAgents.launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope) }
        val machines = g.externalAgents.machines
        val key = MachineAgent(agent.id, "h1")
        val session = g.ready(g.externalAgents.create(agent.id, projectId = null, hostId = "h1", folder = "/home/sam/app"))
        testScheduler.runCurrent()
        assertEquals(MachineAgentState.Status.READY to "1.0", machines.states.value[key]?.let { it.status to it.version })
        machines.heard(agent.id, "h1", "2.0")
        session.send("Hi")
        session.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.isNotEmpty() }
        testScheduler.runCurrent()
        assertEquals("2.0", machines.states.value[key]?.version)
    }

    @Test
    fun `an agent that doesn't say it takes it gets nothing`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(takes = false, agents = agents)
        g.ready(g.externalAgents.create(agent.id, projectId = null, hostId = null))
        assertNull(prompt(agents.single().sent("session/new").single()))
    }

    @Test
    fun `a session picked up again is told again`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(agents = agents)
        g.ready(g.externalAgents.openSession(agent.id, projectId = null, hostId = null, sessionId = "old", title = null))
        assertNotNull(prompt(agents.single().sent("session/load").single()))
    }

    @Test
    fun `resume carries it too, and no text sends no field`() = runTest {
        val a = FakeAcpAgent(backgroundScope).also { it.on["session/resume"] = { buildJsonObject { } } }
        val client = AcpClient(a, backgroundScope, Host, files = false, terminalAuth = false)
        client.start()
        client.resumeSession("s", "/workspace", told = "Hi")
        client.resumeSession("s", "/workspace", told = " ")
        assertEquals(listOf(true, false), a.sent("session/resume").map { prompt(it) != null })
    }

    @Test
    fun `an agent that refuses the text opens the same session without it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph("session/load", agents = agents)
        val session = g.ready(g.externalAgents.openSession(agent.id, projectId = null, hostId = null, sessionId = "old", title = null))
        assertEquals(listOf(true, false), agents.single().sent("session/load").map { prompt(it) != null })
        assertTrue(agents.single().sent("session/new").isEmpty())
        assertTrue(session.state.value.briefRefused)
    }

    @Test
    fun `the project's instructions go only to the agent the user allowed`() = runTest {
        val g = graph()
        val id = g.project("Water the plants.")
        val off = g.externalAgents.briefs.of("claude-acp", onPhone = true, projectId = id)
        assertEquals(AgentBrief(AgentBriefs.ON_PHONE, "Garden", AgentBrief.Instructions.OFF), off)
        g.externalAgents.briefs.setInstructions(id, "claude-acp", on = true)
        val on = g.externalAgents.briefs.of("claude-acp", onPhone = true, projectId = id)
        assertEquals(AgentBrief.Instructions.SENT, on.instructions)
        assertEquals("${AgentBriefs.ON_PHONE}\n\n${AgentBriefs.HEADING}\n\nWater the plants.", on.text)
        assertEquals(AgentBrief.Instructions.OFF, g.externalAgents.briefs.of("codex-acp", onPhone = true, projectId = id).instructions)
        // Off again leaves nothing behind.
        g.externalAgents.briefs.setInstructions(id, "claude-acp", on = false)
        assertEquals(emptyMap(), g.settingsRepository.current().agentInstructions)
    }

    @Test
    fun `a project without instructions, and a chat without a project, give the facts of the place`() = runTest {
        val g = graph()
        val id = g.project("")
        g.externalAgents.briefs.setInstructions(id, "claude-acp", on = true)
        assertEquals(AgentBrief(AgentBriefs.ON_PHONE, "Garden"), g.externalAgents.briefs.of("claude-acp", onPhone = true, projectId = id))
        val machine = g.externalAgents.briefs.of("claude-acp", onPhone = false, projectId = null)
        assertEquals(AgentBrief(AgentBriefs.ON_MACHINE), machine)
        listOf("Alpine", "proot", "apk").forEach { assertFalse(it in machine.text, it) }
    }

    @Test
    fun `a saved key in the instructions is taken out`() = runTest {
        val g = graph()
        g.secrets.put(SecretStore.connectorSecret("DEPLOY"), "zq81-plant-value-7731")
        val id = g.project("Deploy with zq81-plant-value-7731 please.")
        g.externalAgents.briefs.setInstructions(id, "claude-acp", on = true)
        val text = g.externalAgents.briefs.of("claude-acp", onPhone = true, projectId = id).text
        assertFalse("zq81-plant-value-7731" in text, text)
        assertTrue("Deploy with" in text)
    }

    @Test
    fun `with the keys unreadable the instructions stay here`() = runTest {
        val closed = TestGraph(backgroundScope, vault = ClosedVault)
        val id = closed.project("Water the plants.")
        closed.externalAgents.briefs.setInstructions(id, "claude-acp", on = true)
        val brief = closed.externalAgents.briefs.of("claude-acp", onPhone = true, projectId = id)
        assertEquals(AgentBrief(AgentBriefs.ON_PHONE, "Garden", AgentBrief.Instructions.UNCHECKED), brief)
    }

    @Test
    fun `deleting the project ends it`() = runTest {
        val g = graph()
        val id = g.project("Water the plants.")
        g.externalAgents.briefs.setInstructions(id, "claude-acp", on = true)
        g.projects.delete(id)
        assertEquals(emptyMap(), g.settingsRepository.current().agentInstructions)
    }

    private object Host : AcpClientHost {
        override fun onUpdate(sessionId: String, update: AcpUpdate) = Unit
        override suspend fun requestPermission(request: AcpPermissionRequest): String? = null
        override suspend fun readTextFile(sessionId: String, path: String, line: Int?, limit: Int?) = ""
        override suspend fun writeTextFile(sessionId: String, path: String, content: String) = Unit
    }
}

/** Saved keys that can't be read. */
internal object ClosedVault : VaultAccess {
    override val state = MutableStateFlow<VaultState>(VaultState.Locked)
    override fun ensureOpen(): VaultState = VaultState.Locked
    override fun reset(): VaultState = VaultState.Locked
}

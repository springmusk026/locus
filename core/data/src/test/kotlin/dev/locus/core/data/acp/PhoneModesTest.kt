package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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

    private object NoHost : AcpClientHost {
        override fun onUpdate(sessionId: String, update: AcpUpdate) = Unit
        override suspend fun requestPermission(request: AcpPermissionRequest): String? = null
        override suspend fun readTextFile(sessionId: String, path: String, line: Int?, limit: Int?) = ""
        override suspend fun writeTextFile(sessionId: String, path: String, content: String) = Unit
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

    private fun TestScope.session(where: ExternalWhere, agent: MutableList<FakeAcpAgent>, previous: String? = null, queue: List<ExternalQueued> = emptyList(), script: FakeAcpAgent.() -> Unit) = ExternalAgentSession(
        chatId = "chat-1234567890", spec = codex, where = where, initial = ExternalTranscript(), sessionId = previous,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { it.script(); agent += it } },
        store = NoStore, files = null, parent = backgroundScope, persistDelayMs = 10, initialQueue = queue,
    )

    private fun FakeAcpAgent.modesSet() = sent("session/set_config_option").map { it.params().getValue("value").jsonPrimitive.content }

    /** What a thread of Codex's really runs with, whatever mode its adapter says: when it asks, and its sandbox. */
    private data class Permissions(val approval: String, val sandbox: String) {
        /** Codex's own rule (codex-rs/core/src/exec_policy.rs, tools/sandboxing.rs at rust-v0.179.0) for a command nothing allows; in any other sandbox it can't start on the phone. */
        val runsUnasked: Boolean get() = approval in setOf("never", "on-request") && sandbox in setOf("danger-full-access", "external-sandbox")
    }

    /**
     * codex-acp 2.17.0 with Codex behind it, as [command] starts it: the mode it reports is INITIAL_AGENT_MODE's, while the
     * thread has what CODEX_CONFIG gives, else what's [onDisk]. A mode that's set reaches the thread; a turn Codex starts by
     * itself runs with what the thread has ([turns]).
     */
    private inner class RealCodex(private val agent: FakeAcpAgent, command: String, private val onDisk: Permissions, private val goal: Boolean = false) {
        private val config = Regex("""CODEX_CONFIG='((?:[^']|'\\'')*)'""").find(command)?.let { Json.parseToJsonElement(it.groupValues[1].replace("""'\''""", "'")).jsonObject }.orEmpty()
        private val reported = Regex("INITIAL_AGENT_MODE='([^']*)'").find(command)?.groupValues?.get(1) ?: "agent"
        var thread: Permissions? = null
        val turns = mutableListOf<Permissions>()

        private fun configured(key: String) = config[key]?.jsonPrimitive?.content

        private fun opened(saved: Permissions) {
            thread = Permissions(configured("approval_policy") ?: saved.approval, configured("sandbox_mode") ?: saved.sandbox)
        }

        init {
            agent.codex("2.17.0", reported)
            agent.on["session/new"] = {
                // Codex refuses this value in a new thread's config, not in a resumed one's.
                if (configured("approval_policy") == "untrusted") {
                    error(received.last().getValue("id"), -32603, "approval_policy = \"untrusted\" is no longer supported; remove this setting")
                    null
                } else {
                    opened(Permissions("on-request", "workspace-write"))
                    buildJsonObject { put("sessionId", "s1"); put("configOptions", modes(reported)) }
                }
            }
            agent.on["session/load"] = {
                // The policy on disk stays, whatever the config says; its sandbox doesn't.
                thread = Permissions(onDisk.approval, configured("sandbox_mode") ?: onDisk.sandbox)
                // Codex goes on with an active goal at once, before anyone could set a mode.
                if (goal) turns += thread!!
                buildJsonObject { put("configOptions", modes(reported)) }
            }
            agent.on["session/set_config_option"] = { p ->
                val mode = p.getValue("value").jsonPrimitive.content
                thread = if (mode == "external-sandbox") HOST else FULL
                buildJsonObject { put("configOptions", modes(mode)) }
            }
        }
    }

    private fun TestScope.realCodex(codexes: MutableList<RealCodex>, previous: String? = null, onDisk: Permissions = FULL, goal: Boolean = false) = ExternalAgentSession(
        chatId = "chat-1234567890", spec = codex, where = phone, initial = ExternalTranscript(), sessionId = previous,
        launcher = ExternalLauncher { command, _, scope -> FakeAcpAgent(scope).also { codexes += RealCodex(it, command, onDisk, goal) } },
        store = NoStore, files = null, parent = backgroundScope, persistDelayMs = 10,
    )

    @Test
    fun `a goal Codex goes on with as a chat saved in Full access opens doesn't run commands unasked`() = runTest {
        val codexes = mutableListOf<RealCodex>()
        realCodex(codexes, previous = "s1", goal = true).opened()
        val turn = codexes.single().turns.single()
        assertFalse(turn.runsUnasked, "$turn")
    }

    @Test
    fun `an opened chat has Host sandbox in Codex too, not only as the mode its adapter reports`() = runTest {
        for (previous in listOf("s1", null)) {
            val codexes = mutableListOf<RealCodex>()
            val s = realCodex(codexes, previous).opened()
            assertIs<ExternalPhase.Ready>(s.phase)
            assertEquals("external-sandbox" to HOST, s.mode to codexes.single().thread)
        }
    }

    @Test
    fun `Codex's memories, which it writes without asking, are off on the phone`() {
        val config = Json.parseToJsonElement(codex.phoneModes!!.env("/workspace/app").getValue("CODEX_CONFIG")).jsonObject
        assertEquals("false", config.getValue("features").jsonObject.getValue("memories").jsonPrimitive.content)
    }

    /** The text of every prompt and steered message the agent got. */
    private fun FakeAcpAgent.told() = (sent("session/prompt") + sent("_session/steering")).map { it.params().getValue("prompt").jsonArray.first().jsonObject.getValue("text").jsonPrimitive.content }

    /** What codex-acp takes [text] for: a command's name, or null for an ordinary message (src/CodexCommands.ts, `parseCommand`). */
    private fun command(text: String) = text.trim { it.isWhitespace() || it == '\uFEFF' }.takeIf { it.startsWith("/") }?.drop(1)?.trim()?.split(Regex("\\s+"))?.first()?.lowercase()

    @Test
    fun `a review command goes as an ordinary message on the phone, however it's written`() = runTest {
        for (typed in listOf("/review", "/review look at the login", "/review-branch main", "/review-commit abc123", " / Review", "\uFEFF/REVIEW\nplease")) {
            val agents = mutableListOf<FakeAcpAgent>()
            val s = session(phone, agents) { codex("2.17.0", "external-sandbox") }
            s.opened()
            s.send(typed)
            s.state.first { it.transcript.items.any { i -> i is ExternalItem.Agent } }
            val told = agents.single().told().single()
            assertNull(command(told), typed)
            assertTrue(told.endsWith(typed.trim()), told)
            // The chat shows what the user wrote, not Locus's note.
            assertEquals(typed.trim(), s.state.value.transcript.items.filterIsInstance<ExternalItem.User>().single().text)
        }
    }

    @Test
    fun `other messages and commands go as they are, and over SSH the review command too`() = runTest {
        for ((where, text) in listOf(phone to "Please /review my changes", phone to "/reviewer", phone to "/compact", ssh to "/review")) {
            val agents = mutableListOf<FakeAcpAgent>()
            val s = session(where, agents) { codex("2.17.0", "external-sandbox") }
            s.opened()
            s.send(text)
            s.state.first { it.transcript.items.any { i -> i is ExternalItem.Agent } }
            assertEquals(listOf(text), agents.single().told())
        }
    }

    @Test
    fun `a review command that waited goes as a message with everything it's joined with`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val queue = listOf(ExternalQueued("q1", "/", 0), ExternalQueued("q2", "review", 0), ExternalQueued("q3", "also fix the login bug", 0))
        val s = session(phone, agents, queue = queue) { codex("2.17.0", "external-sandbox") }
        s.opened()
        s.resend()
        s.state.first { it.queue.isEmpty() && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        val told = agents.single().told().single()
        assertNull(command(told))
        assertTrue(told.endsWith("/\n\nreview\n\nalso fix the login bug"), told)
    }

    @Test
    fun `a review command sent into the running turn goes as a message too`() = runTest {
        val agent = FakeAcpAgent(backgroundScope)
        agent.on["_session/steering"] = { buildJsonObject { put("outcome", "injected") } }
        val client = AcpClient(agent, backgroundScope, NoHost, files = false, terminalAuth = false, worded = codex.phoneModes!!::worded).also { it.start() }
        client.steer(ExternalSteering.STEERING, "s1", "/review-branch main", emptyList())
        assertNull(command(agent.told().single()))
    }

    @Test
    fun `the chat's folder isn't trusted on the phone, so its own Codex rules don't count, whatever its name`() {
        for (folder in listOf("app", "it's \"mine\"", "repo/a/b")) {
            val where = ExternalWhere.Phone(folder)
            val config = Json.parseToJsonElement(codex.phoneModes!!.env(where.cwd).getValue("CODEX_CONFIG")).jsonObject
            assertEquals("untrusted", config.getValue("projects").jsonObject.getValue("/workspace/$folder").jsonObject.getValue("trust_level").jsonPrimitive.content)
            // Nor any folder above it, whose settings Codex reads too.
            val above = generateSequence(where.cwd) { it.substringBeforeLast('/').ifEmpty { null } }.toSet()
            assertEquals(above, config.getValue("projects").jsonObject.filterValues { it.jsonObject.getValue("trust_level").jsonPrimitive.content == "untrusted" }.keys)
            // Codex doesn't load the AGENTS.md of a folder that isn't trusted.
            assertTrue("AGENTS.md" in config.getValue("developer_instructions").jsonPrimitive.content)
        }
    }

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
    fun `a chat whose mode Codex never answers says so instead of connecting for ever`() = runTest {
        val s = session(phone, mutableListOf(), previous = "s1") {
            codex("2.17.0", "agent")
            on["session/set_config_option"] = { null }
        }
        assertIs<ExternalPhase.Offline>(s.opened().phase)
    }

    @Test
    fun `a reopened chat's first message tells Codex to read AGENTS md, once, and a command stays a command`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(phone, agents, previous = "s1") { codex("2.17.0", "external-sandbox") }
        s.opened()
        for ((i, text) in listOf("/compact", "fix the bug", "and test it").withIndex()) {
            s.send(text)
            s.state.first { it.phase is ExternalPhase.Ready && agents.single().told().size == i + 1 }
        }
        val (compact, first, second) = agents.single().told()
        assertEquals("/compact" to "and test it", compact to second)
        assertTrue("AGENTS.md" in first && first.endsWith("\n\nfix the bug"), first)
        assertFalse(s.state.value.transcript.items.filterIsInstance<ExternalItem.User>().any { "AGENTS.md" in it.text })
    }

    @Test
    fun `Codex changing to a mode that fails by itself is brought back`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(phone, agents) { codex("2.17.0", "external-sandbox") }
        s.opened()
        agents.single().update(buildJsonObject { put("sessionUpdate", "config_option_update"); put("configOptions", modes("agent")) })
        // Moved once the agent was asked again, not only on the screen.
        testScheduler.runCurrent()
        assertEquals(listOf("external-sandbox", "external-sandbox"), agents.single().modesSet())
        assertEquals("external-sandbox", s.state.value.mode)
    }

    @Test
    fun `Full access is only ever the user's own choice, and stays while the chat is open`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(phone, agents) { codex("2.17.0", "external-sandbox") }
        s.opened()
        assertEquals(listOf("external-sandbox"), agents.single().modesSet())
        s.setOption("mode", "agent-full-access")
        assertEquals("agent-full-access", s.state.first { it.mode == "agent-full-access" }.mode)
        testScheduler.runCurrent()
        assertEquals(listOf("external-sandbox", "agent-full-access"), agents.single().modesSet())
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
        val FULL = Permissions("never", "danger-full-access")
        val HOST = Permissions("untrusted", "external-sandbox")
        val WITHOUT_HOST = listOf("read-only", "workspace-write", "agent", "agent-full-access")
        val WITH_HOST = WITHOUT_HOST + "external-sandbox"
    }
}

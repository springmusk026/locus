package dev.locus.core.data.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What real agents answer, captured on the phone on 2026-12-08 (test resources under `acp/`, session ids and
 * accounts scrubbed): their capabilities, session options, modes, models and slash commands, read as the chat uses them.
 */
class AcpSessionOptionsTest {
    private fun fixture(name: String): JsonObject =
        Json.parseToJsonElement(javaClass.getResourceAsStream("/acp/$name.json")!!.readBytes().decodeToString()).jsonObject

    private fun start(name: String): AcpSessionStart {
        val result = fixture(name)["sessionNew"]!!.jsonObject
        return AcpSessionStart.of("s", result)
    }

    private fun updates(name: String): List<AcpUpdate> = fixture(name)["updates"]!!.jsonArray.map { AcpUpdate.parse(it.jsonObject) }

    @Test
    fun `Claude offers model, effort, mode and two switches as session options`() {
        val options = start("claude").options
        assertEquals(listOf("model", "effort", "fast", "ultracode", "mode"), options.map { it.id })
        val model = options.first { it.category == AcpConfigOption.MODEL }
        assertEquals("default", model.current)
        assertEquals("Default (recommended)", model.currentName)
        assertFalse(model.legacy)
        val effort = options.first { it.category == AcpConfigOption.THOUGHT_LEVEL }
        assertEquals(listOf("default", "low", "medium", "high", "xhigh", "max"), effort.choices.map { it.value })
        val fast = options.first { it.id == "fast" }
        assertTrue(fast.boolean)
        assertFalse(fast.on)
        // The mode is an option too, so the modes field isn't a control of its own.
        assertEquals("auto", start("claude").modes?.current)
        assertNull(ExternalChatState(modes = start("claude").modes, options = options).modePicker)
    }

    @Test
    fun `Codex's options win over its legacy models list`() {
        val options = start("codex").options
        assertEquals(1, options.count { it.category == AcpConfigOption.MODEL })
        assertTrue(options.none { it.legacy })
        assertEquals("reasoning_effort", options.first { it.category == AcpConfigOption.THOUGHT_LEVEL }.id)
        // An agent's own category is kept for the + sheet.
        assertEquals("collaboration_mode", options.first { it.id == "collaboration_mode" }.category)
    }

    @Test
    fun `Kiro has only modes and the legacy models list, which becomes a model option set with session-set_model`() {
        val s = start("kiro")
        val model = s.options.single()
        assertTrue(model.legacy)
        assertEquals(AcpConfigOption.MODEL, model.category)
        assertEquals("auto", model.current)
        assertEquals(8, model.choices.size)
        // No option has the mode category: the agent's modes are their own control.
        assertEquals(listOf("kiro_default", "kiro_planner", "kiro_guide"), ExternalChatState(modes = s.modes, options = s.options).modePicker?.available?.map { it.id })
    }

    @Test
    fun `Copilot's duplicate model values are listed once, and its config_option_update parses`() {
        val model = start("copilot").options.first { it.category == AcpConfigOption.MODEL }
        assertEquals(listOf("auto"), model.choices.map { it.value })
        val update = updates("copilot").filterIsInstance<AcpUpdate.ConfigOptions>().single()
        assertEquals(listOf("mode", "model", "allow_all"), update.options.map { it.id })
    }

    @Test
    fun `slash commands keep the hint for what follows them`() {
        val commands = updates("codex").filterIsInstance<AcpUpdate.Commands>().single().commands
        assertEquals("[reconnect]", commands.first { it.name == "mcp" }.hint)
        assertNull(commands.first { it.name == "plan" }.hint)
        assertEquals("agent", AcpCommand("/agent").word)
    }

    @Test
    fun `capabilities say which agents list, resume and take pictures and embedded files`() {
        fun info(name: String) = AcpAgentInfo.parse(fixture(name)["initialize"]!!)
        with(info("claude")) { assertTrue(listSessions && resumeSession && promptImage && promptEmbedded && loadSession) }
        with(info("codex")) { assertTrue(listSessions && resumeSession && promptImage && promptEmbedded) }
        with(info("copilot")) {
            assertTrue(listSessions && promptImage && promptEmbedded)
            assertFalse(resumeSession)
        }
        with(info("kiro")) {
            assertTrue(promptImage && loadSession)
            assertFalse(listSessions || resumeSession || promptEmbedded)
        }
        with(info("agy")) { assertTrue(listSessions && resumeSession && promptImage && promptEmbedded) }
    }

    @Test
    fun `grouped select options are flattened with their group's name`() {
        val json = Json.parseToJsonElement(
            """[{"id":"model","name":"Model","type":"select","currentValue":"b","options":[
              {"group":"g1","name":"Fast","options":[{"value":"a","name":"A"}]},
              {"group":"g2","name":"Smart","options":[{"value":"b","name":"B","description":"best"}]}]},
              {"id":"bad","name":"Bad","type":"select"},
              {"id":"future","name":"Future","type":"slider","currentValue":3}]""",
        )
        val options = AcpConfigOption.parseAll(json)
        assertEquals(1, options.size)
        assertEquals(listOf(AcpConfigChoice("a", "A", null, "Fast"), AcpConfigChoice("b", "B", "best", "Smart")), options.single().choices)
    }

    @Test
    fun `usage_update gives the context meter and the cost`() {
        val u = AcpUpdate.parse(Json.parseToJsonElement("""{"sessionUpdate":"usage_update","used":53000,"size":200000,"cost":{"amount":0.045,"currency":"USD"}}""").jsonObject)
        val usage = (u as AcpUpdate.Usage).usage
        assertEquals(0.265f, usage.fraction!!, 0.001f)
        assertEquals(0.045, usage.cost)
        assertEquals("USD", usage.currency)
        assertNotNull(AcpUsage.parse(Json.parseToJsonElement("""{"used":1,"size":0}""").jsonObject))
        assertNull(AcpUsage(1, 0).fraction)
    }

    @Test
    fun `a tool call's location keeps its line, and old transcripts with bare paths still read`() {
        val call = AcpToolCallPatch.parse(Json.parseToJsonElement("""{"toolCallId":"t","locations":[{"path":"/w/a.kt","line":42},{"path":"/w/b.kt"}]}""").jsonObject)!!
        assertEquals(listOf(AcpLocation("/w/a.kt", 42), AcpLocation("/w/b.kt")), call.locations)
        val old = """{"items":[{"type":"tool","key":"c0","call":{"id":"t","title":"Read","locations":["/workspace/a.kt"]}}],"next":1}"""
        val decoded = ExternalTranscript.decode(old)
        assertEquals(listOf(AcpLocation("/workspace/a.kt")), (decoded.items.single() as ExternalItem.Tool).call.locations)
        // And what's written now reads back the same.
        val now = ExternalTranscript(listOf(ExternalItem.Tool("c0", AcpToolCall("t", "Read", locations = listOf(AcpLocation("/w/a.kt", 7))))), next = 1)
        assertEquals(now, ExternalTranscript.decode(now.encode()))
    }
}

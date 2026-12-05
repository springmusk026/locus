package dev.locus.core.agent

import dev.locus.core.agent.tools.Calculate
import dev.locus.core.model.Calculations
import dev.locus.core.model.ToolCapability
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import dev.locus.core.model.toolLabel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The calculate tool (docs/design/everyday-tools.md) as the agent sees it: its reply, its errors, how it is
 * classified, and that adding it changes nothing an existing chat sends.
 */
class CalculateToolTest {
    private val tool = Calculate { LocalDate.of(2026, 12, 5) }

    private fun args(expression: String?): JsonObject = buildJsonObject { expression?.let { put(Calculations.EXPRESSION, it) } }

    @Test
    fun `replies with the result and how it was worked out`() = runTest {
        val text = tool.execute(args("15% of 82.40")).content
        assertTrue(text.startsWith("12.36\nHow: "), text)
        val date = tool.execute(args("today + 90 days")).content
        assertTrue(date.startsWith("2027-03-05 (Friday)"), date)
    }

    @Test
    fun `a precise error, never a guess`() = runTest {
        val e = assertFailsWith<ToolException> { tool.execute(args("1 / 0")) }
        assertTrue("Division by zero" in e.message.orEmpty(), e.message)
        val missing = assertFailsWith<ToolException> { tool.execute(args(null)) }
        assertTrue(Calculations.EXPRESSION in missing.message.orEmpty(), missing.message)
        val units = assertFailsWith<ToolException> { tool.execute(args("5 kg in m")) }
        assertTrue("Can't convert" in units.message.orEmpty(), units.message)
    }

    @Test
    fun `a read, allowed by default, labelled, and found on demand only`() = runTest {
        assertEquals(ToolRisk.READ, tool.risk)
        assertEquals(ToolPolicy.ALLOW, tool.defaultPolicy)
        assertTrue(tool.isObservation(args("1+1")))
        assertEquals(ToolCapability.READ, ToolCapability.of(Calculations.TOOL))
        assertEquals("Calculated 2+2", toolLabel(Calculations.TOOL, """{"expression":"2+2"}"""))
        assertEquals("Calculate 3 km in miles", toolLabel(Calculations.TOOL, """{"expression":"3 km in miles"}""", done = false))
        assertTrue(Calculations.TOOL in ToolDiscovery.DISCOVERY_ONLY)
        assertFalse(Calculations.TOOL in ToolDiscovery.CORE_V1)
        assertFalse(Calculations.TOOL in ToolDiscovery.CORE_V2)
        assertTrue(SkillScope.isBaseline(Calculations.TOOL))
        assertTrue(Calculations.TOOL in ToolDiscovery.PROMPT_NOTE)
    }

    @Test
    fun `find_tools finds it, and the categories line an existing chat sends doesn't change`() {
        val others = listOf(
            ToolSpec("weather", "Current weather and forecast.", ObjectSchema().string("place", "City").build()),
            ToolSpec("wikipedia", "Look a topic up on Wikipedia.", ObjectSchema().string("query", "Topic").build()),
            ToolSpec("run_command", "Run a shell command in the Linux workspace.", ObjectSchema().string("command", "Command").build()),
        )
        val index = ToolIndex(others + tool.spec)
        for (query in listOf("calculate", "convert units", "arithmetic", "days between two dates", "percentage")) {
            assertEquals(Calculations.TOOL, index.search(query, 3).firstOrNull()?.name, query)
        }
        val names = others.map { it.name }
        assertEquals(ToolDiscovery.categories(names), ToolDiscovery.categories(names + Calculations.TOOL))
    }
}

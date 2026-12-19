package dev.locus.core.agent

import dev.locus.core.agent.tools.TaskDraftTool
import dev.locus.core.model.ScheduleIntervals
import dev.locus.core.model.TaskDrafts
import dev.locus.core.model.TaskProposal
import dev.locus.core.model.ToolCapability
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** task_draft: the agent proposes a scheduled task the user saves on the task sheet (docs/design/scheduled-runs.md, "From a chat"). */
class TaskDraftToolTest {
    private val tool = TaskDraftTool()

    /** The user's own chat. */
    private val chat = ToolCallContext("c1", "k1", 0, null)

    private fun args(
        name: String? = "Morning weather",
        prompt: String? = "Check the weather in Lisbon and tell me if I need an umbrella today.",
        repeat: String? = "daily",
        at: String? = "07:30",
        extra: Pair<String, String>? = null,
    ) = buildJsonObject {
        name?.let { put("name", it) }
        prompt?.let { put("prompt", it) }
        repeat?.let { put("repeat", it) }
        at?.let { put("at", it) }
        extra?.let { put(it.first, it.second) }
    }

    private suspend fun refused(a: JsonObject, ctx: ToolCallContext = chat): String =
        assertFailsWith<ToolException> { withContext(ctx) { tool.execute(a) } }.message.orEmpty()

    @Test
    fun `a valid draft says nothing was created and where the user saves it`() = runTest {
        val result = withContext(chat) { tool.execute(args()) }
        assertFalse(result.isError)
        val text = result.content
        assertTrue("Nothing was created" in text, text)
        assertTrue("Review" in text && "Dismiss" in text, text)
        assertTrue("save it themselves" in text, text)
        assertTrue("in this chat in the Locus app on their phone" in text, text)
        assertTrue("Don't say the task is scheduled" in text, text)
        assertTrue("“Morning weather” (daily at 07:30)" in text, text)
        // It holds no store: the card comes from the call in the transcript, read back the same way.
        assertEquals(
            TaskProposal("Morning weather", "Check the weather in Lisbon and tell me if I need an umbrella today.", ScheduleIntervals.DAILY.minutes, 7 * 60 + 30),
            TaskDrafts.call(args().toString()),
        )
        assertTrue(tool.javaClass.declaredConstructors.all { it.parameterCount == 0 }, "task_draft takes no store: it persists nothing")
    }

    @Test
    fun `every repeat maps to the sheet's interval, and a time only on whole days`() {
        assertEquals(ScheduleIntervals.HOURLY.minutes, tool.parse(args(repeat = "hourly", at = null)).intervalMinutes)
        assertEquals(ScheduleIntervals.SIX_HOURS.minutes, tool.parse(args(repeat = "every_6_hours", at = null)).intervalMinutes)
        assertEquals(ScheduleIntervals.WEEKLY.minutes, tool.parse(args(repeat = "weekly")).intervalMinutes)
        assertEquals(7 * 60 + 30, tool.parse(args(repeat = "weekly")).timeOfDay)
        assertNull(tool.parse(args(at = null)).timeOfDay)
        assertNull(tool.parse(args(at = "")).timeOfDay)
    }

    @Test
    fun `refused in a helper, a scheduled or read-only run, and outside a chat`() = runTest {
        val helper = ToolCallContext("c1", "k1", 1, null)
        assertTrue("helper" in refused(args(), helper))
        val scheduled = ToolCallContext("c1", "k1", 0, null, run = RunScope(readOnly = true))
        assertTrue("a task can't create tasks" in refused(args(), scheduled))
        // No chat to show the card in.
        val none = assertFailsWith<ToolException> { tool.execute(args()) }.message.orEmpty()
        assertTrue("user's own chat" in none, none)
    }

    @Test
    fun `bad arguments are refused with what to fix`() = runTest {
        assertTrue("repeat" in refused(args(repeat = "monthly")))
        assertTrue("repeat" in refused(args(repeat = null)))
        assertTrue("HH:MM" in refused(args(at = "7.30am")))
        assertTrue("HH:MM" in refused(args(at = "25:00")))
        assertTrue("only applies to daily and weekly" in refused(args(repeat = "hourly", at = "07:30")))
        assertTrue("name" in refused(args(name = null)))
        assertTrue("name" in refused(args(name = "   ")))
        assertTrue("one line" in refused(args(name = "Morning\nweather")))
        assertTrue("one line" in refused(args(name = "Morning\u0007weather")))
        assertTrue("prompt" in refused(args(prompt = null)))
        assertTrue("at most ${TaskDrafts.MAX_NAME}" in refused(args(name = "n".repeat(TaskDrafts.MAX_NAME + 1))))
        assertTrue("at most ${TaskDrafts.MAX_PROMPT}" in refused(args(prompt = "p".repeat(TaskDrafts.MAX_PROMPT + 1))))
        assertTrue("Unknown argument “start_now”" in refused(args(extra = "start_now" to "true")))
        assertTrue("must be a string" in refused(buildJsonObject { put("name", 3); put("prompt", "p"); put("repeat", "daily") }))
        // The limits themselves are fine.
        withContext(chat) { tool.execute(args(name = "n".repeat(TaskDrafts.MAX_NAME), prompt = "p".repeat(TaskDrafts.MAX_PROMPT))) }
    }

    @Test
    fun `the schema declares exactly its arguments and nothing else`() {
        val schema = tool.spec.inputSchema
        assertEquals("false", schema["additionalProperties"].toString())
        assertEquals(setOf("name", "prompt", "repeat", "at"), (schema["properties"] as JsonObject).keys)
        assertEquals("""["name","prompt","repeat"]""", schema["required"].toString())
        assertEquals("""["hourly","every_6_hours","daily","weekly"]""", ((schema["properties"] as JsonObject)["repeat"] as JsonObject)["enum"].toString())
        // The agent loop refuses an undeclared argument before the tool runs, as for every tool.
        assertTrue(validateArguments(schema, args(extra = "enabled" to "yes"))!!.contains("enabled"))
    }

    @Test
    fun `it is a read, allowed without asking, and discovery-only`() = runTest {
        assertEquals(ToolRisk.READ, tool.risk)
        assertEquals(ToolPolicy.ALLOW, tool.defaultPolicy)
        assertEquals(ToolCapability.READ, ToolCapability.of(TaskDrafts.TOOL))
        assertEquals("library", SkillScope.groupOf(TaskDrafts.TOOL))
        assertNull(ChatPolicy.temporaryDenial(TaskDrafts.TOOL, temporary = true), "a temporary chat can draft one too")
        assertNull(Taint.reason(tool, args(), setOf("web_read"), emptySet()), "drafting creates nothing, so taint doesn't ask; the user reads the prompt on the sheet")
        assertTrue(TaskDrafts.TOOL in ToolDiscovery.DISCOVERY_ONLY)
        assertFalse(TaskDrafts.TOOL in ToolDiscovery.CORE_V1)
        assertFalse(TaskDrafts.TOOL in ToolDiscovery.CORE_V2)
        assertFalse(TaskDrafts.TOOL in ToolDiscovery.PROMPT_NOTE, "the frozen prompt note is unchanged")
        assertEquals("Draft task “Morning weather” for your review", tool.describe(args()))
    }

    @Test
    fun `find_tools' description is unchanged by it, and search finds it`() {
        // find_tools' description is part of every discovery chat's cached prefix.
        val before = listOf("connector_create", "github_issues", "device_alarm", "weather", "notify_me")
        assertEquals(ToolDiscovery.categories(before), ToolDiscovery.categories(before + TaskDrafts.TOOL))
        assertEquals(ToolDiscovery.categories(emptyList()), ToolDiscovery.categories(listOf(TaskDrafts.TOOL)))
        val others = listOf(
            ToolSpec("notify_me", "Send the user a push notification through their ntfy topic.", JsonObject(emptyMap())),
            ToolSpec("remind_me", "Set a reminder on the phone that alerts the user at a time, once or repeating.", JsonObject(emptyMap())),
            ToolSpec("weather", "Current weather and the forecast for a place.", JsonObject(emptyMap())),
            ToolSpec("skill_create", "Draft a new skill for the user to review.", JsonObject(emptyMap())),
        )
        val index = ToolIndex(listOf(tool.spec) + others)
        for (query in listOf("schedule this daily", "remind me every morning with a summary", "recurring task", "repeat this every day")) {
            assertTrue(index.search(query, 3).any { it.name == TaskDrafts.TOOL }, query)
        }
        assertEquals(TaskDrafts.TOOL, index.search("schedule this daily", 3).first().name)
    }
}

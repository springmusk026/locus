package dev.locus.core.data.agent

import android.app.Application
import android.os.Looper
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolResult
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.data.script.SandboxScriptEngine
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import dev.locus.core.testing.TestGraph
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every argument of every tool the app has stands on its approval, or the card reports it as not shown ([ArgumentsSeen]): a new
 * argument that a tool's own list forgets fails here.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class EveryArgumentShownTest {

    private fun allTools(g: TestGraph): List<Tool> = ToolCatalog.allTools(
        g.workspace, g.httpClient, g.browser, g.linux, g.home, g.secretResolver, g.mcp, g.ssh, g.settingsRepository, RuntimeEnvironment.getApplication(),
        SandboxScriptEngine(g.context), g.conversations, g.questions.desk, g.fileReads, g.changes, subagents = { g.subagents.engine },
    )

    /** [work] off the main thread, which stays free for what a tool asks of it (the browser's page). */
    private fun <T> offMain(work: suspend (app: CoroutineScope) -> T): T {
        // The app's own jobs never end; only [work] is waited for.
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val done = CoroutineScope(Dispatchers.Default).async { work(app) }
        try {
            while (!done.isCompleted) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
                Thread.yield()
            }
            return runBlocking { done.await() }
        } finally {
            app.cancel()
        }
    }

    /** The arguments of each of the app's tools that [unseen] finds. */
    private fun unseenIn(unseen: suspend (Tool, Map<String, Pair<String, String>>) -> List<String>) {
        val found = sortedMapOf<String, List<String>>()
        val failed = sortedMapOf<String, String>()
        val tools = offMain { app ->
            val tools = allTools(TestGraph(app))
            for (tool in tools) {
                runCatching { withTimeout(TOOL_MS) { unseen(tool, FORMS[tool.spec.name] ?: REF) } }.onSuccess { if (it.isNotEmpty()) found[tool.spec.name] = it }.onFailure { failed[tool.spec.name] = it.toString() }
            }
            tools.size
        }
        assertTrue(tools > 90)
        // These act on an open page: SignInCodeTest has one, and asks the same of them.
        assertEquals(emptySet(), failed.keys - PAGE_TOOLS, "tools whose card couldn't be worked out: $failed")
        assertEquals("", found.entries.joinToString("\n"), "arguments no one sees")
    }

    @Test
    fun `an argument a tool adds stands on its card`() = unseenIn(ArgumentsSeen::unseen)

    @Test
    fun `an argument given with nothing in it stands on its card`() = unseenIn(ArgumentsSeen::unseenEmpty)

    @Test
    fun `an argument that neither stands on the card nor is reported is found`() = runTest {
        val forgets = object : Tool {
            override val risk = ToolRisk.WRITE
            override val spec = ToolSpec(
                "t", "T.",
                buildJsonObject { putJsonObject("properties") { for (name in listOf("a", "forgotten", "token")) putJsonObject(name) { put("type", "string") } } },
            )
            override fun describe(args: JsonObject) = "Do it"
            override suspend fun preview(args: JsonObject) = ApprovalPreview(emptyList(), says = setOf("forgotten"))
            override suspend fun execute(args: JsonObject) = ToolResult("ok")
        }
        assertEquals(listOf("forgotten"), ArgumentsSeen.unseen(forgets))
        // The tool says nothing of it, so an empty one has a row all the same.
        assertEquals(emptyList(), ArgumentsSeen.unseenEmpty(forgets))
    }

    internal companion object {
        val PAGE_TOOLS = setOf("browser_click", "browser_fill_form", "browser_press_key", "browser_select", "browser_type")
        /** What a tool shortens or refuses itself: its card shows what it would send or save, so only a value it takes can change that. */
        private val FORMS = mapOf(
            "device_alarm" to mapOf("days" to ("mon" to "tue"), "label" to ("Tea" to "Coffee")),
            "device_timer" to mapOf("label" to ("Tea" to "Coffee")),
            "email_send" to mapOf("to" to ("ana@example.com" to "bo@example.com"), "cc" to ("cy@example.com" to "di@example.com"), "subject" to ("Keys" to "Code")),
            "memory_save" to mapOf("summary" to ("Likes tea" to "Likes coffee")),
        )
        private val REF = mapOf("ref" to ("e1" to "e2"))
        private const val TOOL_MS = 3_000L
    }
}

package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ScheduledStepLimit
import dev.locus.core.model.TaskOutcome
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** A scheduled run stops at the step the user picked in Settings → Agent (#901); a chat the user watches has no such limit. */
class ScheduledStepLimitTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val chat: String, val steps: AtomicInteger)

    /** A model that searches memory at each step until step [until], where it answers. */
    private suspend fun TestScope.fixture(s: AppSettings, until: Int = Int.MAX_VALUE): Fixture {
        val g = TestGraph(backgroundScope, s, dispatcher = StandardTestDispatcher(testScheduler))
        val steps = AtomicInteger()
        g.http = { request ->
            if (request.url.host == "llm.test") {
                val n = steps.incrementAndGet()
                val body = if (n >= until) ScriptedProvider.text("Done.") else ScriptedProvider.toolCall("c$n", "memory_search", """{"query":"word$n"}""")
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val chat = g.conversations.create(s.defaultProviderId).id
        g.runner
        runCurrent()
        return Fixture(g, chat, steps)
    }

    @Test
    fun `a scheduled run stops at the chosen step`() = runTest {
        for (limit in listOf(20, 60)) {
            val f = fixture(settings.copy(scheduledMaxSteps = limit))
            val run = f.graph.runner.runInBackground(f.chat, "go")
            assertEquals(TaskOutcome.STEP_LIMIT, run.outcome)
            assertEquals("after $limit steps", run.detail)
            assertEquals(limit, f.steps.get())
        }
    }

    @Test
    fun `without a choice it stops after 40, and an odd value is held to the choices`() = runTest {
        for ((saved, limit) in listOf(null to 40, 1_000_000 to 100, -5 to 20)) {
            val f = fixture(if (saved == null) settings else settings.copy(scheduledMaxSteps = saved))
            assertEquals(TaskOutcome.STEP_LIMIT, f.graph.runner.runInBackground(f.chat, "go").outcome)
            assertEquals(limit, f.steps.get())
        }
    }

    @Test
    fun `a chat the user watches goes past the limit`() = runTest {
        val f = fixture(settings.copy(scheduledMaxSteps = 20), until = 25)
        val id = assertNotNull(f.graph.runner.sendFromApp(f.chat, "go", "[note]"))
        assertEquals(TaskOutcome.DONE, assertNotNull(f.graph.runner.awaitRun(id)).outcome)
        assertEquals(25, f.steps.get())
    }

    @Test
    fun `the setting is saved as one of the choices`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.settingsRepository.setScheduledMaxSteps(100)
        assertEquals(100, g.settingsRepository.current().scheduledMaxSteps)
        g.settingsRepository.setScheduledMaxSteps(58)
        assertEquals(60, g.settingsRepository.current().scheduledMaxSteps)
        assertEquals(20, ScheduledStepLimit.normalized(Int.MIN_VALUE))
    }
}

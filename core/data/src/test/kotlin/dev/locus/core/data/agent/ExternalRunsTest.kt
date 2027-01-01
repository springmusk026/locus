package dev.locus.core.data.agent

import dev.locus.core.testing.TestContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/** Coding-agent turns counted for the foreground service (#534): a count per chat, so an old turn's end can't clear a new turn. */
class ExternalRunsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `a turn's end that lands after the next turn began leaves the chat busy`() {
        val runs = ExternalRuns(TestContext(tmp.root))
        runs.busy("chat", true)
        // The queue sends straight on: the next turn starts before the first one's end is counted.
        runs.busy("chat", true)
        runs.busy("chat", false)
        assertEquals(setOf("chat"), runs.active.value)
        runs.busy("chat", false)
        assertEquals(emptySet(), runs.active.value)
    }

    @Test
    fun `an end too many never goes below none, and clear forgets the chat`() {
        val runs = ExternalRuns(TestContext(tmp.root))
        runs.busy("chat", false)
        runs.busy("chat", true)
        assertEquals(setOf("chat"), runs.active.value)
        runs.busy("install:kiro", true)
        runs.busy("install:kiro", true)
        runs.clear("install:kiro")
        assertEquals(setOf("chat"), runs.active.value)
    }

    @Test
    fun `a chat that only waits for the user is active but doesn't work`() {
        val runs = ExternalRuns(TestContext(tmp.root))
        runs.busy("a", true)
        runs.waiting(setOf("a"))
        assertEquals(setOf("a"), runs.active.value)
        assertEquals(emptySet(), runs.working.value)
        runs.busy("b", true)
        assertEquals(setOf("b"), runs.working.value)
        runs.waiting(emptySet())
        assertEquals(setOf("a", "b"), runs.working.value)
        runs.busy("a", false)
        assertEquals(setOf("b"), runs.working.value)
    }
}

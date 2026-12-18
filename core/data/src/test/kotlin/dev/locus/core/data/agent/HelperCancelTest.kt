package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * A helper request ([HelperModel.complete]) that runs out of its own time is null, but one whose caller is cancelled (a
 * side question closed, Memory Tidy stopped) stops the caller too, rather than looking like a failed request (#567).
 */
class HelperCancelTest {
    private val settings = AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id)

    @Test
    fun `a cancelled caller is cancelled, not handed a null answer`() = runTest {
        // On the test's own scheduler, so the helper's time limit can't pass while the test waits for the request.
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val asked = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host == "llm.test") {
                asked.complete(Unit)
                awaitCancellation()
            }
            respond("", HttpStatusCode.NotFound)
        }
        var carriedOn = false
        val caller = launch {
            g.helper.complete(ScriptedProvider.config, "Name this chat", timeoutMs = 60_000)
            carriedOn = true
        }
        asked.await()
        caller.cancelAndJoin()
        assertFalse(carriedOn, "the caller went on as if the helper had failed")
    }

    @Test
    fun `the helper's own time limit is still a null answer`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.http = { request ->
            if (request.url.host == "llm.test") awaitCancellation()
            respond("", HttpStatusCode.NotFound)
        }
        assertNull(g.helper.complete(ScriptedProvider.config, "Name this chat", timeoutMs = 1_000))
    }
}

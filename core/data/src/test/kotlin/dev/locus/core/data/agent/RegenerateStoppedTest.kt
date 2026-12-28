package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestDisk
import dev.locus.core.testing.TestProcess
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Regenerate, stopped before the new reply came: over the real database, which refuses reads from a cancelled job. */
class RegenerateStoppedTest {
    @Test
    fun `the old reply shows again`() = runTest {
        val root = Files.createTempDirectory("locus-regenerate").toFile()
        val settings = AppSettings(
            providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
            autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        )
        TestProcess(TestDisk(root, settings), testScheduler).use { process ->
            val graph = process.graph
            var requests = 0
            graph.http = {
                val sse = headersOf(HttpHeaders.ContentType, "text/event-stream")
                if (++requests == 1) respond(ScriptedProvider.text("The first reply"), HttpStatusCode.OK, sse) else respond(ByteChannel(), HttpStatusCode.OK, sse)
            }
            val chat = withContext(process.scope.coroutineContext) { graph.conversations.create(ScriptedProvider.config.id).id }
            graph.runner.send(chat, "Why?")
            delay(1_000)
            val before = graph.conversations.history(chat).map { it.text }
            assertEquals("The first reply", before.last())

            assertTrue(graph.runner.regenerate(chat, graph.conversations.history(chat).first().id))
            delay(1_000)
            assertEquals(2, requests)
            graph.runner.cancel(chat)
            delay(1_000)
            assertEquals(before, graph.conversations.history(chat).map { it.text })
        }
        root.deleteRecursively()
    }
}

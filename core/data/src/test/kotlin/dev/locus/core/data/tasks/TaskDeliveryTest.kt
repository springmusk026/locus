package dev.locus.core.data.tasks

import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.agent.integrations.ReachMe
import dev.locus.core.data.outbox.DeliveryState
import dev.locus.core.data.outbox.RetryResult
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [TaskRepository.deliver], the run's way to the reach-me channels through the outbox: the task is found from the run
 * chat, a failed channel is queued under it, Tasks sees it, Retry sends it, and deleting the task drops it.
 */
class TaskDeliveryTest {
    private suspend fun TestGraph.withNtfy() =
        secrets.put(SecretStore.connectorSecret(Integrations.ntfy.secret), "https://ntfy.example/results_4f9a")

    @Test
    fun `a run's result that ntfy refused is queued under its task, retried, and goes with the task`() = runTest {
        val g = TestGraph(backgroundScope)
        g.withNtfy()
        val id = g.tasks.create("Weather", "Will it rain?", 60)
        g.tasks.recordRun(id, "chat-1", "Rain after 3 pm.", TaskRunOutcome.DONE)
        g.http = { respond("", HttpStatusCode.BadGateway) }

        g.tasks.deliver("chat-1", "Weather", "Rain after 3 pm.")
        assertEquals(1, g.requests.count { it.url.host == "ntfy.example" })
        val row = g.database.outboxRows.single()
        assertEquals(id, row.taskId)
        assertEquals(ReachMe.NTFY, row.channel)
        assertEquals(DeliveryState.QUEUED, g.tasks.deliveries().first().getValue(id).state)

        g.http = { respond("", HttpStatusCode.OK) }
        assertEquals(RetryResult.Delivered, g.tasks.retryDelivery(id))
        assertEquals(DeliveryState.DELIVERED, g.tasks.deliveries().first().getValue(id).state)

        g.tasks.delete(id)
        assertEquals(emptyList(), g.database.outboxRows)
        assertNull(g.tasks.deliveries().first()[id])
    }

    @Test
    fun `a result every channel took leaves nothing behind`() = runTest {
        val g = TestGraph(backgroundScope)
        g.withNtfy()
        val id = g.tasks.create("Weather", "Will it rain?", 60)
        g.tasks.recordRun(id, "chat-1", "Rain after 3 pm.", TaskRunOutcome.DONE)
        g.http = { respond("", HttpStatusCode.OK) }
        g.tasks.deliver("chat-1", "Weather", "Rain after 3 pm.")
        assertEquals(1, g.requests.count { it.url.host == "ntfy.example" })
        assertEquals(emptyList(), g.database.outboxRows)
        assertEquals(emptyMap(), g.tasks.deliveries().first())
    }
}

package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The agent chat's screen state is worked out away from the thread that shows it (docs/design/unified-agent-chats.md). */
class ExternalScreenFlowsTest {
    @Test
    fun `the screen's parts come from one derivation of the chat's state`() {
        val source = MutableStateFlow(ExternalChatState())
        var subscriptions = 0
        ExternalScreenFlows(source.onStart { subscriptions++ }, CoroutineScope(Dispatchers.Unconfined), work = Dispatchers.Unconfined)
        // One per part before (4): each part changed on its own, so the reply and its row could disagree for a frame.
        assertEquals(1, subscriptions)
    }

    @Test
    fun `no reply row is blanked for streaming while the streamed text is empty, through a whole turn`() {
        val user = ExternalItem.User("u0", "Port it", 0)
        val source = MutableStateFlow(ExternalChatState(phase = ExternalPhase.Working(0), transcript = ExternalTranscript(items = listOf(user), next = 1)))
        val flows = ExternalScreenFlows(source, CoroutineScope(Dispatchers.Unconfined), work = Dispatchers.Unconfined)
        // Every (screen, streamed) pair the screen could draw: taken whenever either part changes.
        val pairs = mutableListOf<Pair<ExternalChatState, String>>()
        val watch = CoroutineScope(Dispatchers.Unconfined)
        watch.launch { flows.screen.collect { pairs += it to flows.streamed.value } }
        watch.launch { flows.streamed.collect { pairs += flows.screen.value to it } }
        fun working(text: String) = ExternalChatState(phase = ExternalPhase.Working(0), transcript = ExternalTranscript(items = listOf(user, ExternalItem.Agent("a1", text)), next = 2))
        listOf("Por", "Porting", "Porting the routes.").forEach { source.value = working(it) }
        // The turn ends: the reply moves from the live part into its row.
        source.value = working("Porting the routes.").copy(phase = ExternalPhase.Ready)
        watch.cancel()
        val blank = pairs.filter { (screen, streamed) -> (screen.transcript.items.last() as? ExternalItem.Agent)?.text == "" && streamed.isEmpty() }
        assertEquals(emptyList(), blank.map { it.second }, "pairs with the reply drawn nowhere: ${blank.size} of ${pairs.size}")
        assertEquals("Porting the routes.", (flows.screen.value.transcript.items.last() as ExternalItem.Agent).text)
        assertEquals("", flows.streamed.value)
    }

    @Test
    fun `the screen's parts are derived off the collecting thread`() = runBlocking {
        // Stands in for the main thread: the view model's scope runs here.
        val executor = Executors.newSingleThreadExecutor { Thread(it, "screen-main") }
        val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            val items = listOf(ExternalItem.User("u0", "Port it", 0), ExternalItem.Agent("a1", "Port"))
            val source = MutableStateFlow(ExternalChatState(phase = ExternalPhase.Working(0), transcript = ExternalTranscript(items = items, next = 2)))
            // Where each part reads the chat's state: upstream of the derivation, so it runs wherever that runs.
            val threads = Collections.synchronizedSet(HashSet<String>())
            val flows = ExternalScreenFlows(source.onEach { threads += Thread.currentThread().name }, scope)
            withTimeout(10_000) {
                flows.streamed.first { it == "Port" }
                source.value = source.value.copy(transcript = source.value.transcript.copy(items = items.dropLast(1) + ExternalItem.Agent("a1", "Porting")))
                flows.streamed.first { it == "Porting" }
                flows.screen.first { it.transcript.items.size == 2 }
            }
            println("derived on: $threads")
            assertTrue(threads.isNotEmpty())
            assertEquals(emptySet(), threads.filter { it.startsWith("screen-main") }.toSet(), "derived on the screen's thread")
        } finally {
            scope.cancel()
            executor.shutdown()
        }
    }
}

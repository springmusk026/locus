package dev.locus.core.data.widget

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.Waiting
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.ToolRisk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals

/** The Needs you widget's states over time: loading, shown, failed and back, and no repeats (docs/design/needs-you.md). */
@OptIn(ExperimentalCoroutinesApi::class)
class NeedsYouWidgetStatesTest {
    private fun approval(chat: String, since: Long) = Waiting.Approval(
        ApprovalRequest(chat, "call-$chat", "email_send", ToolRisk.NETWORK, "Send email", "{}"),
        "Trip to Lisbon",
        redacted = false,
        since = since,
    )

    private val vault: suspend () -> Collection<String> = { emptyList() }

    @Test
    fun `loading until the lock's settings are read, then each visible change once`() = runTest {
        val feed = MutableStateFlow(NeedsYouFeed(listOf(approval("a", since = 1))))
        val lock = MutableStateFlow<AppLockSettings?>(null)
        val seen = mutableListOf<NeedsYouWidgetModel>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { needsYouWidgetStates(feed, lock, vault).collect { seen += it } }
        runCurrent()
        assertEquals(listOf<NeedsYouWidgetModel>(NeedsYouWidgetModel.Loading), seen)

        lock.value = AppLockSettings()
        runCurrent()
        val one = NeedsYouWidgetModel.Shown(1, listOf(NeedsYouWidgetItem(NeedsYouKind.APPROVAL, "Trip to Lisbon", false, "a")))
        assertEquals(listOf(NeedsYouWidgetModel.Loading, one), seen)

        // The feed changed in a way the widget doesn't show (when the item was first seen): no new state.
        feed.value = NeedsYouFeed(listOf(approval("a", since = 2)))
        runCurrent()
        assertEquals(2, seen.size)

        // Lock Locus turned on: only the count.
        lock.value = AppLockSettings(enabled = true)
        runCurrent()
        assertEquals(NeedsYouWidgetModel.Shown(1, hidden = true), seen.last())

        // Answered: nothing needs you.
        feed.value = NeedsYouFeed()
        runCurrent()
        assertEquals(NeedsYouWidgetModel.Shown(0, hidden = true), seen.last())
        assertEquals(4, seen.size)
    }

    @Test
    fun `a failed read says so, then the feed is read again`() = runTest {
        var reads = 0
        val feed = flow {
            if (reads++ == 0) throw IOException("database closed")
            emit(NeedsYouFeed(listOf(approval("a", since = 1))))
        }
        val states = needsYouWidgetStates(feed, flowOf(AppLockSettings()), vault, retryMs = 1_000).take(3).toList()
        assertEquals(NeedsYouWidgetModel.Loading, states[0])
        assertEquals(NeedsYouWidgetModel.Failed, states[1])
        assertEquals(1, (states[2] as NeedsYouWidgetModel.Shown).count)
        assertEquals(2, reads)
    }

    @Test
    fun `the failed state stays until the retry`() = runTest {
        val seen = mutableListOf<NeedsYouWidgetModel>()
        val feed = flow<NeedsYouFeed> { throw IOException("database closed") }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { needsYouWidgetStates(feed, flowOf(AppLockSettings()), vault, retryMs = 1_000).collect { seen += it } }
        runCurrent()
        assertEquals(listOf(NeedsYouWidgetModel.Loading, NeedsYouWidgetModel.Failed), seen)
        // Failing again doesn't flicker: the same state isn't sent twice.
        advanceTimeBy(5_000)
        assertEquals(listOf(NeedsYouWidgetModel.Loading, NeedsYouWidgetModel.Failed), seen)
    }

    @Test
    fun `the vault is read only when a title could show, and an unreadable vault hides titles`() = runTest {
        var vaultReads = 0
        val failing: suspend () -> Collection<String> = { vaultReads++; throw IOException("keystore") }
        val one = NeedsYouFeed(listOf(approval("a", since = 1)))

        val locked = needsYouWidgetStates(flowOf(one), flowOf(AppLockSettings(enabled = true)), failing).take(2).toList()
        assertEquals(NeedsYouWidgetModel.Shown(1, hidden = true), locked[1])
        val empty = needsYouWidgetStates(flowOf(NeedsYouFeed()), flowOf(AppLockSettings()), failing).take(2).toList()
        assertEquals(NeedsYouWidgetModel.Shown(0), empty[1])
        assertEquals(0, vaultReads)

        val untitled = needsYouWidgetStates(flowOf(one), flowOf(AppLockSettings()), failing).take(2).toList()
        assertEquals(NeedsYouWidgetModel.Shown(1, listOf(NeedsYouWidgetItem(NeedsYouKind.APPROVAL, null, false, "a"))), untitled[1])
        assertEquals(1, vaultReads)
    }

    @Test
    fun `the vault's values are scrubbed from titles`() = runTest {
        val feed = NeedsYouFeed(listOf(approval("a", since = 1).copy(chatTitle = "Use key Zq9-very-private-value now")))
        val states = needsYouWidgetStates(flowOf(feed), flowOf(AppLockSettings()), { listOf("Zq9-very-private-value") }).take(2).toList()
        val title = (states[1] as NeedsYouWidgetModel.Shown).items.single().title!!
        assertEquals(false, "Zq9-very-private-value" in title, title)
    }
}

package dev.locus.feature.chat

import dev.locus.core.data.attention.ChatNotices
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.needsyou.NeedsYou
import dev.locus.core.data.needsyou.NeedsYouNotifier
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

private fun TestGraph.needsYou(lock: AppLock, notifier: NeedsYouNotifier? = null) =
    NeedsYou.forTest(runner, proposals, tasks, conversations, receipts, lock, clock = { proposalClock }, notifier = notifier)

/** Locking a chat (docs/design/app-lock.md). */
class ChatLockViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test
    fun `locking a chat takes down what its last run said, once it is locked`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(), dispatcher = StandardTestDispatcher(testScheduler))
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val cleared = mutableListOf<Pair<String, Boolean>>()
        val notices = object : ChatNotices {
            override fun clear(chatIds: Collection<String>) = error("only the finished notice goes")
            override fun clearFinished(chatId: String) {
                cleared += chatId to (chatId in runBlocking { g.settingsRepository.current() }.appLock.lockedChats)
            }
        }
        val host = ViewModelHost()
        val vm = host.add(ChatLockViewModel(lock, g.conversations, notices, g.tasks, g.needsYou(lock)))
        vm.setLocked("c1", true)
        advanceUntilIdle()
        assertEquals(listOf("c1" to true), cleared)
        vm.setLocked("c1", false)
        advanceUntilIdle()
        assertEquals(1, cleared.size)
        host.clear()
    }

    @Test
    fun `locking a task's run chat takes that task's result notice down, and leaves the result unread`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(), dispatcher = StandardTestDispatcher(testScheduler))
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val weather = g.tasks.create("Weather", "Will it rain?", 60)
        val inbox = g.tasks.create("Inbox", "Anything urgent?", 60)
        g.tasks.recordRun(weather, "c1", "No rain.")
        g.tasks.recordRun(inbox, "c2", "Two new mails.")
        val host = ViewModelHost()
        val vm = host.add(ChatLockViewModel(lock, g.conversations, {}, g.tasks, g.needsYou(lock)))

        vm.setLocked("c1", false)
        advanceUntilIdle()
        assertEquals(emptyList(), g.taskWork.resultsSeen.toList())
        vm.setLocked("c1", true)
        advanceUntilIdle()
        assertEquals(listOf(weather), g.taskWork.resultsSeen.toList())
        assertTrue(g.tasks.tasks.first().all { it.resultUnread })
        host.clear()
    }
}

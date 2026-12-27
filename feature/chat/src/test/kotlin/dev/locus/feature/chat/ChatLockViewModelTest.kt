package dev.locus.feature.chat

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import dev.locus.core.agent.ProposalDraft
import dev.locus.core.data.attention.ChatNotices
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.needsyou.NeedsYouNotifier
import dev.locus.core.data.needsyou.ProposalOrigin
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals

/** Locking a chat (docs/design/app-lock.md). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class ChatLockViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val context: Application = RuntimeEnvironment.getApplication()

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
        val vm = host.add(ChatLockViewModel(lock, g.conversations, notices, g.tasks, NeedsYouNotifier(context, g.proposals, lock)))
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
        val vm = host.add(ChatLockViewModel(lock, g.conversations, {}, g.tasks, NeedsYouNotifier(context, g.proposals, lock)))

        vm.setLocked("c1", false)
        advanceUntilIdle()
        assertEquals(emptyList(), g.taskWork.resultsSeen.toList())
        vm.setLocked("c1", true)
        advanceUntilIdle()
        assertEquals(listOf(weather), g.taskWork.resultsSeen.toList())
        assertTrue(g.tasks.tasks.first().all { it.resultUnread })
        host.clear()
    }

    @Test
    fun `locking or unlocking a chat brings Needs you's notification up to date`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(), dispatcher = StandardTestDispatcher(testScheduler))
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val notifier = NeedsYouNotifier(context, g.proposals, lock)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.proposals.record(ProposalOrigin("t", "Morning plan"), ProposalDraft(chat, "call-1", "write_file", "{}", "Write plan.md", null, emptySet(), emptySet(), null))
        val host = ViewModelHost()
        val vm = host.add(ChatLockViewModel(lock, g.conversations, {}, g.tasks, notifier))
        val manager = context.getSystemService(NotificationManager::class.java)
        fun described() = manager.activeNotifications.single().notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().contains("plan.md")

        vm.setLocked(chat, false)
        advanceUntilIdle()
        assertEquals(0, manager.activeNotifications.size, "nothing was shown, so nothing is posted")
        notifier.refresh(newSince = 0)
        assertTrue(described())
        vm.setLocked(chat, true)
        advanceUntilIdle()
        assertEquals(false, described())
        vm.setLocked(chat, false)
        advanceUntilIdle()
        assertTrue(described())
        host.clear()
    }
}

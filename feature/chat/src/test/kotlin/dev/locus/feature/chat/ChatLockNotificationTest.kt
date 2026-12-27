package dev.locus.feature.chat

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import dev.locus.core.agent.ProposalDraft
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.needsyou.NeedsYou
import dev.locus.core.data.needsyou.NeedsYouNotifier
import dev.locus.core.data.needsyou.ProposalOrigin
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Needs you's notification follows a chat's lock while it is up (docs/design/app-lock.md). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class ChatLockNotificationTest {
    @get:Rule val main = MainDispatcherRule()
    private val context: Application = RuntimeEnvironment.getApplication()

    private fun described() = context.getSystemService(NotificationManager::class.java).activeNotifications.single()
        .notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().contains("notes/plan.md")

    @Test
    fun `the summary that is up stops describing a chat once it is locked`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(), dispatcher = StandardTestDispatcher(testScheduler))
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val notifier = NeedsYouNotifier(context, g.proposals, lock)
        val needsYou = NeedsYou.forTest(g.runner, g.proposals, g.tasks, g.conversations, g.receipts, lock, clock = { g.proposalClock }, notifier = notifier)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.proposals.record(
            ProposalOrigin("t", "Morning plan"),
            ProposalDraft(chat, "call-1", "write_file", "{}", "Write notes/plan.md", null, emptySet(), emptySet(), null),
        )
        notifier.refresh(newSince = 0)
        assertTrue(described())
        val host = ViewModelHost()
        val vm = host.add(ChatLockViewModel(lock, g.conversations, {}, g.tasks, needsYou))

        vm.setLocked(chat, true)
        advanceUntilIdle()
        assertFalse(described())
        vm.setLocked(chat, false)
        advanceUntilIdle()
        assertTrue(described())
        host.clear()
    }
}

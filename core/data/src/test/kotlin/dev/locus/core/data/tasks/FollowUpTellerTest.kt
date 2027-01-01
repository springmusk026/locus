package dev.locus.core.data.tasks

import android.app.Application
import android.app.Notification
import dev.locus.core.data.attention.ChatPresence
import dev.locus.core.data.needsyou.NeedsYouNotifier
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.ScriptedProvider
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The notification of a follow-up's result (docs/design/scheduled-runs.md, "Follow-ups"). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class FollowUpTellerTest {
    private val context = RuntimeEnvironment.getApplication()

    private inner class Fixture(test: TestScope) {
        val f = TaskWorkerFixture(test, context)
        private val needsYou = NeedsYouNotifier(context, f.graph.proposals, f.lock)
        private val teller = FollowUpTeller(context, f.lock, needsYou, f.tasks, f.graph.runner, f.graph.conversations, f.graph.settingsRepository)

        suspend fun chat() = f.graph.conversations.create(ScriptedProvider.config.id).id.also { f.graph.conversations.rename(it, TITLE) }
        suspend fun tell(chat: String) = teller.tell("f-1", FollowUpResult(chat, TaskRunOutcome.DONE, "It arrived.", proposed = false))
        fun titles() = f.results().map { it.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }
    }

    /** What [androidx.core.app.NotificationCompat.Builder.setSilent] leaves: only a group's summary would alert, and there is none. */
    private val Notification.silent get() = groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY

    @Test
    fun `a muted chat's comes without a sound`() = runTest {
        val t = Fixture(this)
        val chat = t.chat()
        t.tell(chat)
        assertTrue(TITLE in t.titles().single())
        assertFalse(t.f.results().single().silent)
        t.f.graph.settingsRepository.setChatMuted(chat, true)
        t.tell(chat)
        assertTrue(t.f.results().single().silent)
    }

    @Test
    fun `a locked chat isn't named, and a deleted one isn't told about at all`() = runTest {
        val t = Fixture(this)
        val chat = t.chat()
        t.f.lock.loaded()
        t.f.lock.setChatLocked(chat, true)
        t.tell(chat)
        assertFalse(TITLE in t.titles().single())

        // Deleting drops the lock with the chat.
        AndroidTaskResultNotices(context).clearChat(chat)
        t.f.graph.conversations.delete(chat)
        t.f.lock.setChatLocked(chat, false)
        t.tell(chat)
        assertEquals(emptyList(), t.titles())
    }

    @Test
    fun `opening the chat takes it down, and none comes while the chat is on screen`() = runTest {
        val t = Fixture(this)
        val (chat, other) = t.chat() to t.chat()
        t.tell(chat)
        try {
            ChatPresence.shown(context, other)
            assertEquals(1, t.titles().size, "another chat leaves it")
            ChatPresence.shown(context, chat)
            assertEquals(emptyList(), t.titles())
            t.tell(chat)
            assertEquals(emptyList(), t.titles())
        } finally {
            listOf(chat, other).forEach(ChatPresence::hidden)
        }
    }

    private companion object {
        const val TITLE = "Parcel from Lisbon"
    }
}

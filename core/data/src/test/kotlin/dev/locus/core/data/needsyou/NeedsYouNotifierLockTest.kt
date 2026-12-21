package dev.locus.core.data.needsyou

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import dev.locus.core.agent.ProposalDraft
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.ConscryptMode
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Needs you's summary never describes a locked chat's proposal, also one locked a moment before it is posted. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class NeedsYouNotifierLockTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Test
    fun `a chat locked just before the summary is posted isn't described in it`() = runTest {
        val g = TestGraph(backgroundScope)
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val draft = ProposalDraft(chat, "call-1", "write_file", "{}", "Write secret-plan.md", null, emptySet(), emptySet(), null)
        g.proposals.record(ProposalOrigin("t", "Morning plan"), draft)
        // The lock's status has loaded, and the chat is locked with no yield before the refresh: the status is a step behind.
        lock.loaded()
        lock.setChatLocked(chat, true)

        NeedsYouNotifier(context, g.proposals, lock).refresh(newSince = 0)

        val posted = Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.single()
        val texts = listOfNotNull(
            posted.extras.getCharSequence(Notification.EXTRA_TEXT),
            posted.extras.getCharSequence(Notification.EXTRA_BIG_TEXT),
        ).map { it.toString() }
        assertEquals(2, texts.size)
        assertFalse(texts.any { "secret-plan.md" in it }, texts.toString())
    }
}

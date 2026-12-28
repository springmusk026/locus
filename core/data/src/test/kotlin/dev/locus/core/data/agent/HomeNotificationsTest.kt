package dev.locus.core.data.agent

import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import dev.locus.core.agent.ProposalDraft
import dev.locus.core.data.attention.AttentionActions
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.needsyou.NeedsYouNotifier
import dev.locus.core.data.needsyou.ProposalOrigin
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A notification without a chat opens home, and says so: its intent is otherwise the app icon's (docs/design/app-start.md). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class HomeNotificationsTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Before
    fun launcherEntry() {
        val main = ComponentName(context, "dev.locus.MainActivity")
        shadowOf(context.packageManager).run {
            addActivityIfNotPresent(main)
            addIntentFilterForActivity(main, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
        }
    }

    private fun intentOf(pending: PendingIntent?): Intent = shadowOf(requireNotNull(pending)).savedIntent

    @Test
    fun `the Needs you summary opens home`() = runTest {
        val g = TestGraph(backgroundScope)
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.proposals.record(ProposalOrigin("t", "Plan"), ProposalDraft(chat, "call-1", "write_file", "{}", "Write a.md", null, emptySet(), emptySet(), null))
        NeedsYouNotifier(context, g.proposals, lock).refresh(newSince = 0)
        val posted = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.single()
        assertTrue(OpenChatLink.opensHome(intentOf(posted.contentIntent)))
    }

    @Test
    fun `a notification with a chat opens the chat, one without opens home`() {
        val actions = AttentionActions(context)
        assertTrue(OpenChatLink.opensHome(intentOf(actions.open(null))))
        val chat = intentOf(actions.open("c1"))
        assertFalse(OpenChatLink.opensHome(chat))
        assertEquals("c1", OpenChatLink.chatId(context, chat))
    }
}

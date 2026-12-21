package dev.locus.core.data.agent

import android.app.Application
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.os.Looper
import dev.locus.core.agent.BudgetReached
import dev.locus.core.data.attention.AttentionList
import dev.locus.core.data.attention.AttentionNotifier
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [AgentService]'s foreground life (#534): it goes foreground when created and on every start command, stops with the
 * newest start id once nothing runs, and stops on a foreground-service timeout.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentServiceTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    private object Phrases : NotificationPhrases {
        override fun toolActivity(resources: Resources, tool: String) = "Using $tool"
        override fun toolLabel(resources: Resources, tool: String, argumentsJson: String) = tool
        override fun budgetReached(resources: Resources, reached: BudgetReached) = "Paused"
    }

    private class Fixture(test: TestScope, context: Application) {
        val graph = TestGraph(test.backgroundScope)
        val external = ExternalRuns(context)
        val lock = AppLock.forTest(graph.settingsRepository, DeviceSecurity { true }, test.backgroundScope)
        val controller: ServiceController<AgentService> = Robolectric.buildService(AgentService::class.java)
        val service: AgentService = controller.get()
        val shadow get() = Shadows.shadowOf(service)

        init {
            // Hilt's injection is skipped: the fields are set here, as Hilt would set them.
            Class.forName("dev.locus.core.data.agent.Hilt_AgentService").getDeclaredField("injected").apply { isAccessible = true }.setBoolean(service, true)
            service.runner = graph.runner
            service.external = external
            service.appLock = lock
            service.phrases = Phrases
            service.attention = AttentionNotifier(context, AttentionList(flowOf(emptyList()), test.backgroundScope) { 0L }, lock, Phrases, test.backgroundScope)
            service.wakeBudget = WakeLockBudget(object : WakeLockLedgerStore {
                override fun read() = ""
                override fun write(value: String) = Unit
            })
        }
    }

    private fun idleMain() = Shadows.shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun `created, it goes foreground at once with its status notification, as a special use service`() = runTest {
        val f = Fixture(this, context)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        assertEquals(1, f.shadow.lastForegroundNotificationId)
        assertEquals("agent_status", assertNotNull(f.shadow.lastForegroundNotification).channelId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, f.service.foregroundServiceType)
        f.controller.destroy()
    }

    @Test
    fun `a start command while something runs goes foreground again and keeps the notification`() = runTest {
        val f = Fixture(this, context)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        runCurrent()
        idleMain()
        f.controller.startCommand(0, 1)
        idleMain()
        assertFalse(f.shadow.isForegroundStopped)
        assertFalse(f.shadow.isStoppedBySelf)
        val posted = Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(1)
        assertNotNull(posted, "the status notification is posted")
        f.controller.destroy()
    }

    @Test
    fun `with nothing running it stops with the newest start id it saw, and leaves the foreground`() = runTest {
        val f = Fixture(this, context)
        f.controller.create()
        f.controller.startCommand(0, 1)
        f.controller.startCommand(0, 2)
        // stopSelfResult with the newest id: Android refuses it when a newer start (a run that began since) came in.
        assertEquals(2, f.shadow.stopSelfResultId)
        assertTrue(f.shadow.isForegroundStopped)
        f.controller.destroy()
    }

    @Test
    fun `a foreground service timeout stops it`() = runTest {
        val f = Fixture(this, context)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        f.service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        assertTrue(f.shadow.isStoppedBySelf)
        f.controller.destroy()
    }
}

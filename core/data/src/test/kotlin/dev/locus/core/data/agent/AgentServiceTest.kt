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
import org.robolectric.annotation.ConscryptMode
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [AgentService]'s foreground life (#534): it goes foreground when created and on every start command, stops with the
 * newest start id once nothing runs, and stops on a foreground-service timeout.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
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
    fun `every start command calls startForeground again and, while something runs, posts the status again`() = runTest {
        val f = Fixture(this, context)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        runCurrent()
        idleMain()
        val notifications = Shadows.shadowOf(context.getSystemService(NotificationManager::class.java))
        // Gone after onCreate, so only the start command can bring it back.
        context.getSystemService(NotificationManager::class.java).cancel(1)
        assertNull(notifications.getNotification(1))

        f.controller.startCommand(0, 1)
        idleMain()
        assertNotNull(notifications.getNotification(1), "the start command posts the status again")
        assertFalse(f.shadow.isForegroundStopped)
        assertFalse(f.shadow.isStoppedBySelf)

        // A start command that didn't call startForeground would not reach it.
        f.shadow.setThrowInStartForeground(IllegalStateException("startForeground reached"))
        assertEquals("startForeground reached", assertFailsWith<IllegalStateException> { f.controller.startCommand(0, 2) }.message)
        f.shadow.setThrowInStartForeground(null)
        f.controller.destroy()
    }

    @Test
    fun `with nothing running it asks to stop with the newest start id it saw, and leaves the foreground`() = runTest {
        val f = Fixture(this, context)
        f.controller.create()
        f.controller.startCommand(0, 1)
        f.controller.startCommand(0, 2)
        // Only the id passed is checked here: Robolectric never refuses stopSelfResult. On a phone, Android refuses
        // this id when a newer start came in (#534).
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

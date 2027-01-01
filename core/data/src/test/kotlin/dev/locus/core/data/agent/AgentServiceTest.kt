package dev.locus.core.data.agent

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.os.Looper
import dev.locus.core.agent.BudgetReached
import dev.locus.core.data.R
import dev.locus.core.data.attention.AttentionList
import dev.locus.core.data.attention.AttentionNotifier
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.llm.FixedDeviceConditions
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.DeviceState
import dev.locus.core.testing.TestGraph
import dev.locus.core.data.tasks.MemoryLedger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
 * newest start id once nothing runs, and stops on a foreground-service timeout. Its status line says when the day's
 * wake-lock budget is spent (#721).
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

    private class Fixture(test: TestScope, context: Application, state: DeviceState = DeviceState(batteryPercent = 80, screenOn = false)) {
        val graph = TestGraph(test.backgroundScope)
        val external = ExternalRuns(context)
        val ledger = MemoryLedger()
        val budget = WakeLockBudget(ledger)
        val conditions = FixedDeviceConditions(state)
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
            service.wakeBudget = budget
            service.conditions = conditions
            service.settings = graph.settingsRepository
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

    @Test
    fun `with the day's wake-lock budget spent, the status line ends with that`() = runTest {
        val f = Fixture(this, context)
        f.budget.record(WakeLockBudget.DAILY_BUDGET_MS)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        val line = "Working… · " + context.getString(R.string.data_notif_wake_budget_spent)
        until { statusLine() == line }
        assertEquals(line, statusLine())
        f.controller.destroy()
    }

    @Test
    fun `with wake-lock time left, the status line says nothing of the budget`() = runTest {
        val f = Fixture(this, context)
        f.budget.record(WakeLockBudget.DAILY_BUDGET_MS / 2)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        until { f.ledger.pending.isNotEmpty() }
        assertTrue(f.ledger.pending.isNotEmpty(), "the lock is held")
        assertEquals("Working…", statusLine())
        f.controller.destroy()
    }

    private val notice get() = Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(ScreenOffNotice.ID)

    @Test
    fun `with the screen-off time used up, one notification says so and its Keep going lets this run go on`() = runTest {
        val f = Fixture(this, context)
        f.budget.record(WakeLockBudget.DAILY_BUDGET_MS)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        until { notice != null }
        val posted = assertNotNull(notice)
        assertEquals(context.getString(R.string.data_notif_wake_budget_spent), posted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals(context.getString(R.string.data_notif_screen_off_keep_going), posted.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(listOf("Keep going"), posted.actions.map { it.title.toString() })
        assertEquals(KeepGoingReceiver::class.java.name, Shadows.shadowOf(posted.actions.single().actionIntent).savedIntent.component?.className)
        assertTrue(f.ledger.pending.isEmpty(), "the lock isn't held")

        tapKeepGoing(f)
        until { f.ledger.pending.isNotEmpty() }
        assertTrue(f.ledger.pending.isNotEmpty(), "held again")
        assertNull(notice)
        until { statusLine() == "Working…" }
        assertEquals("Working…", statusLine())

        // The work is done: the next run is under the usual limit again.
        f.controller.destroy()
        assertFalse(f.graph.runner.wakeNotices.keepGoing.value)
    }

    @Test
    fun `with Keep long runs going on, a run goes on past the day's usual limit without asking`() = runTest {
        val f = Fixture(this, context)
        f.graph.settingsRepository.setPower { it.copy(longRuns = true) }
        f.budget.record(WakeLockBudget.DAILY_BUDGET_MS)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        until { f.ledger.pending.isNotEmpty() && notice == null }
        assertTrue(f.ledger.pending.isNotEmpty())
        assertNull(notice)
        assertEquals(true, f.graph.runner.wakeNotices.tell(WakeStop.LIMIT), "not even for a moment")
        f.controller.destroy()
    }

    @Test
    fun `closed in a chat, the notification goes as well and stays away`() = runTest {
        val f = Fixture(this, context)
        f.budget.record(WakeLockBudget.DAILY_BUDGET_MS)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        until { notice != null }
        assertNotNull(notice)
        f.graph.runner.wakeNotices.close("chat-1", WakeStop.LIMIT) // what dismissMessages does
        until { notice == null }
        assertNull(notice)
        f.controller.destroy()
    }

    @Test
    fun `a Keep going left over from before doesn't count for a new run`() = runTest {
        val f = Fixture(this, context)
        f.graph.runner.wakeNotices.keepGoing()
        f.budget.record(WakeLockBudget.DAILY_BUDGET_MS)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        until { notice != null }
        assertNotNull(notice)
        assertTrue(f.ledger.pending.isEmpty())
        f.controller.destroy()
    }

    @Test
    fun `at the longer limit there is nothing more to offer`() = runTest {
        val f = Fixture(this, context)
        f.graph.settingsRepository.setPower { it.copy(longRuns = true) }
        f.budget.record(WakeLockBudget.LONG_BUDGET_MS)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        val text = context.getString(WakeStop.LONG_LIMIT.text)
        until { notice?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == text }
        assertEquals(text, notice?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertNull(notice?.actions)
        f.controller.destroy()
        assertNull(notice, "gone with the run")
    }

    /** The button's broadcast, in the receiver itself. */
    private fun tapKeepGoing(f: Fixture) {
        val receiver = KeepGoingReceiver()
        Class.forName("dev.locus.core.data.agent.Hilt_KeepGoingReceiver").getDeclaredField("injected").apply { isAccessible = true }.setBoolean(receiver, true)
        receiver.runner = f.graph.runner
        receiver.onReceive(context, Intent(context, KeepGoingReceiver::class.java))
    }

    @Test
    fun `where the phone can't give more it says why, without Keep going`() = runTest {
        val f = Fixture(this, context, DeviceState(batteryPercent = 15, screenOn = false))
        f.budget.record(WakeLockBudget.DAILY_BUDGET_MS)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        until { notice != null }
        assertEquals(context.getString(WakeStop.PHONE.text), notice?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertNull(notice?.actions)
        f.controller.destroy()
    }

    @Test
    fun `a coding agent that only waits for the user lets the phone sleep, and its answer wakes it again`() = runTest {
        val f = Fixture(this, context)
        f.external.busy("chat-1", on = true)
        f.controller.create()
        until { f.ledger.pending.isNotEmpty() }
        assertTrue(f.ledger.pending.isNotEmpty())
        f.external.waiting(setOf("chat-1"))
        until { f.ledger.pending.isEmpty() }
        assertTrue(f.ledger.pending.isEmpty(), "the lock is let go")
        assertFalse(f.shadow.isStoppedBySelf, "and the service stays")
        f.external.waiting(emptySet())
        until { f.ledger.pending.isNotEmpty() }
        assertTrue(f.ledger.pending.isNotEmpty())
        f.controller.destroy()
    }

    @Test
    fun `the notice a process that died left goes at app start, one of this process stays`() = runTest {
        fun post() = ScreenOffNotice.post(context, WakeStop.LIMIT, AppLockSettings(), open = null, alert = true)
        post()
        ScreenOffNotice.posted = false // as in the next process
        AttentionNotifier(context, AttentionList(flowOf(emptyList()), backgroundScope) { 0L }, AppLock.forTest(TestGraph(backgroundScope).settingsRepository, DeviceSecurity { true }, backgroundScope), Phrases, backgroundScope).start()
        assertNull(notice)
        post()
        ScreenOffNotice.cancelLeftOver(context)
        assertNotNull(notice)
    }

    /** The status line as posted. */
    private fun statusLine(): String? = Shadows.shadowOf(context.getSystemService(NotificationManager::class.java))
        .getNotification(1)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    /** Runs the main looper until [done], ten seconds at most: the service reads the day's ledger on [Dispatchers.IO], in real time. */
    private suspend fun until(done: () -> Boolean) {
        repeat(2_000) {
            idleMain()
            if (done()) return
            withContext(Dispatchers.Default) { delay(5) }
        }
    }
}

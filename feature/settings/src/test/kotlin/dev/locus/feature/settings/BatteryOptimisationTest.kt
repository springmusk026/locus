package dev.locus.feature.settings

import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.RunWakeLock
import dev.locus.core.data.agent.WakeLockBudget
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Settings → Battery & heat → Battery optimisation (docs/design/stay-awake.md): read from Android, refreshed on return. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BatteryOptimisationTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `reads whether Android exempts Locus`() {
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        power.setIgnoringBatteryOptimizations(context.packageName, false)
        assertEquals(false, BatteryOptimisation(context).unrestricted())
        power.setIgnoringBatteryOptimizations(context.packageName, true)
        assertEquals(true, BatteryOptimisation(context).unrestricted())
    }

    /** Stands in for Android: the user flips it in the system page while Locus is in the background. */
    private class FakeOptimisation(context: Context) : BatteryOptimisation(context) {
        var value: Boolean? = false
        override fun unrestricted(): Boolean? = value
    }

    @Test
    fun `Keep long runs going is off until turned on, and is kept`() = runTest {
        val graph = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        val vm = main.own(BatteryViewModel(graph.settingsRepository, graph.conditions, FakeOptimisation(context)))
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        assertFalse(vm.state.value.power.longRuns)
        vm.update { it.copy(longRuns = true) }
        assertTrue(vm.state.first { it.power.longRuns }.power.longRuns)
        assertTrue(graph.settingsRepository.current().power.longRuns)
    }

    @Test
    fun `its words name the real limits`() {
        val words = context.getString(R.string.settings_battery_long_subtitle)
        assertTrue("${WakeLockBudget.LONG_BUDGET_MS / 3_600_000} hours" in words, words)
        assertTrue("${WakeLockBudget.DAILY_BUDGET_MS / 60_000} minutes" in words, words)
        assertTrue("an hour at a time" in words, words)
        assertTrue(RunWakeLock.MAX_HOLD_MS in 55 * 60_000L until 60 * 60_000L)
        val note = context.getString(R.string.settings_battery_long_note)
        assertTrue("${RunWakeLock.CHARGING_HOLD_MS / 3_600_000} hours" in note, note)
    }

    @Test
    fun `the page shows the state once read, and the change the user made in Android's settings on return`() = runTest {
        val graph = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        val fake = FakeOptimisation(context)
        val vm = main.own(BatteryViewModel(graph.settingsRepository, graph.conditions, fake))
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        assertNull(vm.state.value.unrestricted, "not read yet: no chip, no claim")

        vm.refreshOptimisation()
        assertFalse(vm.state.first { it.unrestricted != null }.unrestricted!!)

        fake.value = true // set to Unrestricted in Android's page
        vm.refreshOptimisation()
        assertTrue(vm.state.first { it.unrestricted == true }.unrestricted!!)
    }
}

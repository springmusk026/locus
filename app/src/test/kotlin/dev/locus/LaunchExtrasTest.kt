package dev.locus

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.locus.core.testing.MainDispatcherRule
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Another app can start MainActivity with any extras; none of them reaches a ViewModel's saved state, so none reads
 * as an intent Locus kept waiting (#752).
 */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LaunchExtrasTest {
    @get:Rule
    val main = MainDispatcherRule()

    private class Holder(val pending: PendingIntents) : ViewModel()

    private val factory = viewModelFactory { initializer { Holder(PendingIntents(createSavedStateHandle())) } }

    /** A plain activity started fresh with [intent], whose saved state a ViewModel can be created against. */
    private fun created(intent: Intent): ComponentActivity = Robolectric.buildActivity(ComponentActivity::class.java, intent).create().get()

    /**
     * The defaults MainActivity's own [ComponentActivity.getDefaultViewModelCreationExtras] gives for a launch with
     * [intent], read from the real getter (MainActivity is only attached, not created: that needs Hilt).
     */
    private fun mainDefaults(intent: Intent): Bundle? =
        Robolectric.buildActivity(MainActivity::class.java, intent).get().defaultViewModelCreationExtras[DEFAULT_ARGS_KEY]

    /** [activity]'s creation extras with the defaults [defaults] in place of its own. */
    private fun withDefaults(activity: ComponentActivity, defaults: Bundle?): CreationExtras =
        MutableCreationExtras(activity.defaultViewModelCreationExtras).apply { set(DEFAULT_ARGS_KEY, defaults ?: Bundle()) }

    /** The intents [pending] has waiting, as its collector is handed them. */
    private fun waitingIn(pending: PendingIntents): List<Intent> {
        val handled = mutableListOf<Intent>()
        runTest {
            val job = launch { pending.handleEach { handled += it } }
            runCurrent()
            job.cancel()
        }
        return handled
    }

    private fun seeded(value: Intent.() -> Unit): Intent = Intent(Intent.ACTION_MAIN).apply(value)

    @Test
    fun `MainActivity drops the launch intent's extras from its ViewModels' saved state`() {
        val list = seeded { putParcelableArrayListExtra(PendingIntents.KEY, arrayListOf(Intent(LaunchActions.WORKSPACE), Intent(LaunchActions.INSIGHTS))) }
        val wrongType = seeded { putExtra(PendingIntents.KEY, "x") }
        for (intent in listOf(list, wrongType)) {
            val defaults = mainDefaults(intent)
            assertFalse(defaults?.containsKey(PendingIntents.KEY) == true, intent.toString())
            val activity = created(intent)
            val holder = main.own(ViewModelProvider.create(activity.viewModelStore, factory, withDefaults(activity, defaults))[Holder::class])
            assertEquals(emptyList(), waitingIn(holder.pending), intent.toString())
        }
    }

    @Test
    fun `without dropping them, a launch intent's extras would seed the waiting intents`() {
        // What the override prevents: a plain activity's defaults hand the extra to the saved state.
        val list = seeded { putParcelableArrayListExtra(PendingIntents.KEY, arrayListOf(Intent(LaunchActions.WORKSPACE))) }
        val activity = created(list)
        val holder = main.own(ViewModelProvider.create(activity.viewModelStore, factory, activity.defaultViewModelCreationExtras)[Holder::class])
        assertTrue(waitingIn(holder.pending).any { it.action == LaunchActions.WORKSPACE })
    }
}

package dev.locus

import android.app.Application
import dev.locus.core.data.diagnostics.DiagnosticsRepository
import dev.locus.core.datastore.DiagnosticsLog
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultAccess
import dev.locus.core.datastore.VaultState
import dev.locus.core.designsystem.UiText
import dev.locus.core.testing.InMemoryDataStore
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestContext
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The saved-keys reset question (docs/design/diagnostics.md): keys are only reset when the user confirms,
 * "Not now" changes nothing, and a reset that doesn't open the vault says so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SavedKeysResetViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val host = ViewModelHost()
    private val vault = FakeVault()

    /** A vault key that needs a reset; what a reset ends in is up to the test. */
    private class FakeVault : VaultAccess {
        override val state = MutableStateFlow<VaultState>(VaultState.NeedsReset("fake: key invalidated", permanent = true))
        val opened = CompletableDeferred<Unit>()
        val resets = AtomicInteger()
        @Volatile var resetTo: VaultState = VaultState.Ready
        @Volatile var resetFailure: Exception? = null
        @Volatile var hold: CountDownLatch? = null
        /** A held reset the test never let go of; checked after every test. */
        @Volatile var holdTimedOut = false

        override fun ensureOpen(): VaultState = state.value.also { opened.complete(Unit) }

        override fun reset(): VaultState {
            resets.incrementAndGet()
            if (hold?.await(HOLD_SECONDS, TimeUnit.SECONDS) == false) holdTimedOut = true
            resetFailure?.let { throw it }
            return resetTo.also { state.value = it }
        }
    }

    private fun test(block: suspend TestScope.(SavedKeysResetViewModel) -> Unit) = runTest(main.dispatcher) {
        val secrets = SecretStore(InMemoryDataStore(emptyMap()), vault = vault)
        val diagnostics = DiagnosticsRepository(TestContext(tmp.root), DiagnosticsLog(tmp.newFolder("diagnostics")), secrets)
        val vm = host.add(SavedKeysResetViewModel(diagnostics))
        backgroundScope.launch { vm.ask.collect {} }
        try {
            // The start only tries to open the key.
            vault.opened.await()
            block(vm)
            // The view model swallows what reset() throws, so a timeout is recorded and checked here.
            assertFalse(vault.holdTimedOut, "a held reset was never released")
        } finally {
            host.clear()
        }
    }

    @Test
    fun `an unusable key asks, and nothing is reset until the user confirms`() = test { vm ->
        assertTrue(vm.ask.first { it })
        assertEquals(0, vault.resets.get())
        assertFalse(vm.busy.value)
        assertNull(vm.error.value)
    }

    @Test
    fun `not now closes the question and resets nothing`() = test { vm ->
        vm.ask.first { it }
        vm.notNow()
        assertFalse(vm.ask.first { !it })
        assertEquals(0, vault.resets.get())
        assertTrue(vault.state.value is VaultState.NeedsReset)
    }

    @Test
    fun `a confirmed reset that opens the vault closes the question`() = test { vm ->
        vm.ask.first { it }
        vm.reset()
        vm.busy.first { !it }
        assertEquals(1, vault.resets.get())
        assertNull(vm.error.value)
        assertFalse(vm.ask.first { !it })
    }

    @Test
    fun `a reset that doesn't open the vault says so and keeps asking`() = test { vm ->
        vault.resetTo = VaultState.NeedsReset("fake: still broken", permanent = true)
        vm.reset()
        vm.busy.first { !it }
        assertEquals(UiText.Res(R.string.app_keys_reset_failed), vm.error.value)
        assertTrue(vm.ask.first { it })
    }

    @Test
    fun `a reset that throws says so instead of crashing`() = test { vm ->
        vault.resetFailure = IllegalStateException("fake Keystore failure")
        vm.reset()
        vm.busy.first { !it }
        assertEquals(UiText.Res(R.string.app_keys_reset_failed), vm.error.value)
    }

    @Test
    fun `a second tap while resetting doesn't reset again`() = test { vm ->
        val hold = CountDownLatch(1)
        vault.hold = hold
        vm.reset()
        assertTrue(vm.busy.value)
        vm.reset()
        hold.countDown()
        vm.busy.first { !it }
        assertEquals(1, vault.resets.get())
    }

    @Test
    fun `retrying after a failed reset clears the old error first`() = test { vm ->
        vault.resetTo = VaultState.NeedsReset("fake: still broken", permanent = true)
        vm.reset()
        vm.busy.first { !it }
        vault.resetTo = VaultState.Ready
        val hold = CountDownLatch(1)
        vault.hold = hold
        vm.reset()
        assertNull(vm.error.value)
        hold.countDown()
        vm.busy.first { !it }
        assertNull(vm.error.value)
        assertEquals(2, vault.resets.get())
    }

    private companion object {
        const val HOLD_SECONDS = 10L
    }
}

package dev.locus.feature.settings.ondevice

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.ondevice.Accelerator
import dev.locus.core.ondevice.EngineStatus
import dev.locus.core.ondevice.EngineStop
import dev.locus.core.ondevice.ExitCause
import dev.locus.core.ondevice.NativeCrashGuard
import dev.locus.core.ondevice.NativePhase
import dev.locus.core.testing.MainDispatcherRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The once-only notice after the on-device engine took Locus down (docs/design/ondevice-crash-guard.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EngineStopNoticeTest {
    @get:Rule
    val main = MainDispatcherRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val res: Resources = ApplicationProvider.getApplicationContext<Context>().resources

    private fun stop(backend: Accelerator, phase: NativePhase, cause: ExitCause, gpuOff: Boolean) =
        EngineStop("gemma-4-e2b", backend, phase, cause, at = 0, gpuTurnedOff = gpuOff)

    @Test
    fun `each stop is said plainly, with what Locus did about it`() {
        assertEquals(
            "Locus closed while loading Gemma 4 E2B on the GPU: the on-device engine crashed. So it doesn't happen again, Gemma 4 E2B now runs " +
                "on the CPU on this phone: slower, but steadier. You can try the GPU again in Settings → Models and network → On-device models.",
            engineStopMessage(res, stop(Accelerator.GPU, NativePhase.LOAD, ExitCause.NATIVE_CRASH, gpuOff = true)),
        )
        assertEquals(
            "Locus closed while Gemma 4 E2B was replying on the GPU, and Android didn't record why. So it doesn't happen again, Gemma 4 E2B now runs " +
                "on the CPU on this phone: slower, but steadier. You can try the GPU again in Settings → Models and network → On-device models.",
            engineStopMessage(res, stop(Accelerator.GPU, NativePhase.GENERATE, ExitCause.UNKNOWN, gpuOff = true)),
        )
        assertEquals(
            "Android closed Locus while closing Gemma 4 E2B on the GPU to free memory. Close other apps, or use a smaller model.",
            engineStopMessage(res, stop(Accelerator.GPU, NativePhase.CLOSE, ExitCause.MEMORY, gpuOff = false)),
        )
        assertEquals(
            "Locus closed while Gemma 4 E2B was replying on the CPU: the on-device engine crashed. If it happens again, restart the phone or try a smaller model.",
            engineStopMessage(res, stop(Accelerator.CPU, NativePhase.GENERATE, ExitCause.NATIVE_CRASH, gpuOff = false)),
        )
    }

    @Test
    fun `the engine line says GPU is off after a crash, not that it failed`() {
        val status = EngineStatus(modelId = "m", backend = Accelerator.CPU, gpuSkipped = true, loadMillis = 900)
        assertEquals("Running on CPU (GPU off after it closed Locus)", backendText(res, status, "m"))
    }

    @Test
    fun `the notice comes from the marker the last process left, and goes once dismissed`() = runBlocking {
        val dir = tmp.newFolder("guard")
        // The last process died while loading on the GPU.
        NativeCrashGuard(dir, { _, _ -> ExitCause.NATIVE_CRASH }, { 1 }).begin("gemma-4-e2b", Accelerator.GPU, NativePhase.LOAD)

        val guard = NativeCrashGuard(dir, { _, _ -> ExitCause.NATIVE_CRASH }, { 2 })
        val vm = main.own(EngineStopNoticeViewModel(guard))
        val shown = withTimeout(5_000) { vm.notice.first { it != null } }!!
        assertEquals("gemma-4-e2b", shown.modelId)
        assertEquals(true, shown.gpuTurnedOff)

        vm.dismiss()
        withTimeout(5_000) { vm.notice.first { it == null } }
        assertNull(NativeCrashGuard(dir, { _, _ -> ExitCause.NATIVE_CRASH }, { 3 }).apply { recover() }.notice.value)
        Unit
    }
}

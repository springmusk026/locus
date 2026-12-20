package dev.locus.core.ondevice

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The crash guard across "process lifetimes": each [guard] call is a fresh start on the same folder. A
 * fake native engine "crashes" by entering a step and never leaving it, which is what a process killed
 * inside native code leaves behind.
 */
class NativeCrashGuardTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dir: File by lazy { tmp.newFolder("guard") }
    private val lookups = mutableListOf<Pair<Int, Long>>()
    private var clock = 1_000L

    private fun guard(pid: Int, cause: ExitCause = ExitCause.NATIVE_CRASH) =
        NativeCrashGuard(dir, { p, since -> lookups += p to since; cause }, { pid }, { clock++ })

    /** A fake engine: [crash] leaves the step open (the process "dies" in native code); otherwise it returns. */
    private fun NativeCrashGuard.step(model: String, backend: Accelerator, phase: NativePhase, crash: Boolean = false) {
        if (crash) begin(model, backend, phase) else during(model, backend, phase) { "ok" }
    }

    @Test
    fun `a native crash on the GPU turns GPU off for that model, says so once, and asks Android about the right process`() {
        guard(pid = 41).step("gemma-4-e2b", Accelerator.GPU, NativePhase.LOAD, crash = true)

        val next = guard(pid = 77, cause = ExitCause.NATIVE_CRASH).apply { recover() }
        assertEquals(41, lookups.single().first)
        assertTrue(next.isGpuOff("gemma-4-e2b"))
        assertFalse(next.isGpuOff("gemma-4-e4b"))
        assertEquals(GpuOff(NativePhase.LOAD, ExitCause.NATIVE_CRASH, 1_000L), next.gpuOff.value["gemma-4-e2b"])
        val notice = next.notice.value!!
        assertEquals(EngineStop("gemma-4-e2b", Accelerator.GPU, NativePhase.LOAD, ExitCause.NATIVE_CRASH, 1_000L, gpuTurnedOff = true), notice)

        // Said once: dismissed, it doesn't come back at the next start, but GPU stays off.
        next.dismissNotice()
        val third = guard(pid = 90).apply { recover() }
        assertNull(third.notice.value)
        assertTrue(third.isGpuOff("gemma-4-e2b"))
    }

    @Test
    fun `a step that returns or throws leaves nothing behind`() {
        val g = guard(pid = 1)
        g.step("gemma-4-e2b", Accelerator.GPU, NativePhase.GENERATE)
        assertFailsWith<IllegalStateException> { g.during("gemma-4-e2b", Accelerator.GPU, NativePhase.CLOSE) { error("GPU refused") } }

        val next = guard(pid = 2).apply { recover() }
        assertTrue(lookups.isEmpty(), "no marker, so Android isn't even asked")
        assertNull(next.notice.value)
        assertTrue(next.gpuOff.value.isEmpty())
    }

    @Test
    fun `closing and replying are guarded like loading`() {
        guard(pid = 5).step("gemma-4-e4b", Accelerator.GPU, NativePhase.CLOSE, crash = true)
        val next = guard(pid = 6).apply { recover() }
        assertEquals(NativePhase.CLOSE, next.gpuOff.value["gemma-4-e4b"]?.phase)

        next.step("gemma-4-e2b", Accelerator.GPU, NativePhase.GENERATE, crash = true)
        val third = guard(pid = 7).apply { recover() }
        assertEquals(NativePhase.GENERATE, third.gpuOff.value["gemma-4-e2b"]?.phase)
        assertEquals(setOf("gemma-4-e2b", "gemma-4-e4b"), third.gpuOff.value.keys)
    }

    @Test
    fun `the user swiping Locus away mid-reply, an update or a Java crash isn't the engine and changes nothing`() {
        guard(pid = 10).step("gemma-4-e2b", Accelerator.GPU, NativePhase.GENERATE, crash = true)
        val next = guard(pid = 11, cause = ExitCause.NOT_THE_ENGINE).apply { recover() }
        assertFalse(next.isGpuOff("gemma-4-e2b"))
        assertNull(next.notice.value)
    }

    @Test
    fun `a kill for memory is said once but keeps GPU, which uses less memory than CPU`() {
        guard(pid = 10).step("gemma-4-e4b", Accelerator.GPU, NativePhase.LOAD, crash = true)
        val next = guard(pid = 11, cause = ExitCause.MEMORY).apply { recover() }
        assertFalse(next.isGpuOff("gemma-4-e4b"))
        assertEquals(ExitCause.MEMORY, next.notice.value?.cause)
        assertFalse(next.notice.value!!.gpuTurnedOff)
    }

    @Test
    fun `no record from Android on the GPU errs on the safe side, and a crash on the CPU is only said`() {
        guard(pid = 20).step("gemma-4-e2b", Accelerator.GPU, NativePhase.LOAD, crash = true)
        assertTrue(guard(pid = 21, cause = ExitCause.UNKNOWN).apply { recover() }.isGpuOff("gemma-4-e2b"))

        guard(pid = 22).apply { recover() }.step("gemma-4-e4b", Accelerator.CPU, NativePhase.GENERATE, crash = true)
        val next = guard(pid = 23, cause = ExitCause.NATIVE_CRASH).apply { recover() }
        assertFalse(next.isGpuOff("gemma-4-e4b"))
        assertEquals(EngineStop("gemma-4-e4b", Accelerator.CPU, NativePhase.GENERATE, ExitCause.NATIVE_CRASH, next.notice.value!!.at, gpuTurnedOff = false), next.notice.value)
    }

    @Test
    fun `a reply with no record (a swipe-away on Android 8-10 looks the same) counts once, silently, and turns GPU off the second time`() {
        guard(pid = 80).step("gemma-4-e2b", Accelerator.GPU, NativePhase.GENERATE, crash = true)
        val second = guard(pid = 81, cause = ExitCause.UNKNOWN).apply { recover() }
        assertFalse(second.isGpuOff("gemma-4-e2b"))
        assertNull(second.notice.value)

        second.step("gemma-4-e2b", Accelerator.GPU, NativePhase.GENERATE, crash = true)
        val third = guard(pid = 82, cause = ExitCause.UNKNOWN).apply { recover() }
        assertTrue(third.isGpuOff("gemma-4-e2b"))
        assertEquals(true, third.notice.value?.gpuTurnedOff)
    }

    @Test
    fun `a step that finishes clears the count, so two stops far apart don't add up`() {
        guard(pid = 83).step("gemma-4-e2b", Accelerator.GPU, NativePhase.GENERATE, crash = true)
        val second = guard(pid = 84, cause = ExitCause.UNKNOWN).apply { recover() }
        second.step("gemma-4-e2b", Accelerator.GPU, NativePhase.GENERATE) // a reply that finished
        second.step("gemma-4-e2b", Accelerator.GPU, NativePhase.GENERATE, crash = true)
        assertFalse(guard(pid = 85, cause = ExitCause.UNKNOWN).apply { recover() }.isGpuOff("gemma-4-e2b"))
    }

    @Test
    fun `a GPU load killed for memory twice in a row stops trying the GPU, so it doesn't die on every use`() {
        guard(pid = 86).step("gemma-4-e4b", Accelerator.GPU, NativePhase.LOAD, crash = true)
        val second = guard(pid = 87, cause = ExitCause.MEMORY).apply { recover() }
        assertFalse(second.isGpuOff("gemma-4-e4b"))
        second.step("gemma-4-e4b", Accelerator.GPU, NativePhase.LOAD, crash = true)
        val third = guard(pid = 88, cause = ExitCause.MEMORY).apply { recover() }
        assertTrue(third.isGpuOff("gemma-4-e4b"))
        assertEquals(ExitCause.MEMORY, third.gpuOff.value["gemma-4-e4b"]?.cause)
    }

    @Test
    fun `never a crash loop - the marker is consumed at start, so a clean run after it reports nothing`() {
        guard(pid = 30).step("gemma-4-e2b", Accelerator.GPU, NativePhase.LOAD, crash = true)
        val second = guard(pid = 31).apply { recover() }
        // This start loads on CPU and finishes cleanly.
        second.step("gemma-4-e2b", Accelerator.CPU, NativePhase.LOAD)
        second.dismissNotice()
        lookups.clear()
        val third = guard(pid = 32).apply { recover() }
        assertTrue(lookups.isEmpty())
        assertNull(third.notice.value)
    }

    @Test
    fun `the first step of a start reads the old marker before writing its own`() {
        guard(pid = 40).step("gemma-4-e2b", Accelerator.GPU, NativePhase.LOAD, crash = true)
        val next = guard(pid = 41)
        // No explicit recover(): the step does it first, so the crash isn't overwritten unread.
        next.step("gemma-4-e4b", Accelerator.GPU, NativePhase.LOAD)
        assertTrue(next.isGpuOff("gemma-4-e2b"))
    }

    @Test
    fun `Try GPU again clears the block and its notice, and only for that model`() {
        guard(pid = 50).step("gemma-4-e2b", Accelerator.GPU, NativePhase.LOAD, crash = true)
        guard(pid = 51).apply { recover() }.step("gemma-4-e4b", Accelerator.GPU, NativePhase.LOAD, crash = true)
        val g = guard(pid = 52).apply { recover() }
        assertEquals("gemma-4-e4b", g.notice.value?.modelId)

        g.retryGpu("gemma-4-e4b")
        assertFalse(g.isGpuOff("gemma-4-e4b"))
        assertTrue(g.isGpuOff("gemma-4-e2b"))
        assertNull(g.notice.value)
        assertFalse(guard(pid = 53).apply { recover() }.isGpuOff("gemma-4-e4b"))
    }

    @Test
    fun `a damaged marker or state file is ignored, never a crash`() {
        File(dir, "native-step").writeText("model=\u0000garbage\nbackend=TPU")
        File(dir, "native-guard.properties").writeText("gpu-off.phase.x=NOPE\nnotice.model=y")
        val g = guard(pid = 60).apply { recover() }
        assertTrue(g.gpuOff.value.isEmpty())
        assertNull(g.notice.value)
        assertTrue(lookups.isEmpty())
    }

    @Test
    fun `an exit lookup that throws counts as unknown`() {
        guard(pid = 70).step("gemma-4-e2b", Accelerator.GPU, NativePhase.LOAD, crash = true)
        val g = NativeCrashGuard(dir, { _, _ -> error("binder died") }, { 71 }).apply { recover() }
        assertEquals(ExitCause.UNKNOWN, g.notice.value?.cause)
        assertTrue(g.isGpuOff("gemma-4-e2b"))
    }

    @Test
    fun `exit reasons map to causes`() {
        assertEquals(ExitCause.NATIVE_CRASH, exitCause(android.app.ApplicationExitInfo.REASON_CRASH_NATIVE, 0))
        assertEquals(ExitCause.MEMORY, exitCause(android.app.ApplicationExitInfo.REASON_LOW_MEMORY, 0))
        assertEquals(ExitCause.UNKNOWN, exitCause(android.app.ApplicationExitInfo.REASON_SIGNALED, 9), "the OOM killer or a vendor's task killer")
        assertEquals(ExitCause.NATIVE_CRASH, exitCause(android.app.ApplicationExitInfo.REASON_SIGNALED, 11))
        assertEquals(ExitCause.NOT_THE_ENGINE, exitCause(android.app.ApplicationExitInfo.REASON_SIGNALED, 15))
        assertEquals(ExitCause.NOT_THE_ENGINE, exitCause(android.app.ApplicationExitInfo.REASON_USER_REQUESTED, 0))
        assertEquals(ExitCause.NOT_THE_ENGINE, exitCause(android.app.ApplicationExitInfo.REASON_CRASH, 0))
        assertEquals(ExitCause.NOT_THE_ENGINE, exitCause(android.app.ApplicationExitInfo.REASON_ANR, 0))
    }

    @Test
    fun `Android 17's Memory Limiter is a kill for memory, in both of its shapes (#659)`() {
        // Android 17 QPR2 (API 37.2) and later: its own reason, 17.
        assertEquals(ExitCause.MEMORY, exitCause(17, 0, null))
        assertEquals(ExitCause.MEMORY, exitCause(17, 0, "anything"))
        // Android 17.0 and QPR1: REASON_OTHER, with the limiter named in the description.
        val other = android.app.ApplicationExitInfo.REASON_OTHER
        assertEquals(ExitCause.MEMORY, exitCause(other, 0, "MemoryLimiter:AnonSwap limit=1024MB"))
        assertEquals(ExitCause.MEMORY, exitCause(other, 0, "killed: MemoryLimiter:AnonSwap"))
        // Any other REASON_OTHER still isn't the engine.
        assertEquals(ExitCause.NOT_THE_ENGINE, exitCause(other, 0, null))
        assertEquals(ExitCause.NOT_THE_ENGINE, exitCause(other, 0, ""))
        assertEquals(ExitCause.NOT_THE_ENGINE, exitCause(other, 0, "swipe-away"))
        // The token only counts with REASON_OTHER; REASON_ANOMALY (18) isn't documented as memory.
        assertEquals(ExitCause.NOT_THE_ENGINE, exitCause(android.app.ApplicationExitInfo.REASON_USER_REQUESTED, 0, "MemoryLimiter:AnonSwap"))
        assertEquals(ExitCause.NOT_THE_ENGINE, exitCause(18, 0, null))
    }

    @Test
    fun `a Memory Limiter kill during a load is told as a kill for memory`() {
        guard(pid = 80).step("gemma-4-e2b", Accelerator.CPU, NativePhase.LOAD, crash = true)
        val g = NativeCrashGuard(dir, { _, _ -> exitCause(android.app.ApplicationExitInfo.REASON_OTHER, 0, "MemoryLimiter:AnonSwap") }, { 81 }).apply { recover() }
        assertEquals(ExitCause.MEMORY, g.notice.value?.cause)
        assertFalse(g.isGpuOff("gemma-4-e2b"))
    }
}

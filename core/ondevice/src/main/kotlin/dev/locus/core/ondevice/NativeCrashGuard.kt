package dev.locus.core.ondevice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** The native step an on-device engine was in: what the marker records before entering native code. */
enum class NativePhase { LOAD, GENERATE, CLOSE }

/** Why the process that left a marker behind ended, as far as Android said (docs/design/ondevice-crash-guard.md). */
enum class ExitCause {
    /** A native crash (`REASON_CRASH_NATIVE`): the engine took the process down. */
    NATIVE_CRASH,

    /** Android ended it for memory (`REASON_LOW_MEMORY`, `REASON_EXCESSIVE_RESOURCE_USAGE`): not the backend's fault. */
    MEMORY,

    /** Something that isn't the engine: the user, an update, a Java crash, the freezer. Nothing to do. */
    NOT_THE_ENGINE,

    /** Android kept no record (below Android 11, or none for that process). */
    UNKNOWN,
}

/** What a surviving marker meant, said once to the user ([NativeCrashGuard.notice]). */
data class EngineStop(
    val modelId: String,
    val backend: Accelerator,
    val phase: NativePhase,
    val cause: ExitCause,
    /** Wall-clock time the step began. */
    val at: Long,
    /** GPU was turned off for [modelId] because of it. */
    val gpuTurnedOff: Boolean,
)

/** GPU is off for a model after it stopped Locus there; cleared by "Try GPU again". */
data class GpuOff(val phase: NativePhase, val cause: ExitCause, val at: Long)

/** Looks up why the process with [pid] ended; a record from before [since] (an older process with the same id) doesn't count. */
fun interface ExitLookup {
    fun cause(pid: Int, since: Long): ExitCause
}

/**
 * Notices when an on-device engine took Locus down, and keeps it from happening again on every start.
 *
 * Before each native step (load, a reply, close) [during] writes a small marker file naming the model,
 * the backend, the step and this process; it removes the marker when the step returns or throws. A
 * marker found at the next start means the process died inside native code. [ExitLookup] then asks
 * Android why (ApplicationExitInfo, by the marker's process id):
 *
 * - a native crash, or no record at all, on the GPU turns GPU off for that model: the next load goes
 *   straight to CPU, and the model's page says why and offers "Try GPU again";
 * - a native crash on the CPU, or a kill for memory, is only said once;
 * - anything else (the user swiped Locus away, an update, a Java crash) is dropped silently.
 *
 * Plain files, written synchronously, so the marker is on disk before the native call can crash. Pure
 * JVM: tests drive it with a temporary folder and a fake [ExitLookup].
 */
@Singleton
class NativeCrashGuard(
    dir: File,
    private val exits: ExitLookup,
    private val pid: () -> Int,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Inject
    constructor(@ApplicationContext context: Context) :
        this(File(context.filesDir, "ondevice-guard"), AndroidExitLookup(context), android.os.Process::myPid)

    private val files = NativeGuardFiles(dir)
    private val lock = Any()
    private var recovered = false

    private val _gpuOff = MutableStateFlow<Map<String, GpuOff>>(emptyMap())

    /** Models GPU is off for, by id. Filled by [recover]. */
    val gpuOff: StateFlow<Map<String, GpuOff>> = _gpuOff.asStateFlow()

    private val _notice = MutableStateFlow<EngineStop?>(null)

    /** The last stop the user hasn't dismissed yet; kept across starts until [dismissNotice]. */
    val notice: StateFlow<EngineStop?> = _notice.asStateFlow()

    /**
     * Reads what the last process left behind, once per process. Runs before this process's first step,
     * so a marker found here is always a previous process's, and a new marker never overwrites it unread.
     * Also called by the screen that shows the notice.
     */
    fun recover() = synchronized(lock) {
        if (recovered) return@synchronized
        recovered = true
        val state = files.readState()
        val left = files.readMarker()
        files.deleteMarker()
        if (left != null) settle(state, left)
        _gpuOff.value = GpuOffKeys.all(state)
        _notice.value = NoticeKeys.read(state)
    }

    /** Runs [block], a native step of [modelId] on [backend], with the marker on disk for its duration. */
    inline fun <T> during(modelId: String, backend: Accelerator, phase: NativePhase, block: () -> T): T {
        val token = begin(modelId, backend, phase)
        try {
            return block()
        } finally {
            end(token)
        }
    }

    /** Writes the marker; returns a token for [end]. A marker that can't be written only loses the guard. */
    fun begin(modelId: String, backend: Accelerator, phase: NativePhase): Long = synchronized(lock) {
        recover()
        val token = clock()
        files.writeMarker(StepMarker(modelId, backend, phase, token, pid()))
        token
    }

    /** Removes the marker [begin] wrote, unless a later step has written its own since. */
    fun end(token: Long) = synchronized(lock) {
        val current = files.readMarker()
        if (current == null || current.at == token) files.deleteMarker()
    }

    fun isGpuOff(modelId: String): Boolean = _gpuOff.value.containsKey(modelId)

    /** "Try GPU again": the next load of [modelId] tries GPU first. A notice about it goes too. */
    fun retryGpu(modelId: String) = synchronized(lock) {
        val state = files.readState()
        GpuOffKeys.remove(state, modelId)
        if (_notice.value?.modelId == modelId) NoticeKeys.remove(state)
        files.saveState(state)
        _gpuOff.value = GpuOffKeys.all(state)
        _notice.value = NoticeKeys.read(state)
    }

    fun dismissNotice() = synchronized(lock) {
        val state = files.readState()
        NoticeKeys.remove(state)
        files.saveState(state)
        _notice.value = null
    }

    private fun settle(state: java.util.Properties, left: StepMarker) {
        val cause = runCatching { exits.cause(left.pid, left.at) }.getOrDefault(ExitCause.UNKNOWN)
        if (cause == ExitCause.NOT_THE_ENGINE) return
        val offGpu = left.backend == Accelerator.GPU && (cause == ExitCause.NATIVE_CRASH || cause == ExitCause.UNKNOWN)
        if (offGpu) GpuOffKeys.put(state, left.model, GpuOff(left.phase, cause, left.at))
        NoticeKeys.put(state, EngineStop(left.model, left.backend, left.phase, cause, left.at, offGpu))
        files.saveState(state)
    }
}

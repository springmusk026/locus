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

    /**
     * Android ended it for memory (`REASON_LOW_MEMORY`, `REASON_EXCESSIVE_RESOURCE_USAGE`, or Android 17's Memory
     * Limiter, [isMemoryLimiterExit]): not the backend's fault.
     */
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
 * - a native crash on the GPU turns GPU off for that model: the next load goes straight to CPU, and the
 *   model's page says why and offers "Try GPU again". So does no record at all for a load or close; a
 *   reply with no record, or a kill for memory, turns it off the second time in a row ([settle]);
 * - a native crash on the CPU, or a kill for memory, is said once;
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

    /** Models with an unexplained stop on the GPU counted ([GpuOffKeys.strikes]); a step that finishes clears it. */
    private var struck: Set<String> = emptySet()
    private var stepModel: String? = null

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
        // What the stop meant is saved before the marker goes, so a death in between only reads it again.
        files.readMarker()?.let { settle(state, it) }
        files.deleteMarker()
        struck = GpuOffKeys.struck(state)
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
        stepModel = modelId
        token
    }

    /**
     * Removes the marker [begin] wrote, unless a later step has written its own since. The step finished
     * (returned or threw) without taking the process down, so an earlier unexplained stop of its model
     * stops counting towards turning GPU off.
     */
    fun end(token: Long) = synchronized(lock) {
        val current = files.readMarker()
        if (current == null || current.at == token) files.deleteMarker()
        val model = stepModel ?: return@synchronized
        if (model in struck) {
            val state = files.readState()
            GpuOffKeys.clearStrikes(state, model)
            files.saveState(state)
            struck = struck - model
        }
    }

    fun isGpuOff(modelId: String): Boolean = _gpuOff.value.containsKey(modelId)

    /** "Try GPU again": the next load of [modelId] tries GPU first. A notice about it goes too. */
    fun retryGpu(modelId: String) = synchronized(lock) {
        val state = files.readState()
        GpuOffKeys.remove(state, modelId)
        GpuOffKeys.clearStrikes(state, modelId)
        struck = struck - modelId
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

    /**
     * What a stop inside native code means. On the GPU, a native crash turns GPU off at once, and so does a
     * stop Android kept no record of in a short step (load, close). A stop with no record in the middle of a
     * reply (which lasts minutes: Android 8-10 records nothing, so a swipe-away or a low-memory kill looks
     * the same) or a kill for memory counts once; a second in a row turns GPU off. Native crashes and memory
     * kills are told; a first unexplained stop isn't.
     */
    private fun settle(state: java.util.Properties, left: StepMarker) {
        val cause = runCatching { exits.cause(left.pid, left.at) }.getOrDefault(ExitCause.UNKNOWN)
        if (cause == ExitCause.NOT_THE_ENGINE) return
        val onGpu = left.backend == Accelerator.GPU
        val atOnce = onGpu && (cause == ExitCause.NATIVE_CRASH || (cause == ExitCause.UNKNOWN && left.phase != NativePhase.GENERATE))
        val strikes = if (onGpu && !atOnce) GpuOffKeys.strikes(state, left.model) + 1 else 0
        val offGpu = atOnce || strikes >= STRIKES_TO_TURN_OFF
        GpuOffKeys.clearStrikes(state, left.model)
        if (offGpu) {
            GpuOffKeys.put(state, left.model, GpuOff(left.phase, cause, left.at))
        } else if (strikes > 0) {
            GpuOffKeys.setStrikes(state, left.model, strikes)
        }
        if (offGpu || cause == ExitCause.NATIVE_CRASH || cause == ExitCause.MEMORY) {
            NoticeKeys.put(state, EngineStop(left.model, left.backend, left.phase, cause, left.at, offGpu))
        }
        files.saveState(state)
    }

    private companion object {
        /** Unexplained stops or memory kills on the GPU in a row that turn GPU off. */
        const val STRIKES_TO_TURN_OFF = 2
    }
}

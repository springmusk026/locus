package dev.locus.core.ondevice

import java.io.File
import java.util.Properties

/** A native step in progress, as [NativeCrashGuard] writes it before entering native code. */
internal class StepMarker(val model: String, val backend: Accelerator, val phase: NativePhase, val at: Long, val pid: Int)

/**
 * [NativeCrashGuard]'s two small files: the marker of the step in progress, and what survives a stop (GPU
 * turned off per model, the notice not yet dismissed). Java properties, each written beside its target and
 * moved over it, so a reader never sees half a file. Nothing here throws: a guard that crashes Locus would
 * defeat its purpose.
 */
internal class NativeGuardFiles(private val dir: File) {
    private val marker = File(dir, "native-step")
    private val stateFile = File(dir, "native-guard.properties")

    fun writeMarker(m: StepMarker) {
        val p = Properties().apply {
            setProperty(K_MODEL, m.model)
            setProperty(K_BACKEND, m.backend.name)
            setProperty(K_PHASE, m.phase.name)
            setProperty(K_AT, m.at.toString())
            setProperty(K_PID, m.pid.toString())
        }
        runCatching { write(marker, p) }
    }

    /** The marker, or null when there is none or it can't be read whole (then the step never began). */
    fun readMarker(): StepMarker? = read(marker)?.let { p ->
        val model = p.getProperty(K_MODEL)?.takeIf { it.isNotBlank() }
        val backend = enumOrNull<Accelerator>(p.getProperty(K_BACKEND))
        val phase = enumOrNull<NativePhase>(p.getProperty(K_PHASE))
        val at = p.getProperty(K_AT)?.toLongOrNull()
        val pid = p.getProperty(K_PID)?.toIntOrNull()
        if (model != null && backend != null && phase != null) stepOrNull(model, backend, phase, at, pid) else null
    }

    private fun stepOrNull(model: String, backend: Accelerator, phase: NativePhase, at: Long?, pid: Int?): StepMarker? =
        if (at != null && pid != null) StepMarker(model, backend, phase, at, pid) else null

    fun deleteMarker() {
        marker.delete()
    }

    fun readState(): Properties = read(stateFile) ?: Properties()

    fun saveState(state: Properties) {
        runCatching { write(stateFile, state) }
    }

    private fun read(file: File): Properties? =
        if (!file.isFile) null else runCatching { Properties().apply { file.inputStream().use(::load) } }.getOrNull()

    private fun write(file: File, p: Properties) {
        dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.outputStream().use { p.store(it, null) }
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    private companion object {
        const val K_MODEL = "model"
        const val K_BACKEND = "backend"
        const val K_PHASE = "phase"
        const val K_AT = "at"
        const val K_PID = "pid"
    }
}

internal inline fun <reified E : Enum<E>> enumOrNull(name: String?): E? = enumValues<E>().firstOrNull { it.name == name }

/** GPU turned off per model, as stored: `gpu-off.<field>.<model id>`. */
internal object GpuOffKeys {
    private const val PHASE = "gpu-off.phase."
    private const val CAUSE = "gpu-off.cause."
    private const val AT = "gpu-off.at."

    fun put(state: Properties, model: String, off: GpuOff) {
        state.setProperty(PHASE + model, off.phase.name)
        state.setProperty(CAUSE + model, off.cause.name)
        state.setProperty(AT + model, off.at.toString())
    }

    fun remove(state: Properties, model: String) {
        listOf(PHASE, CAUSE, AT).forEach { state.remove(it + model) }
    }

    private const val STRIKES = "gpu-strikes."

    fun strikes(state: Properties, model: String): Int = state.getProperty(STRIKES + model)?.toIntOrNull() ?: 0

    fun setStrikes(state: Properties, model: String, n: Int) {
        state.setProperty(STRIKES + model, n.toString())
    }

    fun clearStrikes(state: Properties, model: String) {
        state.remove(STRIKES + model)
    }

    /** Models with a stop counted. */
    fun struck(state: Properties): Set<String> =
        state.stringPropertyNames().filter { it.startsWith(STRIKES) }.map { it.removePrefix(STRIKES) }.toSet()

    fun all(state: Properties): Map<String, GpuOff> =
        state.stringPropertyNames().filter { it.startsWith(PHASE) }.mapNotNull { key ->
            val model = key.removePrefix(PHASE)
            val phase = enumOrNull<NativePhase>(state.getProperty(key)) ?: return@mapNotNull null
            val cause = enumOrNull<ExitCause>(state.getProperty(CAUSE + model)) ?: ExitCause.UNKNOWN
            model to GpuOff(phase, cause, state.getProperty(AT + model)?.toLongOrNull() ?: 0)
        }.toMap()
}

/** The notice not yet dismissed, as stored: `notice.<field>`. */
internal object NoticeKeys {
    private const val MODEL = "notice.model"
    private const val BACKEND = "notice.backend"
    private const val PHASE = "notice.phase"
    private const val CAUSE = "notice.cause"
    private const val AT = "notice.at"
    private const val GPU_OFF = "notice.gpuOff"

    fun put(state: Properties, stop: EngineStop) {
        state.setProperty(MODEL, stop.modelId)
        state.setProperty(BACKEND, stop.backend.name)
        state.setProperty(PHASE, stop.phase.name)
        state.setProperty(CAUSE, stop.cause.name)
        state.setProperty(AT, stop.at.toString())
        state.setProperty(GPU_OFF, stop.gpuTurnedOff.toString())
    }

    fun remove(state: Properties) {
        listOf(MODEL, BACKEND, PHASE, CAUSE, AT, GPU_OFF).forEach(state::remove)
    }

    fun read(state: Properties): EngineStop? {
        val model = state.getProperty(MODEL)
        val backend = enumOrNull<Accelerator>(state.getProperty(BACKEND))
        val phase = enumOrNull<NativePhase>(state.getProperty(PHASE))
        if (model == null || backend == null || phase == null) return null
        return EngineStop(
            modelId = model,
            backend = backend,
            phase = phase,
            cause = enumOrNull<ExitCause>(state.getProperty(CAUSE)) ?: ExitCause.UNKNOWN,
            at = state.getProperty(AT)?.toLongOrNull() ?: 0,
            gpuTurnedOff = state.getProperty(GPU_OFF).toBoolean(),
        )
    }
}

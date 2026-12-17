package dev.locus.core.ondevice

/** The compute backend an engine was actually created with. */
enum class Accelerator { GPU, CPU }

/**
 * An engine and the backend it really runs on. [gpuFailure] is set when GPU was tried first and failed;
 * [gpuSkipped] when GPU wasn't tried, because it stopped Locus before ([NativeCrashGuard]).
 */
data class LoadedBackend<E>(val engine: E, val backend: Accelerator, val gpuFailure: String?, val gpuSkipped: Boolean = false)

/** Both backends failed. The message carries both reasons so the user sees why. */
class BackendLoadException(val gpuReason: String, val cpuReason: String, cause: Throwable) :
    Exception("GPU: $gpuReason; CPU: $cpuReason", cause)

/**
 * Tries GPU, then CPU (only CPU with skipGpu), and reports which one worked. The backend is taken from the call that
 * succeeded, never assumed: if GPU creation throws, the result says CPU and keeps GPU's reason.
 * [create] must fully initialise the engine (and free it if initialisation fails) so a GPU that
 * fails late is still caught here.
 */
object BackendLoader {

    fun <E> load(skipGpu: Boolean = false, create: (Accelerator) -> E): LoadedBackend<E> =
        if (skipGpu) cpuOnly(create) else gpuFirst(create)

    private fun <E> gpuFirst(create: (Accelerator) -> E): LoadedBackend<E> {
        val gpuError = try {
            return LoadedBackend(create(Accelerator.GPU), Accelerator.GPU, gpuFailure = null)
        } catch (e: Throwable) {
            rethrowFatal(e)
            e
        }
        val gpuReason = reason(gpuError)
        return try {
            LoadedBackend(create(Accelerator.CPU), Accelerator.CPU, gpuFailure = gpuReason)
        } catch (e: Throwable) {
            rethrowFatal(e)
            throw BackendLoadException(gpuReason, reason(e), e)
        }
    }

    private fun <E> cpuOnly(create: (Accelerator) -> E): LoadedBackend<E> = try {
        LoadedBackend(create(Accelerator.CPU), Accelerator.CPU, gpuFailure = null, gpuSkipped = true)
    } catch (e: Throwable) {
        rethrowFatal(e)
        throw BackendLoadException(GPU_SKIPPED, reason(e), e)
    }

    /**
     * Cancellation and VM errors (out of memory) are not a reason to try another backend. Other
     * errors are: a missing GPU library shows up as an [UnsatisfiedLinkError], not an exception.
     */
    private fun rethrowFatal(e: Throwable) {
        if (e is kotlinx.coroutines.CancellationException || e is VirtualMachineError) throw e
    }

    /** A short, single-line reason from an exception: its first non-blank message line, trimmed. */
    fun reason(t: Throwable, max: Int = MAX_REASON): String {
        val line = t.message?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }
            ?: t::class.simpleName
            ?: "unknown error"
        return if (line.length <= max) line else line.take(max - 1).trimEnd() + "…"
    }

    const val MAX_REASON = 120

    /** GPU's part of a [BackendLoadException] when it wasn't tried. */
    const val GPU_SKIPPED = "not tried (it stopped Locus before)"
}

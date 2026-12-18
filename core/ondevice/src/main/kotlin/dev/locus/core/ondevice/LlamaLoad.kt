package dev.locus.core.ondevice

import dev.locus.core.llm.LlmException
import dev.locus.core.ondevice.gguf.GgufErrors
import dev.locus.core.ondevice.gguf.GgufModel
import dev.locus.core.ondevice.gguf.LlamaNativeException
import java.util.concurrent.ConcurrentHashMap

/**
 * One native step of loading a GGUF model (llama.cpp's init, then the model's load), pure so it's unit-tested on
 * the JVM (#588). Whatever it throws, the engine's status is settled with [step]'s `onFailed` and the agent gets an
 * [LlmException]: before, only some failures were caught and the rest left the status at "Loading".
 */
internal object LlamaLoad {
    @Suppress("TooGenericExceptionCaught")
    fun <T> step(onFailed: (String) -> Unit, mapError: (Throwable) -> LlmException, block: () -> T): T = try {
        block()
    } catch (e: Throwable) {
        // Deliberately everything: the status must settle whatever the native side throws.
        // An Error (out of memory, a missing library) still leaves the status settled; it's rethrown as it is.
        val mapped = if (e is Exception || e is UnsatisfiedLinkError) mapError(e) else null
        onFailed(BackendLoader.reason(e, REASON_CHARS))
        throw mapped ?: e
    }

    /** llama.cpp's init failed: its library didn't load, or a backend didn't start. */
    fun initError(e: Throwable): LlmException = when (e) {
        is UnsatisfiedLinkError -> LlmException("llama.cpp couldn't start on this device (${e.message?.take(DETAIL_CHARS)}).", cause = e)
        else -> LlmException("llama.cpp couldn't start on this device (${e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim()?.take(DETAIL_CHARS)}).", cause = e)
    }

    /** The model's load failed: llama.cpp's own reasons ([GgufErrors.load]), or anything else as a plain failure. */
    fun loadError(model: GgufModel, e: Throwable): LlmException =
        if (e is LlamaNativeException) GgufErrors.load(model, e) else LlmException("Couldn't load ${model.name} (${e.message?.take(DETAIL_CHARS)}).", cause = e)

    private const val REASON_CHARS = 200
    private const val DETAIL_CHARS = 120
}

/**
 * The models being deleted ([OnDeviceEngines.deleteModel]): a load of one of them is refused meanwhile (#588). The
 * engine checks after it shows the model as loading, and a delete marks the model before it reads that status, so
 * either the delete sees the load (and refuses, as for a reply) or the load sees the delete (and is refused).
 */
internal class DeletingModels {
    /** How many deletes of each model are running: two at once mustn't let a load in when the first ends. */
    private val ids = ConcurrentHashMap<String, Int>()

    /** Throws when [modelId] is being deleted, after [settle] puts the engine's status back. */
    fun refuseLoad(modelId: String, settle: () -> Unit) {
        if (!ids.containsKey(modelId)) return
        settle()
        throw LlmException("This model is being deleted. Pick another model for this chat.")
    }

    suspend fun <T> during(modelId: String, block: suspend () -> T): T {
        ids.merge(modelId, 1, Int::plus)
        try {
            return block()
        } finally {
            ids.computeIfPresent(modelId) { _, n -> (n - 1).takeIf { it > 0 } }
        }
    }
}

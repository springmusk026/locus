package dev.locus.core.ondevice.gguf

import dev.locus.core.ondevice.DeviceMemory
import dev.locus.core.ondevice.MemoryGate
import dev.locus.core.ondevice.PlayMemoryLimits

/**
 * How much memory a GGUF model needs at a given context, and the context Locus gives it.
 *
 * - **Weights**: the file. llama.cpp memory-maps it (`LLAMA_LOAD_MODE_MMAP`), but at the pinned tag (b12066)
 *   ggml-cpu's repack.cpp copies the matmul weights of type Q4_0, Q4_K, Q5_K, Q6_K, Q8_0, IQ4_NL, Q2_K and MXFP4
 *   into its CPU_REPACK buffer on any arm64 CPU with NEON and dotprod (every phone this matters for).
 *   `llama_model_params.use_extra_bufts` defaults to true and locus_llama.cpp leaves it, so almost all the
 *   weights end up in anonymous memory, which Android can't drop and re-read under pressure, and which Google
 *   Play's memory vital counts ([anonymousEstimate]). Only what isn't repacked stays file-backed.
 * - **KV cache**: `2 × n_layer × n_ctx × n_embd_k_gqa × 2 bytes` for F16, llama.cpp's default cache type
 *   (written here as `layers × context × kv_heads × (key_length + value_length) × 2`). Models with
 *   per-layer head counts or a sliding window use less, so this overcounts, the safe direction: Gemma 3 4B
 *   at 8K is 1088 MiB by the formula, while llama.cpp logs 160 + 174 = 334 MiB with its sliding-window
 *   cache (github.com/ggml-org/llama.cpp/issues/15387). The formula matches llama.cpp for full-attention
 *   models: Qwen1.5-14B at 32768 logs "KV self size = 25600.00 MiB" (issue 9241).
 * - **Compute buffers and runtime**: a fixed [OVERHEAD_BYTES] plus [OVERHEAD_SHARE] of the weights, a
 *   deliberately round figure: llama.cpp's CPU compute buffer for a 512-token batch is a few hundred MB
 *   on 1–8B models (it logs the exact size at load).
 *
 * The context is the largest of [CONTEXTS] the model was trained for whose total stays within
 * [BUDGET_SHARE] of the phone's memory, and, among those, whose anonymous memory stays within Play's
 * background limit for the phone ([PlayMemoryLimits]) when one of them can. Agent chats on small windows get a
 * compact system prompt (PromptBudget), so 16K is the target, as for LiteRT-LM.
 */
object GgufMemory {
    val CONTEXTS = listOf(16_384, 8_192, 4_096)
    const val MIN_CONTEXT = 2_048
    const val OVERHEAD_BYTES = 300L * 1024 * 1024
    const val OVERHEAD_SHARE = 0.05
    /** Android, the launcher and other apps keep running: a model should leave a third of the memory to them. */
    const val BUDGET_SHARE = 0.65

    /**
     * The share of the file that llama.cpp's CPU repack copies into anonymous memory: all of it, since the
     * repacked types (Q4_0, Q4_K, Q5_K, Q6_K, Q8_0, IQ4_NL, Q2_K, MXFP4) are nearly every byte of a quantised
     * model, and the safe direction is to overcount. See the class KDoc.
     */
    const val REPACKED_SHARE = 1.0

    /**
     * Locus's own anonymous memory with no model loaded: 250 MiB, a stand-in. procstats on the owner's Galaxy S25
     * Ultra showed 155–424 MB total RSS for Locus without a model (2026-12-22); anonymous memory is a part of that.
     * To be replaced by a measured figure.
     */
    const val APP_ANON_BYTES = 250L * 1024 * 1024

    /**
     * KV cache bytes per token assumed while a model's header hasn't been read (or couldn't be): 160 KiB.
     * F16 KV per token is `2 × n_layer × n_embd_k_gqa × 2 bytes`, and modern GQA models cluster at
     * 100–160 KiB: Llama 3 8B 32 × 1024 × 4 = 128 KiB, Qwen3 4B/8B 36 × 1024 × 4 = 144 KiB, Qwen3 14B
     * 40 × 1024 × 4 = 160 KiB, Llama 3.2 3B 112 KiB, Gemma 3 1B 26 KiB. Old full-attention models are
     * under-counted (Phi-3 mini is 384 KiB); the header read replaces this figure when it succeeds.
     */
    const val FALLBACK_KV_BYTES_PER_TOKEN = 160L * 1024

    /** Bytes of KV cache per token of context, or null when the header doesn't give the shape. */
    fun kvBytesPerToken(layers: Int?, kvHeads: Int?, keyLength: Int?, valueLength: Int?): Long? {
        if (layers == null || kvHeads == null || keyLength == null || valueLength == null) return null
        if (layers <= 0 || kvHeads <= 0 || keyLength <= 0 || valueLength <= 0) return null
        return layers.toLong() * kvHeads * (keyLength + valueLength) * 2
    }

    fun estimate(fileBytes: Long, kvPerToken: Long?, context: Int): Long =
        fileBytes + (kvPerToken ?: 0) * context + OVERHEAD_BYTES + (fileBytes * OVERHEAD_SHARE).toLong()

    /**
     * The anonymous memory (RSS + swap, what Google Play's memory vital counts) of Locus with this model loaded at
     * [context]: the repacked weights ([REPACKED_SHARE] of the file), the KV cache, the compute overhead as in
     * [estimate], and Locus itself ([APP_ANON_BYTES]).
     */
    fun anonymousEstimate(fileBytes: Long, kvPerToken: Long?, context: Int): Long =
        (fileBytes * REPACKED_SHARE).toLong() + (kvPerToken ?: 0) * context + OVERHEAD_BYTES + (fileBytes * OVERHEAD_SHARE).toLong() +
            APP_ANON_BYTES

    /**
     * The context for a model trained on [trained] tokens (null: unknown, taken as 4K), on a phone with
     * [memory]. Unknown memory (0) never shrinks it.
     *
     * First the [BUDGET_SHARE] rule. Then, among the contexts that pass it, the largest whose [anonymousEstimate]
     * is within Play's background limit for this phone ([PlayMemoryLimits]), so a screen-off run stays under it.
     * When none is (the weights alone are too big), the first rule's choice stands: a shorter context wouldn't make
     * the model fit, and would only cost the user. A phone outside Play's tiers keeps the first rule's choice.
     */
    fun chooseContext(trained: Int?, fileBytes: Long, kvPerToken: Long?, memory: DeviceMemory): Int {
        val cap = (trained ?: 4_096).coerceAtLeast(MIN_CONTEXT)
        val candidates = CONTEXTS.map { minOf(it, cap) }.distinct()
        val total = memory.totalBytes
        if (total <= 0) return candidates.first()
        val passing = candidates.filter { estimate(fileBytes, kvPerToken, it) <= total * BUDGET_SHARE }
        val ceiling = PlayMemoryLimits.forTotal(total)?.backgroundBytes
        return when {
            passing.isEmpty() -> candidates.last()
            ceiling == null -> passing.first()
            else -> passing.firstOrNull { anonymousEstimate(fileBytes, kvPerToken, it) <= ceiling } ?: passing.first()
        }
    }

    /**
     * The note that this model at [context] goes over Play's background limit for this phone, or null when it stays
     * within it, the phone has no limit, or its memory is unknown. A note, never a block.
     */
    fun backgroundWarning(fileBytes: Long, kvPerToken: Long?, context: Int, memory: DeviceMemory): BackgroundMemoryWarning? {
        val ceiling = PlayMemoryLimits.forTotal(memory.totalBytes)?.backgroundBytes ?: return null
        val anonymous = anonymousEstimate(fileBytes, kvPerToken, context)
        return if (anonymous > ceiling) BackgroundMemoryWarning(anonymous, ceiling) else null
    }

    /** What the phone can't give this model, as the sentence shown before loading; null when it fits. */
    fun warning(name: String, needBytes: Long, memory: DeviceMemory): String? = when {
        memory.totalBytes <= 0 -> null
        needBytes > memory.totalBytes ->
            "$name needs about ${MemoryGate.gb(needBytes / MemoryGate.GIB)} GB of memory and this phone has " +
                "${MemoryGate.gb(memory.totalBytes / MemoryGate.GIB)} GB. Android would stop Locus while loading it. Pick a smaller model or quantisation."
        needBytes > memory.totalBytes * BUDGET_SHARE || memory.lowMemory ->
            "$name needs about ${MemoryGate.gb(needBytes / MemoryGate.GIB)} GB of this phone's ${MemoryGate.gb(memory.totalBytes / MemoryGate.GIB)} GB. " +
                "It may be slow, or Android may stop Locus to free memory. Close other apps first."
        else -> null
    }

    /** Whether the model can't possibly fit: loading would only get Locus killed. */
    fun tooLarge(needBytes: Long, memory: DeviceMemory): Boolean = memory.totalBytes > 0 && needBytes > memory.totalBytes
}

/**
 * A GGUF model whose anonymous memory ([GgufMemory.anonymousEstimate], [anonymousBytes]) is above Google Play's
 * background limit for this phone ([ceilingBytes], [PlayMemoryLimits]). The screens word it in the app's language;
 * [english] is for logs. Loading goes ahead.
 */
data class BackgroundMemoryWarning(val anonymousBytes: Long, val ceilingBytes: Long) {
    fun english(): String =
        "This model uses about ${MemoryGate.gb(anonymousBytes / MemoryGate.GIB)} GB that Android can't reclaim; Google Play expects apps on this " +
            "phone to use under ${limitGb(ceilingBytes)} GB while running in the background. Screen-off and scheduled runs with it may be " +
            "stopped by Android. A smaller model or quantisation stays within it."

    companion object {
        /** "1.75", "1.5", "2": a Play limit in GB (1024 MB) with up to two decimals, as Play writes them. */
        fun limitGb(bytes: Long): String =
            java.math.BigDecimal(bytes / MemoryGate.GIB).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    }
}

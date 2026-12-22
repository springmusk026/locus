package dev.locus.core.ondevice.gguf

import dev.locus.core.ondevice.DeviceMemory
import dev.locus.core.ondevice.MemoryGate
import dev.locus.core.ondevice.PlayMemoryLimits

/**
 * How much memory a GGUF model needs at a given context, and the context Locus gives it.
 *
 * - **Weights**: the file. llama.cpp memory-maps it (`LLAMA_LOAD_MODE_MMAP`), but at the pinned tag (b12066)
 *   ggml-cpu's repack.cpp (`ggml_repack_get_optimal_repack_type`) copies the weights of type Q4_0, Q4_K, Q5_K,
 *   Q6_K, Q8_0, IQ4_NL, MXFP4 and Q1_0 into its CPU_REPACK buffer on arm64 with NEON and dotprod or i8mm (every
 *   phone this matters for). `llama_model_params.use_extra_bufts` defaults to true and locus_llama.cpp leaves it,
 *   so those weights end up in anonymous memory, which Android can't drop and re-read under pressure, and which
 *   Google Play's memory vital counts ([anonymousEstimate]). Other types stay in the file-backed mapping: on arm64
 *   Q2_K (repacked only on AVX512 and RISC-V), Q3_K, Q4_1, Q5_0, Q5_1, the IQ1/IQ2/IQ3 types, IQ4_XS, TQ, F16,
 *   BF16 and F32. [repackedShare] turns a file's quantisation into the share that is repacked. Mapped weights are
 *   not counted by Play's metric, but they are still resident memory (Android 17/18's memory limits count resident
 *   file cache too, #772), so [estimate] and the [BUDGET_SHARE] rule count the whole file whatever the quantisation.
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
     * The share of a file of quantisation [quant] (`GgufQuant.name`'s or a file name's spelling, any case) that
     * llama.cpp's CPU repack copies into anonymous memory on arm64 (the class KDoc has the types):
     *
     * - 0 for files whose bulk type isn't repacked (mapped: not counted by Play's metric, still counted by [estimate]): F16, BF16, F32, Q4_1, Q5_0, Q5_1, IQ1_*, IQ2_*, IQ3_*, IQ4_XS, TQ*;
     * - 0.5 for Q2_K* and Q3_K*: these mixes keep some tensors (attention output, FFN down) in Q4_K, Q5_K or Q6_K,
     *   which are repacked. 0.5 is an estimate, not measured;
     * - 1 for every other type (Q4_0, Q4_K*, Q5_K*, Q6_K, Q8_0, IQ4_NL, MXFP4, Q1_0, and anything this list doesn't
     *   know) and for an unknown quantisation: overcounting is the safe side.
     */
    fun repackedShare(quant: String?): Double {
        val q = quant?.trim()?.uppercase() ?: return 1.0
        return when {
            q in NOT_REPACKED || NOT_REPACKED_PREFIXES.any(q::startsWith) -> 0.0
            q.startsWith("Q2_K") || q.startsWith("Q3_K") -> PARTLY_REPACKED
            else -> 1.0
        }
    }

    /** Q2_K and Q3_K mixes: an estimate, not measured ([repackedShare]). */
    private const val PARTLY_REPACKED = 0.5
    private val NOT_REPACKED = setOf("F16", "BF16", "F32", "Q4_1", "Q5_0", "Q5_1", "IQ4_XS")
    private val NOT_REPACKED_PREFIXES = listOf("IQ1_", "IQ2_", "IQ3_", "TQ")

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

    /** All the memory the model takes at [context]: the whole file (mapped or repacked), the KV cache and the overhead. */
    fun estimate(fileBytes: Long, kvPerToken: Long?, context: Int): Long =
        fileBytes + (kvPerToken ?: 0) * context + OVERHEAD_BYTES + (fileBytes * OVERHEAD_SHARE).toLong()

    /**
     * The anonymous memory (RSS + swap, what Google Play's memory vital counts) of Locus with this model loaded at
     * [context]: the repacked weights ([repackedShare] of the file, by its quantisation [quant]), the KV cache, the
     * compute overhead as in [estimate], and Locus itself ([APP_ANON_BYTES]).
     */
    fun anonymousEstimate(fileBytes: Long, quant: String?, kvPerToken: Long?, context: Int): Long =
        (fileBytes * repackedShare(quant)).toLong() + (kvPerToken ?: 0) * context + OVERHEAD_BYTES + (fileBytes * OVERHEAD_SHARE).toLong() +
            APP_ANON_BYTES

    /**
     * The context for a model trained on [trained] tokens (null: unknown, taken as 4K), on a phone with
     * [memory]. Unknown memory (0) never shrinks it.
     *
     * First the [BUDGET_SHARE] rule. Then, among the contexts that pass it, the largest whose [anonymousEstimate]
     * is within Play's background limit for this phone ([PlayMemoryLimits]), so a screen-off run stays under it.
     * When none is (the weights alone are too big), the first rule's choice stands: a shorter context wouldn't make
     * the model fit, and would only cost the user. A phone outside Play's tiers keeps the first rule's choice.
     * [quant] is the file's quantisation ([repackedShare]); every screen and the import pass the same one, so they
     * agree on the context for a file.
     */
    fun chooseContext(trained: Int?, fileBytes: Long, kvPerToken: Long?, memory: DeviceMemory, quant: String?): Int {
        val cap = (trained ?: 4_096).coerceAtLeast(MIN_CONTEXT)
        val candidates = CONTEXTS.map { minOf(it, cap) }.distinct()
        val total = memory.totalBytes
        if (total <= 0) return candidates.first()
        val passing = candidates.filter { estimate(fileBytes, kvPerToken, it) <= total * BUDGET_SHARE }
        val ceiling = PlayMemoryLimits.forTotal(total)?.backgroundBytes
        return when {
            passing.isEmpty() -> candidates.last()
            ceiling == null -> passing.first()
            else -> passing.firstOrNull { anonymousEstimate(fileBytes, quant, kvPerToken, it) <= ceiling } ?: passing.first()
        }
    }

    /**
     * The note that this model at [context] goes over Play's background limit for this phone, or null when it stays
     * within it, the phone has no limit, or its memory is unknown. A note, never a block.
     */
    fun backgroundWarning(fileBytes: Long, quant: String?, kvPerToken: Long?, context: Int, memory: DeviceMemory): BackgroundMemoryWarning? =
        overBackgroundLimit(anonymousEstimate(fileBytes, quant, kvPerToken, context), memory)

    /** [backgroundWarning] for an [anonymousEstimate] already made. */
    fun overBackgroundLimit(anonymousBytes: Long, memory: DeviceMemory): BackgroundMemoryWarning? {
        val ceiling = PlayMemoryLimits.forTotal(memory.totalBytes)?.backgroundBytes ?: return null
        return if (anonymousBytes > ceiling) BackgroundMemoryWarning(anonymousBytes, ceiling) else null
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
 * background limit for this phone ([ceilingBytes], [PlayMemoryLimits]). The screens word it in the app's language
 * with [usesGb] and [limitGb]; [english] is what the load logs. Loading goes ahead.
 */
data class BackgroundMemoryWarning(val anonymousBytes: Long, val ceilingBytes: Long) {
    /** "2.6": the model's anonymous memory in GB, as the neighbouring memory warnings write it ([MemoryGate.gb]). */
    val usesGb: String get() = MemoryGate.gb(anonymousBytes / MemoryGate.GIB)

    /** "1.75": Play's limit. */
    val limitGb: String get() = limitGb(ceilingBytes)

    fun english(): String =
        "This model uses about $usesGb GB that Android can't free up. In the background, apps on this phone should stay under $limitGb GB, " +
            "so Android may stop screen-off and scheduled runs that use it. A smaller model or quantisation is safer."

    companion object {
        /** "1.75", "1.5", "2": a Play limit in GB (1024 MB) with up to two decimals, as Play writes them. */
        fun limitGb(bytes: Long): String =
            java.math.BigDecimal(bytes / MemoryGate.GIB).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    }
}

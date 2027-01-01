package dev.locus.core.llm

import java.util.Locale

/** How many tokens sound is, and what they cost, where a vendor's docs say (read 2027-01-01; docs/design/audio-files.md, "Cost"). */
object SoundPrices {
    private const val MS_PER_MINUTE = 60_000L
    private const val ASTRA = "gpt-6.3-astra"

    /**
     * A minute's tokens: GPT-6.3 Astra, "about 600 tokens in the context window", which cost twice the input price ("count 1,200
     * input tokens per minute. That figure already includes the 2× audio multiplier"); Gemini, 32 tokens a second.
     */
    private const val ASTRA_TOKENS_PER_MINUTE = 600
    private const val ASTRA_MULTIPLIER = 2.0
    private const val GEMINI_TOKENS_PER_MINUTE = 1_920

    /** The input tokens [durationMs] of sound is for [modelId], at its price for sound, or null when its provider doesn't say. */
    fun inputTokens(modelId: String, durationMs: Long): Long? {
        val id = modelId.trim().lowercase(Locale.ROOT).substringAfterLast('/')
        val perMinute = when {
            id.startsWith(ASTRA) -> ASTRA_TOKENS_PER_MINUTE
            id.startsWith("gemini-") -> GEMINI_TOKENS_PER_MINUTE
            else -> return null
        }
        return durationMs * perMinute / MS_PER_MINUTE
    }

    /** [model]'s entry with GPT-6.3 Astra's price of sound on OpenAI's own API, where the catalogue lists none. */
    internal fun priced(model: CatalogModel, baseUrl: String, modelId: String): CatalogModel {
        val price = model.price?.takeIf { it.inputAudio == null && modelId.startsWith(ASTRA) && AudioInput.host(baseUrl) == AudioInput.OPENAI_HOST }
        return if (price == null) model else model.copy(price = price.copy(inputAudio = price.input * ASTRA_MULTIPLIER))
    }
}

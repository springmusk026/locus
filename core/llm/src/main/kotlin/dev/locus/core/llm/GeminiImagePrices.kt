package dev.locus.core.llm

/**
 * What Google's image models charge for the tokens of a picture, in US dollars per million (docs/design/cost.md, "Pictures
 * in a reply"): more than for text, and models.dev lists only the price of text. From
 * https://aistudio.google.com/docs/pricing, read 2027-01-01. Only for the Gemini API itself: a gateway sets its own prices.
 */
internal object GeminiImagePrices {
    private val PER_MILLION = mapOf(
        "gemini-nano-banana-3" to 30.0,
        "gemini-nano-banana-2.1" to 30.0,
        "gemini-3.1-flash-image" to 60.0,
        "gemini-3.1-flash-lite-image" to 30.0,
        "gemini-3-pro-image" to 120.0,
        "gemini-2.5-flash-image" to 30.0,
    )

    /** [model]'s entry with the price of pictures, when [modelId] at [baseUrl] is one of these models or its preview. */
    fun priced(model: CatalogModel, baseUrl: String, modelId: String): CatalogModel {
        val pictures = PER_MILLION[modelId.removeSuffix("-preview")]?.takeIf { GeminiCacheWrites.onGeminiApi(baseUrl) }
        return if (pictures == null) model else model.copy(price = model.price?.copy(imageOutput = pictures))
    }
}

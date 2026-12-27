package dev.locus.core.model

/**
 * A model choice that is a router rather than a model: OpenRouter's `openrouter/auto` and its siblings
 * (`openrouter/auto-code`, …) pick a model for each request, and "The `model` field in each response tells you
 * which model answered" (https://openrouter.ai/docs/guides/routing/routers/auto-router, read 2026-12-25). It bills
 * at that model's rate, so the reply, its price and Insights go by the model that answered.
 *
 * OpenRouter's Jev Router has an id of its own, `typesafe/jev-router`, and "The response `model` field reports the
 * model that served the request" (https://openrouter.ai/docs/guides/routing/routers/jev-router, read 2026-12-25).
 *
 * An OpenRouter preset as the model (`@preset/email-copywriter`) names none either: the preset's settings do. After a
 * model (`openai/gpt-4@preset/email-copywriter`) it only adds settings, and the model is the one before it
 * (https://openrouter.ai/docs/guides/features/presets, read 2026-12-27).
 */
object ModelRouter {
    /** Whether [model] is a router's id (or a bare preset's) alone. A label naming the provider too ("openrouter/auto (OpenRouter)") isn't one. */
    fun isRouter(model: String?): Boolean = model != null && ID.matches(model.trim())

    /**
     * The model a reply to [requested] names in [answered], when a router chose it; null when [requested] is an ordinary
     * model, or the reply names none, the router itself, or another router's id (OpenRouter's own test models answer so).
     */
    fun chosen(requested: String, answered: String?): String? =
        answered?.trim()?.takeIf { isRouter(requested) && it.isNotEmpty() && !isRouter(it) }

    /** [model] without the preset named after it; a bare preset stays as it is. */
    fun withoutPreset(model: String): String = model.substringBefore("@preset/").ifEmpty { model }

    private val ID = Regex("""openrouter/[^\s()]+|@preset/[^\s()]+|typesafe/jev-router""", RegexOption.IGNORE_CASE)
}

/**
 * The router that chose this reply's [ReplyInfo.model], when one did. It's stored where a backup's original model is
 * ([ReplyInfo.fallbackFrom], which needs no new column), but as the router's bare id; a backup's always names its
 * provider too, so the two can't be mistaken for each other.
 */
val ReplyInfo.router: String? get() = fallbackFrom?.takeIf(ModelRouter::isRouter)

/**
 * The model asked for when the provider answered with another one by itself. Like a router's, it's stored in
 * [ReplyInfo.fallbackFrom] as the bare id, while a backup's label names the provider ([FallbackChain.label]).
 */
val ReplyInfo.switchedFrom: String? get() = fallbackFrom?.takeIf { !ModelRouter.isRouter(it) && !it.endsWith(")") }

/** The model the chat asked for: a router, or the one the provider switched away from, else [ReplyInfo.model]. */
val ReplyInfo.askedModel: String? get() = router ?: switchedFrom ?: model

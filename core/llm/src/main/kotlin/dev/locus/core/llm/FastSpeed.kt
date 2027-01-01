package dev.locus.core.llm

import dev.locus.core.model.FastMode
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RequestFieldRules
import kotlinx.serialization.json.JsonObject

/**
 * Asking for fast mode ([FastMode], docs/design/cost.md, "Fast mode"). A request the provider won't run fast (no room left
 * in fast mode's own rate limit, no access, a model without it) goes once more at the normal speed, and the provider's
 * requests stay there for half an hour ([RejectedFields]): "Requests at different speeds do not share cached prefixes"
 * (https://platform.claude.com/docs/en/build-with-claude/fast-mode, read 2027-01-01), so going back and forth would pay for
 * the whole chat each time.
 */
internal object FastSpeed {
    private val NAMED = Regex("""\b(speed|service_tier|fast[ -]mode|priority processing)\b""", RegexOption.IGNORE_CASE)

    /** Whether a request of [config] asks for it: turned on, not just refused, and no speed of the user's own among the [added] fields. */
    fun sent(config: ProviderConfig, added: JsonObject): Boolean =
        FastMode.asked(config) && added.keys.none { RequestFieldRules.yields(config.format, it) } && !RejectedFields.refused(config, RejectedFields.Field.FAST)

    /** Whether a 400 or 422 [body] refuses fast mode; the next requests then go without it. */
    fun refuses(config: ProviderConfig, body: String): Boolean =
        FieldRefusal.refuses(body, values = true) { NAMED.containsMatchIn(it) }.also { if (it) rest(config) }

    /** The next requests of [config] go at the normal speed. */
    fun rest(config: ProviderConfig) = RejectedFields.reject(config, RejectedFields.Field.FAST)
}

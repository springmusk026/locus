package dev.locus.core.agent.tools

import dev.locus.core.agent.ToolException
import dev.locus.core.model.FieldProblem
import dev.locus.core.model.ProviderDraftApi
import dev.locus.core.model.ProviderDrafts
import dev.locus.core.model.RequestFields
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The request fields a provider draft suggests ([ProviderDraftTool], #898). They are only a suggestion: the review sheet
 * shows each with its value, and nothing is sent before the user approves.
 */
internal object DraftFields {
    /** The `fields` argument as an object; nothing given is none. */
    fun of(argument: JsonElement?): JsonObject = when (argument) {
        null, is JsonNull -> JsonObject(emptyMap())
        is JsonObject -> argument
        else -> throw ToolException("fields must be an object of field names to JSON values.")
    }

    /** Every name and value in [e], for the check that none looks like a key. */
    fun texts(e: JsonElement): List<String> = when (e) {
        is JsonObject -> e.flatMap { (k, v) -> listOf(k) + texts(v) }
        is JsonArray -> e.flatMap(::texts)
        is JsonPrimitive -> listOf(e.content)
    }

    /** Why [fields] can't be drafted for [api], for the model to read, or null. */
    fun problem(fields: JsonObject, api: ProviderDraftApi): String? {
        val credential = names(fields).firstOrNull(ProviderDraftTool.KEY_NAME::containsMatchIn)
        val problem = RequestFields.check(fields, api.format)
        return when {
            // Before the credential check: `max_tokens` is Locus's, not a token.
            problem is FieldProblem.Owned -> "The field “${problem.path}” can't be added: Locus sets it itself. Leave it out."
            problem is FieldProblem.NeedsObject -> "The field “${problem.name}” must be an object, since Locus adds to it."
            problem is FieldProblem.Duplicate -> "The field “${problem.name}” is there twice."
            problem != null || fields.size > ProviderDrafts.MAX_FIELDS || fields.toString().length > RequestFields.MAX_LENGTH ->
                "Too many fields: at most ${ProviderDrafts.MAX_FIELDS}, ${RequestFields.MAX_LENGTH} characters and ${RequestFields.MAX_DEPTH} levels."
            credential != null -> "“$credential” looks like a credential, so it can't be drafted: the user adds keys in Settings → Models and network when reviewing."
            else -> null
        }
    }

    private fun names(e: JsonElement): List<String> = when (e) {
        is JsonObject -> e.flatMap { (k, v) -> listOf(k) + names(v) }
        is JsonArray -> e.flatMap(::names)
        else -> emptyList()
    }
}

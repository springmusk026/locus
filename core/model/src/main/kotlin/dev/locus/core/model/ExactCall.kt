package dev.locus.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * One connector call as a remembered approval holds it ([ApprovalScopeKind.VALUE]): the tool as the user approved it and
 * every argument. A rule covers a call only when all of it is the same, letter for letter
 * (docs/design/remembered-approvals.md, "A connector call with exactly these values").
 */
@Serializable
data class ExactCall(
    val connector: String,
    /** What the connector was when the rule was made: a digest of its address, sign-in and command. */
    val server: String,
    val tool: String,
    /** The pinned definition's hash ([McpToolPin.hash]). */
    val definition: String,
    /** The arguments, with their keys sorted. */
    val arguments: JsonObject,
) {
    /** The rule's value: two calls are the same one when this is. */
    val value: String get() = Json.encodeToString(serializer(), this)

    companion object {
        fun read(value: String): ExactCall? = runCatching { Json.decodeFromString(serializer(), value) }.getOrNull()
    }
}

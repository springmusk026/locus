package dev.locus.core.data.backup

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProjectPolicy
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * A backup's `settings.json` as this version can read it (docs/design/backup.md, "Permissions in a backup"). A setting
 * it doesn't know, or a value it can't read, is left out and [unknown] says so: the rest still restores. In what grants
 * a permission ([PERMISSIONS]) a detail it doesn't know leaves the whole item out, since the detail may be a limit; of a
 * project's permissions, what blocks or asks is kept, and of a list of connectors that can't be read in full, what can.
 */
internal class BackedUpSettings private constructor(val settings: AppSettings, val unknown: Boolean) {
    companion object {
        /** The fields that let Locus do more, or keep it from doing something, without the user being asked. */
        val PERMISSIONS = setOf(
            "toolPolicies", "reviewerMode", "reviewerModeBeforeAuto", "reviewerApprovesOutward", "projectPolicies", "projectRemotes", "customAgents", "agentInstructions",
            "automationEnabled", "automationCallers", "automationSigners", "telegramRemote", "rememberedApprovals", "mcpToolPins",
            "connectedFolders", "projectRules", "memoryApproval", "network",
        )

        /** As the settings store reads and writes its file (core/datastore's JsonSerializer). */
        private val LENIENT = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val STRICT = Json

        /** [settings] as the store writes them. */
        fun json(settings: AppSettings): String = LENIENT.encodeToString(AppSettings.serializer(), settings)

        /** The settings in [text], or null when it isn't a settings file at all. */
        fun read(text: String): BackedUpSettings? {
            val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            val all = AppSettings.serializer().descriptor
            val types = (0 until all.elementsCount).associate { all.getElementName(it) to all.getElementDescriptor(it) }
            val kept = root.mapNotNull { (key, value) -> types[key]?.let { readable(key, it, value) }?.let { key to it } }.toMap()
            return BackedUpSettings(LENIENT.decodeFromJsonElement(JsonObject(kept)), unknown = kept != root)
        }

        /** [value], the setting [key], without what can't be read; null when nothing of it can. */
        private fun readable(key: String, type: SerialDescriptor, value: JsonElement): JsonElement? {
            val format = if (key in PERMISSIONS) STRICT else LENIENT
            val reads = { part: JsonElement -> runCatching { format.decodeFromJsonElement<AppSettings>(JsonObject(mapOf(key to part))) }.isSuccess }
            return when (key) {
                "projectPolicies" -> (value as? JsonObject)?.let(::projects)
                in PERMISSIONS -> items(type, value, reads)
                else -> parts(value, reads)
            }
        }

        /** [value] without the entries of a list or a map that hold something unknown, each of them whole. */
        private fun items(type: SerialDescriptor, value: JsonElement, reads: (JsonElement) -> Boolean): JsonElement? = when {
            reads(value) -> value
            type.kind == StructureKind.MAP && value is JsonObject ->
                JsonObject(value.mapNotNull { (k, v) -> items(type.getElementDescriptor(1), v) { reads(JsonObject(mapOf(k to it))) }?.let { k to it } }.toMap())
            type.kind == StructureKind.LIST && value is JsonArray ->
                JsonArray(value.mapNotNull { v -> items(type.getElementDescriptor(0), v) { reads(JsonArray(listOf(it))) } })
            else -> null
        }

        /** Each project's permissions: with something unknown in them, only what blocks or asks. */
        private fun projects(value: JsonObject): JsonObject = JsonObject(
            value.map { (id, policy) ->
                id to if (runCatching { STRICT.decodeFromJsonElement<ProjectPolicy>(policy) }.isSuccess) policy else restrictions(policy)
            }.toMap(),
        )

        private fun restrictions(policy: JsonElement): JsonElement {
            val known = parts(policy) { part -> runCatching { LENIENT.decodeFromJsonElement<ProjectPolicy>(part) }.isSuccess }
                ?.let { LENIENT.decodeFromJsonElement<ProjectPolicy>(it).restricted() } ?: ProjectPolicy()
            // A list that is there but can't be read allows no connector: null would allow every one.
            val listed = policy !is JsonObject || policy["allowedConnectors"].let { it != null && it != JsonNull }
            return STRICT.encodeToJsonElement(if (listed && known.allowedConnectors == null) known.copy(allowedConnectors = emptySet()) else known)
        }

        /** [value] without the parts of it that can't be read. */
        private fun parts(value: JsonElement, reads: (JsonElement) -> Boolean): JsonElement? {
            if (reads(value)) return value
            val kept = when (value) {
                is JsonObject -> JsonObject(value.mapNotNull { (k, v) -> parts(v) { reads(JsonObject(mapOf(k to it))) }?.let { k to it } }.toMap())
                is JsonArray -> JsonArray(value.mapNotNull { v -> parts(v) { reads(JsonArray(listOf(it))) } })
                else -> null
            }
            return kept?.takeIf(reads)
        }
    }
}

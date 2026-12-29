package dev.locus.core.data.backup

import dev.locus.core.model.AppSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * A backup's `settings.json` as this version can read it (docs/design/backup.md, "Permissions in a backup"). A setting
 * it doesn't know, or a value it can't read, is left out and [unknown] says so: the rest still restores. In what grants
 * a permission ([PERMISSIONS]) a detail it doesn't know leaves that item out too, since the detail may be a limit.
 */
internal class BackedUpSettings private constructor(val settings: AppSettings, val unknown: Boolean) {
    /** [settings] as the store writes them. */
    fun json(change: (AppSettings) -> AppSettings): String = LENIENT.encodeToString(AppSettings.serializer(), change(settings))

    companion object {
        /** The fields that let Locus do more, or keep it from doing something, without the user being asked. */
        val PERMISSIONS = setOf(
            "toolPolicies", "reviewerMode", "reviewerApprovesOutward", "projectPolicies", "projectRemotes", "customAgents", "agentInstructions",
            "automationEnabled", "automationCallers", "automationSigners", "telegramRemote", "rememberedApprovals", "mcpToolPins",
            "connectedFolders", "projectRules", "memoryApproval",
        )

        /** As the settings store reads and writes its file (core/datastore's JsonSerializer). */
        private val LENIENT = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val STRICT = Json

        /** The settings in [text], or null when it isn't a settings file at all. */
        fun read(text: String): BackedUpSettings? {
            val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            val known = AppSettings.serializer().descriptor.let { d -> (0 until d.elementsCount).map(d::getElementName).toSet() }
            val kept = root.filterKeys { it in known }.mapNotNull { (key, value) -> readable(key, value)?.let { key to it } }.toMap()
            return BackedUpSettings(LENIENT.decodeFromJsonElement(JsonObject(kept)), unknown = kept != root)
        }

        /** [value], the setting [key], without the parts that can't be read; null when nothing of it can. */
        private fun readable(key: String, value: JsonElement): JsonElement? {
            val format = if (key in PERMISSIONS) STRICT else LENIENT
            return readable(value) { part -> runCatching { format.decodeFromJsonElement<AppSettings>(JsonObject(mapOf(key to part))) }.isSuccess }
        }

        private fun readable(value: JsonElement, reads: (JsonElement) -> Boolean): JsonElement? {
            if (reads(value)) return value
            val kept = when (value) {
                is JsonObject -> JsonObject(value.mapNotNull { (k, v) -> readable(v) { reads(JsonObject(mapOf(k to it))) }?.let { k to it } }.toMap())
                is JsonArray -> JsonArray(value.mapNotNull { v -> readable(v) { reads(JsonArray(listOf(it))) } })
                else -> null
            }
            return kept?.takeIf(reads)
        }
    }
}

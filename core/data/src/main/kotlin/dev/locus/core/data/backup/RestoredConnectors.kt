package dev.locus.core.data.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * The active connectors in a backup's agent-home that something was left out of (#833): [ConnectorAddresses.REMOVED]
 * in the address, the command or an argument, as a backup without keys writes it (an older backup's marker is the
 * same word). Drafts and history aren't counted: the restore notice names what is in use.
 */
internal object RestoredConnectors {
    private val json = Json { ignoreUnknownKeys = true }

    /** The names of the connectors under [agentHome]`/connectors/` with something left out, by file name. */
    fun missing(agentHome: File): List<String> =
        File(agentHome, "connectors").listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
            .sortedBy { it.name }
            .mapNotNull { file -> runCatching { nameIfMissing(file) }.getOrNull() }

    private fun nameIfMissing(file: File): String? {
        val obj = json.parseToJsonElement(file.readText()) as? JsonObject
        val local = obj?.get("local") as? JsonObject
        val texts = listOfNotNull(obj?.string("baseUrl"), local?.string("command")) +
            (local?.get("args") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        // Its address, `local` or command left out because of an odd shape counts too.
        val dropped = obj != null && (("baseUrl" !in obj && "local" !in obj) || (local != null && "command" !in local))
        val missing = dropped || texts.any { LeftOutOfBackup.MARKER in it }
        return obj?.takeIf { missing }?.let { it.string("name")?.takeIf(String::isNotBlank) ?: it.string("id") ?: file.name.removeSuffix(".json") }
    }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}

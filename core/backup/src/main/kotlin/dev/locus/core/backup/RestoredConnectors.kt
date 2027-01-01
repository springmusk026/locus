package dev.locus.core.backup

import dev.locus.core.data.restore.LeftOutOfBackup
import dev.locus.core.model.outsideLabel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * The active connectors in a backup's agent-home that something was left out of (#833): [ConnectorAddresses.REMOVED]
 * in the address, the command or an argument, as a backup without keys writes it (an older backup's marker is the
 * same word). Drafts and history aren't counted: the restore notice names what is in use, or was before the restore left
 * it as a draft for the user's review.
 */
internal object RestoredConnectors {
    private val json = Json { ignoreUnknownKeys = true }

    /** The names of the connectors under [agentHome]`/connectors/`, and of the drafts [held], with something left out, by file name. */
    fun missing(agentHome: File, held: Set<String> = emptySet()): List<String> =
        (File(agentHome, "connectors").listFiles().orEmpty().toList() + held.map { File(agentHome, "connectors-drafts/$it.json") })
            .names(::isMissing)

    /** The names of the drafts [held] under [agentHome] that only wait for the user's review: nothing was left out of them. */
    fun waiting(agentHome: File, held: Set<String>): List<String> = held.map { File(agentHome, "connectors-drafts/$it.json") }.names { !isMissing(it) }

    /** The names of the connectors in these files that [include] is true for, by file name; a file that can't be read has none. */
    private fun List<File>.names(include: (JsonObject) -> Boolean): List<String> =
        filter { it.isFile && it.name.endsWith(".json") }.sortedBy { it.name }.mapNotNull { file ->
            val obj = runCatching { json.parseToJsonElement(file.readText()) as? JsonObject }.getOrNull()
            obj?.takeIf(include)?.let { listOfNotNull(it.string("name"), it.string("id"), file.name.removeSuffix(".json")).map(ConnectorNames::shown).firstOrNull(String::isNotEmpty) }
        }

    private fun isMissing(obj: JsonObject): Boolean {
        val local = obj["local"] as? JsonObject
        val texts = listOfNotNull(obj.string("baseUrl"), local?.string("command")) +
            (local?.get("args") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        // Its address, `local` or command left out because of an odd shape counts too.
        val dropped = ("baseUrl" !in obj && "local" !in obj) || (local != null && "command" !in local)
        return dropped || texts.any { LeftOutOfBackup.MARKER in it }
    }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** What the restore notice says about connectors, by name: those with something left out, and those that only wait for a review. */
internal data class ConnectorNames(val missing: List<String>, val waiting: List<String>) {
    /** One name per line, the [waiting] ones after an empty line; empty when there's nothing to say. */
    fun text(): String = (missing + if (waiting.isEmpty()) emptyList() else listOf("") + waiting).joinToString("\n")

    companion object {
        private const val MAX_NAME = 40

        /** [name] as the notice quotes it ([outsideLabel]); empty when nothing is left. */
        fun shown(name: String): String = outsideLabel(name, MAX_NAME)

        fun of(text: String): ConnectorNames {
            val lines = text.lines()
            val missing = lines.takeWhile { it.isNotBlank() }
            fun names(of: List<String>) = of.map(::shown).filter(String::isNotEmpty)
            return ConnectorNames(names(missing), names(lines.drop(missing.size)))
        }
    }
}

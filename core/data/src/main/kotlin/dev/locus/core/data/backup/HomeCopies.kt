package dev.locus.core.data.backup

import dev.locus.core.agent.home.InstructionSeal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Agent-home's files in a backup without keys (#847): every text file (memory, global and per project; persona;
 * `prompts.json`; workflows; helpers; skills; drafts; history) goes in as a cleaned copy ([BackupCleaning.copy]), JSON
 * cleaned as JSON so it stays valid. Connector files keep their own cleaning ([ConnectorAddresses]).
 *
 * Hashes of files as they were stay out: the seals of skills, helpers and persona files ([InstructionSeal]) are left
 * out, as the connector seal is (a restore seals what it restores, `PolicyIntegrity.sealRestored`), and in a memory
 * whose notes changed, the fingerprints its undo list keeps of them are emptied (an undo of such a save then says the
 * note changed since, which it did).
 */
internal object HomeCopies {
    private const val HOME = BackupArchive.AGENT_HOME
    private val SEALS = listOf("$HOME/skills/${InstructionSeal.FILE}", "$HOME/agents/${InstructionSeal.FILE}", "$HOME/.persona${InstructionSeal.FILE}")

    /** The undo lists that keep a SHA-256 fingerprint of a note or the profile as an agent saved it. */
    private val FINGERPRINTED = setOf(".undo.json", ".profile.json")
    private val SHA256_HEX = Regex("[0-9a-f]{64}")

    fun clean(items: List<BackupArchive.Item>, cleaning: BackupCleaning): List<BackupArchive.Item> {
        val kept = items.filterNot { item -> SEALS.any { item.entry.startsWith(it) } }
        val changedDirs = mutableSetOf<String>()
        val firstPass = kept.map { item ->
            when {
                item.file == null || item.data != null || ConnectorAddresses.isConnectorFile(item.entry) || fingerprinted(item) -> item
                else -> cleaning.copy(item, changed = { changedDirs += dir(item) }) { text -> clean(item, text, cleaning.text) }
            }
        }
        return firstPass.map { item ->
            if (!fingerprinted(item) || item.file == null) item
            else cleaning.copy(item) { text -> cleaning.text.own(if (dir(item) in changedDirs) withoutFingerprints(text) else text) }
        }
    }

    /** A `.json` file in agent-home is Locus's own (prompts, workflows, provenance); any other text is free text. */
    private fun clean(item: BackupArchive.Item, text: String, t: BackupText): String =
        if (item.entry.endsWith(".json")) t.own(text) else t.text(text)

    private fun fingerprinted(item: BackupArchive.Item) = item.entry.substringAfterLast('/') in FINGERPRINTED

    private fun dir(item: BackupArchive.Item) = item.entry.substringBeforeLast('/')

    /** An undo list with each `after` fingerprint emptied. Text that isn't JSON as it was. */
    private fun withoutFingerprints(text: String): String {
        val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return text
        return blank(parsed).takeIf { it != parsed }?.toString() ?: text
    }

    private fun fingerprint(v: JsonElement) = v is JsonPrimitive && v.isString && SHA256_HEX.matches(v.content)

    private fun blank(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(
            e.mapValues { (k, v) ->
                if (k == "after" && fingerprint(v)) JsonPrimitive("") else blank(v)
            },
        )
        is JsonArray -> JsonArray(e.map(::blank))
        else -> e
    }
}

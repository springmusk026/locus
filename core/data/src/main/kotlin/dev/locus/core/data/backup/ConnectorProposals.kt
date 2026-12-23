package dev.locus.core.data.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A whole connector in a call's arguments (`connector_create`'s `connector_json`, or any tool's argument of that name),
 * as a backup without keys keeps it (#847): cleaned with the code that cleans connector files ([ConnectorAddresses]:
 * the address, the description and a local server's command line), so `--api-key hunter2` goes too, then as any other
 * arguments. What that cleaning took out of the address and the command line, [MIN_REMOVED] characters or more, goes
 * into [BackupText.removed]: the rest of the chat can repeat it (the call's result says "runs `<command>`").
 */
internal object ConnectorProposals {
    const val MIN_REMOVED = 6
    private val json = Json { ignoreUnknownKeys = true }
    /** Where words of a command line or an address end, for when what stayed can't be lined up. */
    private val WORD_BREAK = Regex("""[\s"'=`:@/?&#]+""")

    /** [text] cleaned; as it was, byte for byte, when nothing in it changes. Not a connector object: as any argument. */
    fun clean(text: String, t: BackupText): String {
        if (JsonScan.tooDeep(text)) return t.arguments(text)
        val scrubbed = runCatching { ConnectorAddresses.scrubFile(text.encodeToByteArray())?.decodeToString() }.getOrNull()
            ?: return t.arguments(text)
        val before = fields(text)
        val after = fields(scrubbed)
        before.forEach { (name, value) -> removed(value, after[name].orEmpty()).forEach(t.removed::add) }
        val out = t.arguments(scrubbed)
        // As it was only when nothing changed and the parser read all of it: a repeated member it dropped never goes in.
        return if (BackupJson.parse(out) == BackupJson.parse(text) && !JsonScan.duplicates(text)) text else out
    }

    /** The strings the connector cleaning reads, by where they are: `baseUrl`, `command`, and each argument. */
    private fun fields(text: String): Map<String, String> {
        val o = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return emptyMap()
        val local = o["local"] as? JsonObject
        val args = (local?.get("args") as? JsonArray).orEmpty().mapIndexedNotNull { i, a -> (a as? JsonPrimitive)?.takeIf { it.isString }?.let { "arg$i" to it.content } }
        return (listOfNotNull(o.string("baseUrl")?.let { "baseUrl" to it }, local?.string("command")?.let { "command" to it }) + args).toMap()
    }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * What became [ConnectorAddresses.REMOVED] between [before] and [after]: the text between the parts that stayed,
     * found in order. When they can't be lined up (a word was written back with other quotes), the words of [before]
     * that aren't in [after].
     */
    fun removed(before: String, after: String): List<String> {
        if (before == after) return emptyList()
        val kept = after.split(ConnectorAddresses.REMOVED)
        val gaps = mutableListOf<String>()
        var at = kept.first().length
        var lined = before.startsWith(kept.first())
        kept.drop(1).forEachIndexed { i, part ->
            val last = i == kept.size - 2
            val found = when {
                !lined -> null
                last -> (before.length - part.length).takeIf { before.endsWith(part) && it >= at }
                else -> before.indexOf(part, at).takeIf { it >= 0 }
            }
            if (found == null) {
                lined = false
            } else {
                gaps += before.substring(at, found)
                at = found + part.length
            }
        }
        val words = if (lined) gaps else before.split(WORD_BREAK) - after.split(WORD_BREAK).toSet()
        return words.map { it.trim().trim('"', '\'') }.filter { it.length >= MIN_REMOVED && it != ConnectorAddresses.REMOVED }
    }
}

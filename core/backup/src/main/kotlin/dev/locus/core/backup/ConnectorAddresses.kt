package dev.locus.core.backup

import dev.locus.core.agent.home.ConnectorDescriptions
import dev.locus.core.data.restore.LeftOutOfBackup
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Connector files as a backup without keys and passwords keeps them (#709). Hosted MCP services often put the key in
 * the address itself (`https://user:key@…`, `…?api_key=…`, `https://…/s/<key>/mcp`), and agent-home, where connectors
 * are saved, is always in a backup. So with the vault left out, each connector file's `baseUrl` goes in cleaned by
 * [scrub]; what is taken out is replaced by [REMOVED]. The connector on the phone is unchanged; after a restore, the
 * user enters what's missing again (the restore notice names those connectors, [RestoredConnectors]).
 *
 * The rest of the file that can repeat such a key goes the same way (#752, #827): the `description` (one Locus wrote is
 * rebuilt from the scrubbed address's host, see [ConnectorDescriptions.safe], and any address and anything
 * `SecretScrubber` finds in it is taken out), and a local server's `local.command` and `local.args`
 * ([CommandLineSecrets]). The file never goes in as it was when it can't be read in full (#827): a part of an
 * unexpected shape is left out, and a file that isn't a JSON object, or that can't be cleaned, is left out whole.
 * Without keys, `connectors/.seal` is left out too: it holds each file's SHA-256 as it was, from which a short
 * password could be guessed. A restore seals the restored files again anyway (`PolicyIntegrity.sealRestored`).
 */
internal object ConnectorAddresses {
    const val REMOVED = LeftOutOfBackup.MARKER

    /**
     * A path part of a key's characters is taken for a key when it's [MIN_LONG_KEY] long, or [MIN_MIXED_KEY] long with
     * uppercase and lowercase letters and digits. A UUID (a project or workspace id) never is.
     */
    private const val MIN_LONG_KEY = 32
    private const val MIN_MIXED_KEY = 20
    private val KEY_PART = Regex("[A-Za-z0-9_~.%-]+")

    /** One word of a name ([isName]): letters, or a number or version. */
    private val NAME_WORD = Regex("[a-z]{1,20}|v?[0-9]{1,4}")
    private const val MIN_READABLE = 5
    private const val VOWELS = "aeiouy"

    /** Five consonants in a row: in no ordinary word but a few (`lengths`), which are only taken for a key as before. */
    private val CONSONANTS = Regex("[^aeiouy]{5}")
    private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    internal val KEY_NAMES = setOf("key", "code", "auth", "sid", "session", "pass", "pwd")
    private val json = Json { ignoreUnknownKeys = true }
    private const val SEAL = "${BackupArchive.AGENT_HOME}/connectors/.seal"

    /**
     * [item], a connector's file, with the keys in it taken out; null for one that has to be left out (it isn't a
     * connector object, or [scrub] couldn't clean it) and for the connector seal; any other item as it is.
     */
    fun withoutKeys(item: BackupArchive.Item, scrub: (ByteArray) -> ByteArray? = ::scrubFile): BackupArchive.Item? {
        val file = item.file?.takeIf { isConnectorFile(item.entry) }
        return when {
            item.entry.startsWith(SEAL) -> null
            file == null -> item
            else -> runCatching { scrub(file.readBytes()) }.fold(
                onSuccess = { scrubbed -> if (scrubbed == null) item else BackupArchive.Item(item.entry, file, scrubbed.size.toLong(), scrubbed) },
                onFailure = { null },
            )
        }
    }

    /** Whether [entry] (a path in the archive) is a connector's file: active, drafted or kept in agent-home's history. */
    fun isConnectorFile(entry: String): Boolean =
        entry.startsWith("${BackupArchive.AGENT_HOME}/") && entry.endsWith(".json") &&
            entry.split('/').dropLast(1).any { it.startsWith("connectors") }

    /**
     * [bytes] (a connector's JSON) with its `baseUrl` [scrub]bed and its `description` and a local server's command line
     * cleaned; a `baseUrl`, `description` or `local` of an unexpected shape left out, written as parsed. Throws
     * [IllegalArgumentException] when it isn't a JSON object.
     */
    fun scrubFile(bytes: ByteArray): ByteArray? {
        val obj = json.parseToJsonElement(bytes.decodeToString()) as? JsonObject ?: throw IllegalArgumentException("Not a connector")
        val url = obj.string("baseUrl")
        val scrubbedUrl = url?.let(::scrub)
        val changes = buildMap<String, JsonElement?> {
            if (obj.odd("baseUrl")) put("baseUrl", null) else scrubbedUrl?.let { put("baseUrl", JsonPrimitive(it)) }
            if (obj.odd("description")) put("description", null) else obj.string("description")?.let { put("description", JsonPrimitive(description(it, scrubbedUrl.orEmpty()))) }
            when (val local = obj["local"]) {
                is JsonObject -> put("local", local(local))
                null, JsonNull -> Unit
                else -> put("local", null)
            }
        }
        val scrubbed = JsonObject(obj.entries.mapNotNull { (k, v) -> if (k in changes) changes[k]?.let { k to it } else k to v }.toMap())
        // Always what was parsed, never the bytes as they were: a key in a duplicate member is read by no parser.
        return scrubbed.toString().encodeToByteArray()
    }

    /** A connector's [text] description: one Locus wrote rebuilt from [baseUrl]'s host, then cleaned as free text. */
    private fun description(text: String, baseUrl: String): String = CommandLineSecrets.freeText(ConnectorDescriptions.safe(text, baseUrl))

    /**
     * A local server's part of the file with its `command` and `args` cleaned by [CommandLineSecrets]: a `command` that
     * isn't a string and `args` that aren't a list are left out, and an argument that isn't a string becomes [REMOVED].
     */
    private fun local(local: JsonObject): JsonObject {
        val command = local.string("command")
        val args = (local["args"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: REMOVED }
        val (cleanCommand, cleanArgs) = CommandLineSecrets.local(command, args.orEmpty())
        val changes = buildMap<String, JsonElement?> {
            if (local.odd("command")) put("command", null) else cleanCommand?.let { put("command", JsonPrimitive(it)) }
            if (args != null) put("args", JsonArray(cleanArgs.map(::JsonPrimitive))) else if ("args" in local) put("args", null)
        }
        return JsonObject(local.entries.mapNotNull { (k, v) -> if (k in changes) changes[k]?.let { k to it } else k to v }.toMap())
    }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Whether [key] is there, not null, and not a string: a shape no connector has. */
    private fun JsonObject.odd(key: String): Boolean = get(key).let { it != null && it != JsonNull && string(key) == null }

    /** [url] without its user and password and the keys [AddressSecrets] finds, then without what `SecretScrubber` finds. */
    fun scrub(url: String, depth: Int = 0): String = CommandLineSecrets.strict(AddressSecrets.scrub(url, depth))

    internal fun looksLikeKey(part: String): Boolean {
        if (!KEY_PART.matches(part) || UUID.matches(part) || isName(part)) return false
        val mixed = part.any(Char::isUpperCase) && part.any(Char::isLowerCase) && part.any(Char::isDigit)
        return part.length >= MIN_LONG_KEY || (part.length >= MIN_MIXED_KEY && mixed)
    }

    /**
     * A repository's or package's name: lower-case words joined by `-`, with a version or a year (`mcp-server-tools-v2`,
     * #866). Every longer word must read like one, so letters typed at random between dashes are still a key.
     */
    private fun isName(part: String): Boolean {
        val words = part.split('-')
        return words.size > 1 && words.all { NAME_WORD.matches(it) } &&
            words.all { it.length < MIN_READABLE || it.any(Char::isDigit) || (it.any(VOWELS::contains) && !CONSONANTS.containsMatchIn(it)) }
    }
}

package dev.locus.core.data.backup

import dev.locus.core.agent.AuditRedactor
import dev.locus.core.agent.home.ConnectorDescriptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Connector addresses as a backup without keys and passwords keeps them (#709). Hosted MCP services often put
 * the key in the address itself (`https://user:key@…`, `…?api_key=…`, `https://…/s/<key>/mcp`), and agent-home,
 * where connectors are saved, is always in a backup. So with the vault left out, each connector file's `baseUrl`
 * goes in without its user and password, the values of key-like query parameters, and path parts that look like
 * a key; each is replaced by [REMOVED]. The connector on the phone is unchanged; after a restore, the user enters
 * its address again.
 *
 * The rest of the file that can repeat such a key goes the same way (#752): the `description` (one Locus wrote is
 * rebuilt from the scrubbed address's host, see [ConnectorDescriptions.safe], and any address written in it is
 * [scrub]bed), and a local server's `local.command` and `local.args` ([CommandLineSecrets]).
 */
internal object ConnectorAddresses {
    const val REMOVED = "REMOVED"
    private const val SCHEME_END = "://"

    /**
     * A path part of a key's characters is taken for a key when it's [MIN_LONG_KEY] long, or [MIN_MIXED_KEY] long with
     * uppercase and lowercase letters and digits. A UUID (a project or workspace id) never is.
     */
    private const val MIN_LONG_KEY = 32
    private const val MIN_MIXED_KEY = 20
    private val KEY_PART = Regex("[A-Za-z0-9_~.%-]+")
    private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    internal val KEY_NAMES = setOf("key", "code", "auth", "sid", "session", "pass", "pwd")
    private val json = Json { ignoreUnknownKeys = true }

    /** [item], a connector's file, with the keys in its address taken out; any other item as it is. */
    fun withoutKeys(item: BackupArchive.Item): BackupArchive.Item {
        val scrubbed = item.file?.takeIf { isConnectorFile(item.entry) }?.let { file -> runCatching { scrubFile(file.readBytes()) }.getOrNull() }
        return if (scrubbed == null) item else BackupArchive.Item(item.entry, item.file, scrubbed.size.toLong(), scrubbed)
    }

    /** Whether [entry] (a path in the archive) is a connector's file: active, drafted or kept in agent-home's history. */
    fun isConnectorFile(entry: String): Boolean =
        entry.startsWith("${BackupArchive.AGENT_HOME}/") && entry.endsWith(".json") &&
            entry.split('/').dropLast(1).any { it.startsWith("connectors") }

    /**
     * [bytes] (a connector's JSON) with its `baseUrl` [scrub]bed, its `description` and a local server's command line
     * cleaned the same way; null when nothing changes or it isn't such a file.
     */
    fun scrubFile(bytes: ByteArray): ByteArray? {
        val obj = runCatching { json.parseToJsonElement(bytes.decodeToString()) as? JsonObject }.getOrNull() ?: return null
        val url = obj.string("baseUrl")
        val changes = buildMap {
            val scrubbedUrl = url?.let(::scrub)
            if (scrubbedUrl != null) put("baseUrl", JsonPrimitive(scrubbedUrl))
            obj.string("description")?.let { put("description", JsonPrimitive(description(it, scrubbedUrl.orEmpty()))) }
            (obj["local"] as? JsonObject)?.let { put("local", local(it)) }
        }
        val scrubbed = JsonObject(obj + changes)
        return if (scrubbed == obj) null else scrubbed.toString().encodeToByteArray()
    }

    /** A connector's [text] description: one Locus wrote rebuilt from [baseUrl]'s host, and every address in it [scrub]bed. */
    private fun description(text: String, baseUrl: String): String =
        ADDRESS.replace(ConnectorDescriptions.safe(text, baseUrl)) { scrub(it.value) }

    /** A local server's part of the file with its `command` and `args` cleaned by [CommandLineSecrets]. */
    private fun local(local: JsonObject): JsonObject {
        val command = local.string("command")?.let { "command" to JsonPrimitive(CommandLineSecrets.line(it)) }
        val args = (local["args"] as? JsonArray)?.let { list ->
            val words = list.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            if (words.any { it == null }) null else "args" to JsonArray(CommandLineSecrets.args(words.filterNotNull()).map(::JsonPrimitive))
        }
        return JsonObject(local + listOfNotNull(command, args))
    }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    /** An address in free text: a scheme, `://`, then up to the next space or quote, without a sentence's last punctuation. */
    private val ADDRESS = Regex("""[A-Za-z][A-Za-z0-9+.-]{0,31}+://[^\s"'<>]*[^\s"'<>.,;:!?)\]]""")

    /** [url] without its user and password, key-like query values and key-like path parts; anything else as it was. */
    fun scrub(url: String): String {
        val schemeEnd = url.indexOf(SCHEME_END).takeIf { it > 0 }?.plus(SCHEME_END.length) ?: return url
        val rest = url.substring(schemeEnd)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd).substringAfterLast('@')
        val tail = rest.substring(authorityEnd)
        val fragment = tail.substringAfter('#', "").let { if ('#' in tail) "#$it" else "" }
        val beforeFragment = tail.substringBefore('#')
        val path = beforeFragment.substringBefore('?').split('/').joinToString("/") { if (looksLikeKey(it)) REMOVED else it }
        val query = if ('?' in beforeFragment) "?" + beforeFragment.substringAfter('?').split('&').joinToString("&", transform = ::scrubParameter) else ""
        return url.substring(0, schemeEnd) + authority + path + query + fragment
    }

    private fun scrubParameter(parameter: String): String {
        val name = parameter.substringBefore('=')
        val value = parameter.substringAfter('=', "")
        val keyLike = AuditRedactor.kindOfKey(name) != null || name.lowercase() in KEY_NAMES
        return if (keyLike && value.isNotEmpty()) "$name=$REMOVED" else parameter
    }

    internal fun looksLikeKey(part: String): Boolean {
        if (!KEY_PART.matches(part) || UUID.matches(part)) return false
        val mixed = part.any(Char::isUpperCase) && part.any(Char::isLowerCase) && part.any(Char::isDigit)
        return part.length >= MIN_LONG_KEY || (part.length >= MIN_MIXED_KEY && mixed)
    }
}

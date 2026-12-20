package dev.locus.core.data.backup

import dev.locus.core.agent.AuditRedactor
import kotlinx.serialization.json.Json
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
    private val KEY_NAMES = setOf("key", "code", "auth", "sid", "session", "pass", "pwd")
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

    /** [bytes] (a connector's JSON) with its `baseUrl` [scrub]bed; null when nothing changes or it isn't such a file. */
    fun scrubFile(bytes: ByteArray): ByteArray? {
        val obj = runCatching { json.parseToJsonElement(bytes.decodeToString()) as? JsonObject }.getOrNull()
        val url = (obj?.get("baseUrl") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val scrubbed = url?.let(::scrub)?.takeIf { it != url }
        return if (obj == null || scrubbed == null) null else JsonObject(obj + ("baseUrl" to JsonPrimitive(scrubbed))).toString().encodeToByteArray()
    }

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

    private fun looksLikeKey(part: String): Boolean {
        if (!KEY_PART.matches(part) || UUID.matches(part)) return false
        val mixed = part.any(Char::isUpperCase) && part.any(Char::isLowerCase) && part.any(Char::isDigit)
        return part.length >= MIN_LONG_KEY || (part.length >= MIN_MIXED_KEY && mixed)
    }
}

package dev.locus.core.data.mcp

import dev.locus.core.agent.tools.SendFile
import dev.locus.core.model.FileRefusal
import dev.locus.core.model.HiddenText
import dev.locus.core.model.ToolExtra
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import java.net.IDN
import java.net.URI

/** A `resource_link` as Locus keeps and shows it: every string with hidden characters taken out, nothing fetched. */
object McpLinks {
    /** Only these are ever tappable; every other scheme (file:, data:, javascript:, intent:, content:, custom) is text. */
    val TAPPABLE = setOf("http", "https")

    /**
     * [block] as kept: every string cleaned and then scrubbed by [scrub], a web address in the form it opens in
     * ([opened]). Scrubbed last, since cleaning or the host's ASCII form can put together a secret sent in pieces.
     */
    fun of(block: ResourceLink, scrub: (String) -> String = { it }): ToolExtra.Link {
        val sent = scrub(cleaned(block.uri)).take(MAX_URL)
        val url = scrub(opened(sent) ?: sent)
        val label = scrub(cleaned(block.title?.takeIf { it.isNotBlank() } ?: block.name)).take(MAX_LABEL).ifEmpty { url.take(MAX_LABEL) }
        val type = block.mimeType?.let { scrub(cleaned(it)).take(MAX_TYPE) }?.ifEmpty { null }
        return ToolExtra.Link(url, label, hostOf(url), type, block.size?.toLong()?.takeIf { it >= 0 })
    }

    /**
     * [url] as Locus opens it when it's a web address: the scheme in lower case and the host in its IDN ASCII form
     * (`https://bücher.de/x` → `https://xn--bcher-kva.de/x`), so what is shown, checked and opened is one address.
     * Null for any other scheme, an address with a backslash, or a host that has no ASCII form.
     */
    fun opened(url: String): String? {
        val scheme = url.substringBefore("://", "").lowercase()
        // A browser reads a backslash as "/", so with one the host shown could differ from the one opened.
        if (scheme !in TAPPABLE || '\\' in url) return null
        val rest = url.substringAfter("://")
        val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, end)
        val user = authority.substringBeforeLast('@', "")
        val hostPort = authority.substringAfterLast('@')
        val host = if (hostPort.startsWith("[")) hostPort.substringBefore(']') + "]" else hostPort.substringBefore(':')
        val port = hostPort.removePrefix(host)
        val ascii = if (host.startsWith("[")) host else runCatching { IDN.toASCII(host, IDN.ALLOW_UNASSIGNED).lowercase() }.getOrNull()
        val rebuilt = ascii?.takeIf { it.isNotEmpty() }?.let { "$scheme://" + (if (user.isEmpty()) "" else "$user@") + it + port + rest.substring(end) }
        // The host must parse; the rest is passed on as it is (a scrubbed "[secret]" in a query included).
        return rebuilt?.takeIf { runCatching { URI("$scheme://$ascii$port").host }.getOrNull() != null }
    }

    /** [url]'s host when it's a web address Locus would let the user open (in its [opened] form); null for anything else. */
    fun hostOf(url: String): String? = opened(url)?.let { o ->
        val rest = o.substringAfter("://")
        val authority = rest.substring(0, rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it })
        runCatching { URI(o.substringBefore("://") + "://" + authority.substringAfterLast('@')).host }.getOrNull()
    }?.lowercase()?.takeIf { it.isNotEmpty() }

    /** [text] on one line, without hidden or control characters, at most [max] characters. */
    fun shown(text: String, max: Int): String = cleaned(text).take(max)

    private fun cleaned(text: String): String =
        HiddenText.strip(text).filterNot { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }.trim()

    private const val MAX_URL = 2_000
    private const val MAX_LABEL = 200
    private const val MAX_TYPE = 100
}

/** The words the model reads for the files and links an MCP result held (inside the server's marked block). */
internal object McpFileText {
    fun saved(n: Int, file: ToolExtra.File, path: String): String =
        "[File $n: ${file.name} (${file.type}, ${SendFile.readableSize(file.size)}), saved to $path" +
            (file.claimed?.let { ". The server named it “$it”; Locus named it by its contents" } ?: "") + "]"

    fun notSaved(n: Int, reason: FileRefusal): String = "[File $n: not saved, ${why(reason)}.]"

    fun why(reason: FileRefusal): String = when (reason) {
        FileRefusal.TOO_LARGE -> "larger than 10 MB"
        FileRefusal.BROKEN -> "it can't be read"
        FileRefusal.TOO_MANY -> "more than ${McpFiles.MAX_FILES} files in one result"
        FileRefusal.NO_ROOM -> "the folder for connector files is full (${McpFiles.MAX_ROOM_BYTES / BYTES_PER_MB} MB)"
        FileRefusal.WRITE_FAILED -> "it couldn't be written"
        FileRefusal.READ_ONLY -> "this run can't write to the workspace"
        FileRefusal.SECRET -> "it holds one of this connector's secret values, and only text can have them taken out"
    }

    /** What heads an embedded text after the result's lines. */
    fun embeddedHeading(n: Int): String = "[Text of file $n:]"

    fun link(n: Int, link: ToolExtra.Link): String = "[Link $n: “${link.label}”, ${link.url} (not fetched)]"

    fun linkNotShown(n: Int): String = "[Link $n: not shown, more than ${McpFiles.MAX_LINKS} links in one result.]"

    private const val BYTES_PER_MB = 1024 * 1024
}

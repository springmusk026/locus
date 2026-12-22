package dev.locus.core.data.mcp

/**
 * The secret values a server's files are held to (docs/design/mcp-connectors.md, "Files and links in replies"):
 * [all], every running local server's, are scrubbed from text (a file's content, a link, a name) before it is
 * written, stored or shown; [own], the returning server's, refuse a file of another type whose bytes hold one, since
 * bytes can't be scrubbed without breaking the file. Values are at least 4 characters ([LocalMcpServers.secretsOf]).
 */
class McpSecrets(own: Set<String>, all: Set<String>) {
    private val own = own.filter { it.isNotEmpty() }.map { it.toByteArray() }
    private val scrubbed = (all + own).filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }

    /** [text] with every secret replaced, the longest first so a value holding another goes whole. */
    fun scrub(text: String): String = scrubbed.fold(text) { acc, v -> acc.replace(v, MARK) }

    /** Whether [bytes] hold one of the returning server's secrets, as UTF-8. */
    fun heldIn(bytes: ByteArray): Boolean = own.any { indexOf(bytes, it) >= 0 }

    private fun indexOf(bytes: ByteArray, value: ByteArray): Int {
        val first = value[0]
        for (i in 0..bytes.size - value.size) {
            if (bytes[i] == first && value.indices.all { bytes[i + it] == value[it] }) return i
        }
        return -1
    }

    companion object {
        const val MARK = "[secret]"
        val NONE = McpSecrets(emptySet(), emptySet())
    }
}

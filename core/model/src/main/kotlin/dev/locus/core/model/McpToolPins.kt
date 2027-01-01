package dev.locus.core.model

import kotlinx.serialization.Serializable

/**
 * One MCP tool as the user approved it (docs/design/mcp-connectors.md, "Tool pinning"): the SHA-256 of
 * its name, description, input schema and annotations, plus the description and schema themselves so a
 * later change can be shown as a diff. [hash] empty means "needs review": the pins failed their seal
 * check and nothing about this tool is trusted until the user looks again.
 */
@Serializable
data class McpToolPin(
    val hash: String,
    /** The description as the server sent it (hidden characters included; they're stripped for display). */
    val description: String = "",
    /** The input schema as canonical JSON (keys sorted), pretty-printed when shown. */
    val schema: String = "",
    /**
     * When the user approved this version (epoch ms). Chats created before then don't get it: a chat's
     * tools never change under it (docs/design/tool-discovery.md, "Frozen per chat"). 0 for the versions
     * pinned on first connect, which every chat may use.
     */
    val approvedAt: Long = 0L,
)

/**
 * One skill of an MCP server as the user approved it (docs/design/mcp-connectors.md, "Skills from servers").
 * [hash] covers the skill's address, its frontmatter and the address, SHA-256 and size of every file; empty means
 * "needs review", as for a tool. [server] is the SHA-256 of the address or command the connector had then.
 */
@Serializable
data class McpSkillPin(
    val hash: String,
    val server: String,
    /** What the model calls it after the connector's id: its name, with a suffix when the server has another of that name. */
    val label: String,
    /** The description the user read, as the prompt of new chats gives it. */
    val description: String = "",
    /** The start of each file's SHA-256 by its path, to say which ones changed. */
    val files: Map<String, String> = emptyMap(),
    val bytes: Long = 0L,
)

/** How a server's skill is named to the model: `files:pdf` is the skill `pdf` of the connector `files`. A skill of Locus's own never has a colon. */
object McpSkillNames {
    fun of(connector: String, label: String): String = "$connector:$label"

    /** The connector whose skill [name] is; null for one of Locus's own. */
    fun connector(name: String): String? = name.substringBefore(':', "").ifEmpty { null }

    fun label(name: String): String = name.substringAfter(':')
}

/**
 * The approved definition of every tool of every MCP connector (by connector id, then tool name).
 * Sealed with the tool permissions ([PolicySeal]): a change made outside Locus can't approve a tool.
 */
@Serializable
data class McpToolPins(
    val servers: Map<String, Map<String, McpToolPin>> = emptyMap(),
    /**
     * Set when the pins failed their seal check. A connector with no pins is then not trusted on first
     * use either: whatever was removed outside Locus must be approved again.
     */
    val noFirstUse: Boolean = false,
    /**
     * The connectors that came with a backup and whose tools the user hasn't approved again: what waits for review says
     * so, and an approval counts for every chat, the restored ones included. A connector leaves it once nothing waits.
     */
    val restored: Set<String> = emptySet(),
    /** The approved skills of each connector, by the skill's address. Unlike a tool, a skill is never approved by connecting. */
    val skills: Map<String, Map<String, McpSkillPin>> = emptyMap(),
) {
    val isEmpty: Boolean get() = servers.isEmpty() && !noFirstUse && restored.isEmpty() && skills.isEmpty()

    /** These pins with an empty record for each of [ids] that has none: its first list of tools waits for the user. */
    fun awaiting(ids: Set<String>): McpToolPins {
        val without = ids - servers.keys
        return copy(servers = servers + without.associateWith { emptyMap() }, restored = restored + without)
    }

    /** Every tool of every connector kept for review after a restore; one added later is a first connect as always. */
    fun heldByRestore(): McpToolPins = forReview().copy(noFirstUse = noFirstUse, restored = servers.keys)

    /** Every pin kept for review only: what's left of pins that failed their seal check. */
    fun forReview(): McpToolPins = McpToolPins(
        servers = servers.mapValues { (_, tools) -> tools.mapValues { (_, pin) -> pin.copy(hash = "") } },
        noFirstUse = true,
        skills = skills.mapValues { (_, list) -> list.mapValues { (_, pin) -> pin.copy(hash = "") } },
    )
}

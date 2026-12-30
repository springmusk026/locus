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
) {
    val isEmpty: Boolean get() = servers.isEmpty() && !noFirstUse && restored.isEmpty()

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
    )
}

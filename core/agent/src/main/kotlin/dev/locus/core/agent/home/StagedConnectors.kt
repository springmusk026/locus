package dev.locus.core.agent.home

import java.io.File

/**
 * The connectors in the agent-home of a backup being restored, before it is swapped in (docs/design/backup.md,
 * "Permissions in a backup"). A connector that runs a command on this phone is kept as a draft, which Library offers for
 * review, unless the user restores the backup's permissions too. What the backup held is kept from the first look, so
 * [hold] and [release] can follow each other.
 */
class StagedConnectors(agentHome: File) {
    private val active = File(agentHome, "connectors")
    private val drafts = File(agentHome, "connectors-drafts")
    private val mcp = HomeFiles.connectors(active).filter { it.kind == "mcp" }

    /** The ids of the active MCP servers, on this phone or not. */
    val servers: Set<String> = mcp.map { it.id }.toSet()

    /** Those that run a command on this phone, with a draft of the same id, if there is one. */
    private val local = mcp.filter { it.isLocalMcp }.associate { it.id to File(active, "${it.id}.json").readBytes() }
    private val replaced = local.keys.associateWith { id -> File(drafts, "$id.json").takeIf(File::isFile)?.readBytes() }

    val commands: Int get() = local.size

    /** Each connector that runs a command waits as a draft, in place of an older draft of the same id. */
    fun hold() = local.forEach { (id, bytes) ->
        put(File(drafts, "$id.json"), bytes)
        put(File(active, "$id.json"), null)
    }

    /** Everything as the backup had it. */
    fun release() = local.forEach { (id, bytes) ->
        put(File(active, "$id.json"), bytes)
        put(File(drafts, "$id.json"), replaced[id])
    }

    private fun put(file: File, bytes: ByteArray?) {
        if (bytes == null) {
            check(file.delete() || !file.exists()) { "Could not set a restored connector aside" }
        } else {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
    }
}

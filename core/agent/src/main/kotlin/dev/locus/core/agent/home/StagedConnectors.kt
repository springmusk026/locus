package dev.locus.core.agent.home

import java.io.File

/**
 * The connectors in the agent-home of a backup being restored, before it is swapped in (docs/design/backup.md,
 * "Permissions in a backup"). A connector that runs a command on this phone is kept as a draft, which Library offers for
 * review, unless the user restores the backup's permissions too. A draft that already waited under its id waits on under a
 * free one. What the backup held is kept from the first look, so [hold] can follow [release] any number of times.
 */
class StagedConnectors(agentHome: File) {
    private val active = File(agentHome, "connectors")
    private val drafts = File(agentHome, "connectors-drafts")
    private val mcp = HomeFiles.connectors(active).filter { it.kind == "mcp" }

    /** The ids of the active MCP servers, on this phone or not. */
    val servers: Set<String> = mcp.map { it.id }.toSet()

    /** Those that run a command on this phone. */
    val local: Set<String> = mcp.filter { it.isLocalMcp }.map { it.id }.toSet()
    private val commands = local.associateWith { File(active, "$it.json").readBytes() }

    /** The drafts of the same ids, as they were, and the free id of each one that can be read. */
    private val waiting = local.associateWith { File(drafts, "$it.json").takeIf(File::isFile)?.readBytes() }
    private val moved = buildMap<String, String> {
        val taken = listOf(active, drafts).flatMap { it.list().orEmpty().toList() }.map { it.removeSuffix(".json") }.toMutableSet()
        local.forEach { id -> if (HomeFiles.readConnector(drafts, id) != null) put(id, freeId(id, taken).also(taken::add)) }
    }

    /** The active connectors in the stage as they are now. */
    fun active(): List<Connector> = HomeFiles.connectors(active)

    /** Every connector in the stage as it is now, active or drafted. */
    fun all(): List<Connector> = active() + HomeFiles.connectors(drafts)

    /** Rewrites each connector and draft that [change] makes different. */
    fun change(change: (Connector) -> Connector) = listOf(active, drafts).forEach { folder ->
        HomeFiles.connectors(folder).forEach { c -> change(c).takeIf { it != c }?.let { write(folder, it) } }
    }

    /**
     * Each connector that runs a command waits as a draft, but for the ones [kept] are this phone's own of: those are
     * written in their place. A draft that gives way to a waiting one is written as [change] has it.
     */
    fun hold(kept: List<Connector> = emptyList(), change: (Connector) -> Connector = { it }) {
        (local - kept.map { it.id }.toSet()).forEach { id ->
            moved[id]?.let { free -> HomeFiles.readConnector(drafts, id)?.let { write(drafts, change(it.under(free))) } }
            put(File(drafts, "$id.json"), File(active, "$id.json").readBytes())
            put(File(active, "$id.json"), null)
        }
        kept.forEach { if (HomeFiles.readConnector(active, it.id) != it) write(active, it) }
    }

    /** The connectors that run a command, and the drafts of their ids, as the backup has them. */
    fun release() = commands.forEach { (id, bytes) ->
        put(File(active, "$id.json"), bytes)
        put(File(drafts, "$id.json"), waiting[id])
        moved[id]?.let { put(File(drafts, "$it.json"), null) }
    }

    private fun write(folder: File, c: Connector) =
        put(File(folder, "${c.id}.json"), AgentHome.json.encodeToString(Connector.serializer(), c).encodeToByteArray())

    /** This connector as [id]; a sign-in is always its own connector's. */
    private fun Connector.under(id: String) = copy(id = id, auth = if (auth.type == "oauth") auth.copy(secret = Connector.oauthSecret(id)) else auth)

    private fun freeId(id: String, taken: Set<String>): String =
        generateSequence(2) { it + 1 }.map { "-$it" }.map { id.take(Connector.MAX_ID - it.length).trimEnd('-') + it }.first { it !in taken }

    private fun put(file: File, bytes: ByteArray?) {
        if (bytes == null) {
            check(file.delete() || !file.exists()) { "Could not set a restored connector aside" }
        } else {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
    }
}

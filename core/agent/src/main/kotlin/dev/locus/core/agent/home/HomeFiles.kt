package dev.locus.core.agent.home

import java.io.File
import java.nio.file.Files

/** Where a connector's file and a skill's bundled files are in agent-home: names given to a tool never lead anywhere else. */
internal object HomeFiles {
    /**
     * The file of connector [id] in [base], whether or not it exists; null when [id] isn't a connector id
     * ([Connector.isId]), or the file is a symbolic link or not directly in [base]. Every entry point of [AgentHome]
     * that takes a connector id goes through here, as skill and helper names go through its `namedDir`.
     */
    fun connector(base: File, id: String): File? = File(base, "$id.json")
        .takeIf { Connector.isId(id) && !Files.isSymbolicLink(it.toPath()) }
        ?.canonicalFile
        ?.takeIf { it.parentFile == base.canonicalFile }

    fun requireConnector(base: File, id: String): File = requireNotNull(connector(base, id)) { "Invalid connector id \"$id\"" }

    /** Connector [id] as saved in [base]; null when there's none, it can't be read, or the file names another id. */
    fun readConnector(base: File, id: String): Connector? = connector(base, id)?.takeIf { it.isFile }
        ?.let { file -> runCatching { AgentHome.json.decodeFromString(Connector.serializer(), file.readText()) }.getOrNull() }
        ?.takeIf { it.id == id }

    /** Every connector saved in [base], by id. */
    fun connectors(base: File): List<Connector> = base.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { readConnector(base, it.name.removeSuffix(".json")) }.sortedBy { it.id }

    /**
     * Where [path], one of a skill's bundled files, goes in its folder [dir]. Judged by where it ends up, however it's
     * written: inside the folder, and never SKILL.md or one of Locus's own `.locus-` files beside it.
     */
    fun skillTarget(dir: File, path: String): File {
        val root = dir.canonicalFile
        val target = File(root, path).canonicalFile
        val inside = target.path.removePrefix(root.path + File.separator)
        require(inside != target.path && !inside.equals("SKILL.md", ignoreCase = true) && !inside.startsWith(".locus-", ignoreCase = true)) { "Invalid file path $path" }
        return target
    }
}

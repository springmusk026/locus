package dev.locus.core.data.acp

import dev.locus.core.model.FileTrees
import java.io.File

/**
 * A name in a folder that nothing has yet: [name] itself, else "name (1).ext", "name (2).ext" and so on. A link
 * at a name counts as taken ([FileTrees.exists] doesn't follow it), so nothing is ever written through one. Shared
 * by what agents send ([WorkspaceMediaSink]) and what MCP servers return ([dev.locus.core.data.mcp.McpFiles]).
 */
object FreeNames {
    fun next(dir: File, name: String): File {
        var candidate = File(dir, name)
        var n = 1
        val stem = name.substringBeforeLast('.', name)
        val ext = if ('.' in name) "." + name.substringAfterLast('.') else ""
        while (FileTrees.exists(candidate)) {
            candidate = File(dir, "$stem ($n)$ext")
            n++
        }
        return candidate
    }
}

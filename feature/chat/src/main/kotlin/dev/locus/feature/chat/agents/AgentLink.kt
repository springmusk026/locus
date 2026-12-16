package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.LocalFileRefs
import dev.locus.core.data.acp.ProjectFiles

/**
 * Where a link in an agent's reply goes when it isn't a web address (docs/design/unified-agent-chats.md, "Links"):
 * agents link the files they talk about, often relative to the session's folder (`[Foo.kt](src/Foo.kt:12)`), and
 * such a link is resolved against that folder rather than handed to Android, where it would fail without a word.
 */
internal sealed interface AgentLink {
    /** A web address, `mailto:` and the like, or an anchor: the normal chat's link handling. */
    data object Web : AgentLink

    /** A file in Locus's workspace ([path] relative to it), opened in Locus's viewer at [line]. */
    data class Workspace(val path: String, val line: Int?) : AgentLink

    /** A file on the computer the agent runs on, which the phone can't open: [path] as the agent sees it. */
    data class Remote(val path: String, val host: String) : AgentLink

    /** A path the phone can't open (outside the workspace, or climbing out of it). */
    data class Unreachable(val path: String) : AgentLink

    companion object {
        /** What [uri] in a reply of an agent running at [where] points at. */
        fun of(uri: String, where: ExternalWhere): AgentLink {
            val target = uri.trim()
            val web = WEB.containsMatchIn(target) && !target.startsWith("file:")
            if (target.isEmpty() || target.startsWith("#") || web) return Web
            val (withAnchor, line) = splitLine(target.substringBefore('?'))
            // A relative link is a URL too (`a%20b.kt`); a file:// one is decoded by localPath.
            return resolve(withAnchor.substringBefore('#').let { p -> if (p.startsWith("file:")) p else decoded(p) }, line, where)
        }

        /** [pathPart] (a line taken off) for an agent at [where]. */
        private fun resolve(pathPart: String, line: Int?, where: ExternalWhere): AgentLink {
            // `~` on a computer is that account's home, not the phone's Linux one: left for it to say.
            val remoteHome = where is ExternalWhere.Ssh && (pathPart == "~" || pathPart.startsWith("~/"))
            val absolute = if (remoteHome) pathPart else LocalFileRefs.localPath(pathPart) ?: if (pathPart.startsWith("/")) null else join(where.cwd, pathPart)
            return when {
                absolute == null -> Unreachable(pathPart)
                where is ExternalWhere.Ssh -> Remote(absolute, where.hostLabel)
                else -> workspacePath(absolute)?.let { Workspace(it, line) } ?: Unreachable(absolute)
            }
        }

        /** [path] with its `%xx` escapes worked out (a `+` stays a plus); as written when it isn't valid. */
        private fun decoded(path: String): String =
            runCatching { java.net.URLDecoder.decode(path.replace("+", "%2B"), "UTF-8") }.getOrDefault(path)

        /** `path:12` or `path:12:3` (a line, and a column the viewer doesn't use), or `path#L12`. */
        private fun splitLine(target: String): Pair<String, Int?> {
            LINE.find(target)?.let { m -> return target.removeRange(m.range) to m.groupValues[1].ifEmpty { m.groupValues[2] }.toIntOrNull() }
            return target to null
        }

        /** [relative] under [cwd], with `.` and `..` worked out; null when it climbs above the root. */
        private fun join(cwd: String, relative: String): String? {
            val parts = ArrayList<String>()
            (cwd.split('/') + relative.split('/')).forEach { p ->
                when (p) {
                    "", "." -> Unit
                    ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
                    else -> parts += p
                }
            }
            return "/" + parts.joinToString("/")
        }

        /** An absolute path in the phone's Linux as the workspace's own relative path; null outside it. */
        private fun workspacePath(absolute: String): String? {
            val prefix = ProjectFiles.GUEST_ROOT + "/"
            if (!absolute.startsWith(prefix)) return null
            val rel = absolute.removePrefix(prefix)
            return rel.takeIf { r -> r.isNotEmpty() && r.split('/').none { it.isEmpty() || it == "." || it == ".." } }
        }

        /** A scheme: `https:`, `mailto:` (not a drive-less path with a line, `src/a.kt:12`). */
        private val WEB = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:(?!\d)""")
        private val LINE = Regex("""(?::(\d+)(?::\d+)?|#L(\d+)(?:-L?\d+)?)$""")
    }
}

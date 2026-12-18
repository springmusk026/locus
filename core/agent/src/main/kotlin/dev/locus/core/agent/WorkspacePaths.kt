package dev.locus.core.agent

/** Paths as [LocalOutput] reads them: resolved lexically from a folder, and whether one can hold content from outside the workspace. */
internal object WorkspacePaths {
    /** Whether [word] is a path that can hold outside content, read from [cwd]. */
    fun outside(word: String, cwd: String): Boolean {
        val w = expandHome(ShellText.plain(word))
        return when {
            home(w) -> true
            w.startsWith("/") -> under(normal(w), OUTSIDE)
            // A relative path whose `..` climbs out of the workspace, or into one of [OUTSIDE].
            w == ".." || w.startsWith("../") || "/../" in w || w.endsWith("/..") -> climbsOut(cwd, resolve(cwd, w))
            else -> false
        }
    }

    /** `~`, `~/x` or another user's `~u/x`. */
    fun home(word: String) = word.startsWith("~")

    private fun climbsOut(cwd: String, resolved: String) =
        under(resolved, OUTSIDE) || under(cwd, setOf(WORKSPACE)) && !under(resolved, setOf(WORKSPACE))

    /** `$HOME` and `${HOME}` written as `~`. */
    fun expandHome(word: String): String {
        val w = ShellText.plain(word)
        return HOME_VAR.find(w)?.let { "~" + w.substring(it.range.last + 1) } ?: w
    }

    /** [path] read from the folder [cwd], `~` as [HOME]. */
    fun resolve(cwd: String, path: String): String = when {
        path.startsWith("~") -> HOME + path.removePrefix("~").let { if (it.startsWith("/") || it.isEmpty()) it else "/$it" }
        path.startsWith("/") -> normal(path)
        else -> normal("$cwd/$path")
    }

    /** [path] with `//`, `.` and `..` resolved; `..` never climbs above `/`. */
    fun normal(path: String): String {
        val parts = ArrayDeque<String>()
        path.split('/').filter { it.isNotEmpty() && it != "." }.forEach { if (it != "..") parts.addLast(it) else parts.removeLastOrNull() }
        return "/" + parts.joinToString("/")
    }

    /** [path] is one of [roots] or inside one. */
    fun under(path: String, roots: Set<String>) = roots.any { path == it || path.startsWith("$it/") }

    const val WORKSPACE = "/workspace"
    const val HOME = "/root"

    /** Folders that hold other apps' files, downloads, or the home folder. */
    val OUTSIDE = setOf("/sdcard", "/storage", "/mnt", "/media", "/data", "/root", "/home")

    private val HOME_VAR = Regex("^\\$(\\{HOME\\}|HOME(?![A-Za-z0-9_]))")
}

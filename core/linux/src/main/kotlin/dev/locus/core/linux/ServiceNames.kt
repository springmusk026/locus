package dev.locus.core.linux

/**
 * Names of the agent's background services (docs/design/linux-health.md, "Services and restarts"): which
 * names are allowed, how a project's service is told apart from another project's of the same name, and
 * the file its output goes to.
 */
object ServiceNames {
    /** The longest service name. */
    const val MAX = 64
    private val ALLOWED = Regex("[A-Za-z0-9._-]+")
    private const val HASH_BYTES = 6

    /**
     * Why [name] can't name a service, worded for the agent, or null when it can: letters, digits, `.`,
     * `_` and `-` only, not starting with a dot, at most [MAX] characters. It names the service's log file
     * and its job on a linked machine, so nothing else is let through.
     */
    fun problem(name: String): String? =
        if (name.length in 1..MAX && !name.startsWith(".") && ALLOWED.matches(name)) null
        else "'${name.take(MAX)}' isn't a valid service name: use 1–$MAX letters, digits, '.', '_' or '-', not starting with '.', e.g. \"web\"."

    /**
     * How the app addresses a service: its [name] outside projects, `<project folder>/<name>` in one. A
     * name has no `/`, so the part after the last one is always the name.
     */
    fun id(folder: String?, name: String): String = if (folder == null) name else "$folder/$name"

    /**
     * The log file's name (without `.log`) for service [name] of [folder]. Outside projects a valid name
     * keeps its plain name; a project's service gets a hash of its folder added, so two projects' "web"
     * don't share a log, and a name from before names were checked is hashed whole, so it can't name a path.
     */
    fun logName(folder: String?, name: String): String {
        val valid = problem(name) == null
        if (folder == null && valid) return name
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest("${folder.orEmpty()}\u0000$name".toByteArray())
            .take(HASH_BYTES).joinToString("") { "%02x".format(it) }
        return if (valid) "$name-$hash" else "service-$hash"
    }
}

package dev.locus.core.model

/**
 * The folder a command's build, test or check runs in: where the command starts, then each `cd` before it. Two runs of
 * `npm test` in two folders are two different checks, however alike the commands read (docs/design/task-receipt.md).
 */
object CheckFolder {
    const val WORKSPACE = "/workspace"

    private val STEP = Regex("&&|\\|\\||;|\n")
    private val WORDS = Regex("\\s+")

    /** The folder the last check in [line] runs in, for a command that starts in [from] (relative to the workspace). */
    fun of(line: String, from: String? = null): String {
        val start = from?.let { resolve(WORKSPACE, it) } ?: WORKSPACE
        var at = start
        var checked: String? = null
        // The folder outside each open bracket: `(cd web && npm test)` leaves the folder after it alone.
        val outside = ArrayDeque<String>()
        line.split(STEP).forEach { raw ->
            val step = raw.trim()
            repeat(step.takeWhile { it == '(' }.length) { outside.addLast(at) }
            target(step)?.let { at = resolve(at, it) }
            if (Verification.detect(step) != null) checked = at
            repeat(step.length - step.trimEnd(')').length) { at = outside.removeLastOrNull() ?: at }
        }
        return checked ?: at
    }

    /** [line] only changes the folder, so a shell that stays open is somewhere else after it. */
    fun onlyMoves(line: String): Boolean = line.split(STEP).all { target(it.trim()) != null }

    /** Where [step] goes when it's a `cd`; null for any other step. */
    private fun target(step: String): String? {
        val words = step.trimStart('(', ' ').trimEnd(')', ' ').split(WORDS)
        if (words.first() != "cd" && words.first() != "pushd") return null
        return words.drop(1).firstOrNull { it == "-" || !it.startsWith("-") }?.trim('"', '\'') ?: "~"
    }

    /** [path] seen from [base]. What only a shell can resolve (`~`, `$DIR`, `-`) stays as it's written. */
    private fun resolve(base: String, path: String): String {
        val whole = if (path.startsWith("/") || path.startsWith("~") || path.startsWith("$")) path else "$base/$path"
        val parts = mutableListOf<String>()
        whole.split('/').forEach { part ->
            when {
                part.isEmpty() || part == "." -> Unit
                part == ".." && parts.isNotEmpty() -> parts.removeAt(parts.lastIndex)
                else -> parts += part
            }
        }
        return parts.joinToString("/", prefix = if (whole.startsWith("/")) "/" else "")
    }
}

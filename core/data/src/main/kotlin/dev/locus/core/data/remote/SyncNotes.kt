package dev.locus.core.data.remote

/**
 * The paragraph that opens a sync note for the agent when files changed on both the phone and the machine: it must
 * tell the user, and not edit those files on the strength of what it last read.
 */
internal object SyncNotes {
    /** Paths named in full; the rest are counted. */
    const val MAX_LISTED = 20

    /**
     * Files changed on both sides. [resolved]: brought back by this sync, the phone's copy in the trash. [unresolved]:
     * left by this sync's up and not brought back (no sync back yet, or left out of it): the phone's copy is still on
     * the phone. [earlier]: brought back by an earlier sync (one cut off, or a link) without the agent being told.
     */
    data class Files(val resolved: List<String>, val unresolved: List<String>, val earlier: List<String>)

    /** "" when there is nothing to say. [ranWith]: the files the command ran with the machine's version of, said as "[what] … with". */
    fun important(alias: String, files: Files, ranWith: List<String>, what: String): String {
        val resolved = files.resolved.distinct()
        val unresolved = files.unresolved.distinct().filter { it !in resolved }
        val before = files.earlier.distinct().filter { it !in resolved && it !in unresolved }
        val all = resolved + unresolved + before
        if (all.isEmpty()) return ""
        val lines = mutableListOf("IMPORTANT: ${count(all.size)} changed on both the phone and $alias since the last sync: ${list(all)}.")
        if (ranWith.isNotEmpty()) {
            lines += "$what with $alias's version of ${if (ranWith.size == all.size) them(all.size) else list(ranWith)}, not the phone's."
        }
        val done = resolved + before
        if (done.isNotEmpty()) {
            val sentence = "$alias's version is now in the project. The phone's version is safe in the workspace trash; nothing was lost."
            lines += if (done.size == all.size) sentence else "For ${list(done)}, $sentence"
        }
        if (unresolved.isNotEmpty()) {
            val of = if (unresolved.size == all.size) "" else " of ${list(unresolved)}"
            lines += "The phone's version$of is still on the phone and wasn't copied to $alias."
        }
        if (before.isNotEmpty()) {
            val who = if (before.size == all.size) (if (before.size == 1) "It is" else "They are") else list(before) + if (before.size == 1) " is" else " are"
            lines += "$who from an earlier sync."
        }
        lines += "Tell the user, and compare the two versions before editing these files again."
        return "\n\n" + lines.joinToString("\n") + "\n\n"
    }

    private fun list(paths: List<String>) =
        paths.take(MAX_LISTED).joinToString() + if (paths.size > MAX_LISTED) " and ${paths.size - MAX_LISTED} more" else ""

    private fun count(n: Int) = if (n == 1) "1 file" else "$n files"

    private fun them(n: Int) = if (n == 1) "it" else "them"
}

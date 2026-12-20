package dev.locus.core.agent.home

import dev.locus.core.model.FileTrees
import java.io.File

/**
 * What the run that drafted a helper (agent_create) had read from outside (docs/design/taint.md, #708), kept in
 * [FILE] beside the draft's AGENT.md, one source per line, for the Library → Helpers review's warning. It is never
 * part of AGENT.md, so nothing of it reaches a helper's prompt, and approving the draft drops it.
 */
internal object AgentDraftTaint {
    const val FILE = ".locus-taint"

    private const val MAX_SOURCES = 32

    /** Records [sources] in the draft folder [dir]; nothing when there are none. */
    fun write(dir: File, sources: Collection<String>) {
        val clean = sources.map { it.trim() }.filter { it.isNotEmpty() && '\n' !in it }.distinct().sorted().take(MAX_SOURCES)
        if (clean.isNotEmpty()) File(dir, FILE).writeText(clean.joinToString("\n", postfix = "\n"))
    }

    /** The sources recorded in the draft folder [dir], sorted; empty when there are none. */
    fun read(dir: File): List<String> = File(dir, FILE).takeIf { it.isFile && !FileTrees.isLink(it) }
        ?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()?.sorted()?.take(MAX_SOURCES).orEmpty()

    /** Removes the record from [dir] before the draft becomes the active helper. */
    fun drop(dir: File) {
        File(dir, FILE).delete()
    }
}

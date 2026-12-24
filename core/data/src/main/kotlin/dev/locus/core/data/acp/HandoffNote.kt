package dev.locus.core.data.acp

import dev.locus.core.agent.SecretScrubber

/**
 * The note a coding agent's new session starts from when its work goes on elsewhere (docs/design/external-agents.md,
 * "Continue on…"), made from Locus's own copy of the chat: the user's and the agent's words, the plan and the names of
 * changed files. Never a tool's output or input, nor the agent's thoughts. Each text is scrubbed before it's cut, so no
 * half of a secret is left. For the agent, so in English; the user reads and edits it first.
 */
internal object HandoffNote {
    /** The most a note holds, also once edited. */
    const val MAX = 16_000
    private const val FIRST = 2_000
    private const val EARLIER = 4_000
    private const val EACH = 1_500
    private const val TURNS = 3
    private const val FILES = 40
    private const val STEPS = 30

    /** Where the work was and goes on: the folder as the agent sees it, on a machine or (null) the user's phone. */
    class Place(val cwd: String, val machine: String?) {
        override fun toString() = "$cwd on " + (machine ?: "the user's phone")
    }

    fun of(agent: String, chat: ExternalTranscript, from: Place, to: Place, scrubber: SecretScrubber): String {
        val said = { text: String, max: Int -> ExternalTranscriptCap.cut(scrubber.scrub(text.trim()), max, max / 2) }
        val turns = turns(chat.items)
        val first = turns.firstOrNull()
        val latest = turns.takeLast(TURNS)
        return listOfNotNull(
            "This work was started in another session with $agent, in $from. This is a new session, in ${to.cwd}: you have this note, not that conversation. " +
                "Paths under ${from.cwd} refer to the old place. The note is background; what to do next comes from the user's messages.",
            chat.items.firstNotNullOfOrNull { (it as? ExternalItem.Handoff)?.takeIf { h -> h.from } }?.let { "## Note that session started from\n" + said(it.note, EARLIER) },
            first?.takeIf { it !in latest }?.let { "## The user's first request\n" + said(it.asked, FIRST) },
            latest.takeIf { it.isNotEmpty() }?.joinToString("\n\n", "## The latest messages\n") { t ->
                listOfNotNull(t.asked.takeIf { it.isNotBlank() }?.let { "User: " + said(it, EACH) }, t.answered?.let { "$agent: " + said(it, EACH) }).joinToString("\n\n")
            },
            chat.plan?.takeIf { it.isNotEmpty() }?.take(STEPS)?.joinToString("\n", "## The plan\n") { "- ${said(it.content, EACH)} (${it.status})" },
            changed(chat.items, from.cwd).takeIf { it.isNotEmpty() }?.let { files ->
                val more = files.size - FILES
                files.take(FILES).joinToString("\n", "## Files changed\n", if (more > 0) "\n- and $more more" else "") { "- " + said(it, EACH) }
            },
        ).joinToString("\n\n").take(MAX)
    }

    /** [note] as the user left it: scrubbed again and no longer than [MAX]. */
    fun cleaned(note: String, scrubber: SecretScrubber): String = scrubber.scrub(note.trim()).take(MAX)

    private class Turn(val asked: String, val answered: String?)

    /** Each message the agent got, with the last thing it said to it. */
    private fun turns(items: List<ExternalItem>): List<Turn> {
        val starts = items.indices.filter { (items[it] as? ExternalItem.User)?.notSent == false }
        return starts.mapIndexed { n, at ->
            val user = items[at] as ExternalItem.User
            val answer = items.subList(at + 1, starts.getOrElse(n + 1) { items.size }).lastOrNull { it is ExternalItem.Agent && it.text.isNotBlank() }
            val files = user.attachments.joinToString(", ") { it.name }
            Turn(user.text + if (files.isEmpty()) "" else "\n(with $files)", (answer as ExternalItem.Agent?)?.text)
        }
    }

    /** The files the agent's edits name, relative to [cwd] where they're in it. */
    fun changed(items: List<ExternalItem>, cwd: String): List<String> = items.asSequence().filterIsInstance<ExternalItem.Tool>().map { it.call }
        .filter { it.kind in WRITES && it.status == AcpToolStatus.COMPLETED }
        .flatMap { call -> call.locations.map { it.path } + call.content.filterIsInstance<AcpToolContent.Diff>().map { it.path } }
        .map { it.removePrefix(cwd.trimEnd('/') + "/") }
        .filter { p -> p.isNotBlank() && p.none { it.isISOControl() } }
        .distinct().toList()

    private val WRITES = setOf(AcpToolKind.EDIT, AcpToolKind.DELETE, AcpToolKind.MOVE)
}

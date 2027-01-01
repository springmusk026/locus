package dev.locus.feature.chat

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.export.ShareCopies
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.Verification
import dev.locus.core.model.toolLabel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A chat as Markdown, for sharing: the title and date, then "You:" and "Locus:" turns. It is built
 * from the transcript rows the chat shows ([ChatItem]), so it holds the active branch only and
 * nothing the user can't see: no reasoning, no tool arguments or results, no helper transcripts.
 * Tool steps become one-line labels ("Ran `python3 fib.py`"), attachments are listed by name, and
 * every key, password and token is replaced with [REDACTED] ([redactTokens]). Under the date a line says whose turns
 * an AI wrote, when there are any ([hasAiText], docs/design/ai-marks.md). Its own words ([ExportWords]) are
 * in the app's language when the share sheet makes it ([exportWords]); English by default.
 */
internal object ChatExport {

    const val REDACTED = ShareCopies.REDACTED

    /**
     * The scrubber's patterns without the vault's values, for tests and previews. What the user shares goes through
     * the vault's scrubber ([ShareCopies.forSharing], reached with [exportScrub]).
     */
    val PATTERNS_ONLY: SecretScrubber = ShareCopies.scrubberFor(emptyList())

    fun markdown(
        title: String,
        startedAt: Long,
        items: List<ChatItem>,
        zone: ZoneId = ZoneId.systemDefault(),
        words: ExportWords = ExportWords(),
        scrubber: SecretScrubber = PATTERNS_ONLY,
    ): String {
        val out = StringBuilder()
        out.append("# ").append(title.ifBlank { words.untitled }.lineSequence().first()).append("\n\n")
        if (startedAt > 0) out.append("_").append(words.dated.format(words.date(startedAt, zone))).append("_\n")
        else out.append("_").append(words.undated).append("_\n")
        if (hasAiText(items)) out.append("\n_").append(words.ai.format(words.locus)).append("_\n")

        var speaker: String? = null
        var inSteps = false
        fun paragraph(text: String) {
            inSteps = false
            out.append("\n").append(text.trimEnd()).append("\n")
        }
        fun speak(who: String) {
            if (speaker == who) return
            speaker = who
            inSteps = false
            out.append("\n**").append(words.speaker.format(who)).append("**\n")
        }
        fun step(line: String) {
            if (!inSteps) out.append("\n")
            inSteps = true
            out.append("- ").append(line).append("\n")
        }

        items.forEach { item ->
            when (item) {
                is ChatItem.User -> if (item.ranAnyway != null) {
                    speaker = null
                    paragraph("_" + words.ranAnyway.format(oneLine(item.ranAnyway)) + "_")
                } else {
                    speaker = null
                    speak(words.you)
                    // The passages it quoted, as `>` blocks above its words (docs/design/quote-reply.md).
                    if (item.quotes.isNotEmpty()) paragraph(dev.locus.core.agent.QuoteWords.markdown(item.quotes, ""))
                    if (item.text.isNotBlank()) paragraph(item.text)
                    if (item.attachments.isNotEmpty()) paragraph(words.attached.format(item.attachments.joinToString(", ") { code(it.name) }))
                }
                is ChatItem.Checkpoint -> {
                    speaker = null
                    paragraph("_" + words.summarised + "_")
                }
                is ChatItem.Assistant -> {
                    val pictures = item.pictures.shownPictures()
                    if (item.text.isNotBlank() || pictures.isNotEmpty()) speak(words.locus)
                    if (item.text.isNotBlank()) paragraph(if (item.nothingNew) words.nothingNew else item.text)
                    if (pictures.isNotEmpty()) paragraph(words.attached.format(pictures.joinToString(", ") { code(it.name) }))
                }
                is ChatItem.ToolCall -> {
                    speak(words.locus)
                    step(stepLabel(item, words))
                }
                is ChatItem.Note -> {
                    speak(words.locus)
                    step(
                        oneLine(
                            when {
                                item.ranAnyway -> words.ranAnyway.format(item.text)
                                item.approvedProposal -> words.approved.format(item.text)
                                item.followUp -> words.followUp.format(item.text)
                                else -> item.text
                            },
                        ),
                    )
                }
                is ChatItem.Plan -> {
                    speak(words.locus)
                    paragraph(words.plan.format("**${item.plan.title}**") + "\n\n" + item.plan.steps.mapIndexed { i, s -> "${i + 1}. ${oneLine(s)}" }.joinToString("\n"))
                }
                is ChatItem.SentFile -> {
                    speak(words.locus)
                    step(words.sent.format(code(item.path.substringAfterLast('/'))))
                }
                is ChatItem.ProviderDraft -> {
                    speak(words.locus)
                    step(words.providerDraft.format(code(item.name), item.host, words.modelsPage))
                }
                is ChatItem.TaskDraft -> {
                    speak(words.locus)
                    step(words.taskDraft.format(code(item.proposal.name)))
                }
                is ChatItem.FollowUpSet -> {
                    speak(words.locus)
                    step(words.followUpSet.format(oneLine(item.reason)))
                }
                is ChatItem.Verification -> {
                    speak(words.locus)
                    step(words.field.format(stepLabel(item.call, words), words.check(item.outcome)))
                }
                // A card holding only notes about untracked commands has no files to list.
                is ChatItem.Changes -> if (item.files.isNotEmpty()) {
                    speak(words.locus)
                    item.files.forEach { f -> step((if (f.undone) words.changedUndone else words.changed).format(code(f.path), words.change(f))) }
                }
                is ChatItem.Receipt -> {
                    speaker = null
                    paragraph(words.receipt(item.receipt))
                }
                // Reasoning stays private; turn ends carry only branch controls; what was noted is the user's memory
                // (its memory_save step is exported as a step like any other).
                is ChatItem.Thought, is ChatItem.TurnEnd, is ChatItem.Noted -> Unit
            }
        }
        return redactTokens(out.toString(), scrubber)
    }

    /** Whether a model wrote any of what the export of [items] says: a reply, a plan or narration between steps. */
    fun hasAiText(items: List<ChatItem>): Boolean = items.any { item ->
        when (item) {
            is ChatItem.Assistant -> item.text.isNotBlank() || item.pictures.shownPictures().isNotEmpty()
            is ChatItem.Note -> item.byModel
            is ChatItem.Plan -> true
            else -> false
        }
    }

    /**
     * A tool step as one line, from the same wording the chat uses, minus anything that could be a
     * secret: what was typed into a page is never repeated, and key=value secrets are blanked.
     */
    fun stepLabel(item: ChatItem.ToolCall, words: ExportWords = ExportWords()): String {
        val done = item.result != null
        val label = when (item.name) {
            "browser_type" -> if (done) words.typed else words.type
            else -> words.tool(item.name, item.argumentsJson, done)
        }
        val failed = item.result?.isError == true
        val line = redactAssignments(oneLine(label))
        return if (failed) words.failed.format(line) else if (!done) words.notRun.format(line) else line
    }

    /** A file name for the export: the title made safe, and the chat's date. */
    fun fileName(title: String, startedAt: Long, extension: String, zone: ZoneId = ZoneId.systemDefault()): String {
        val base = title.lineSequence().firstOrNull().orEmpty().replace(UNSAFE_NAME, " ").replace(SPACES, " ").trim().take(60).trim()
            .ifBlank { "Chat" }
        val date = if (startedAt > 0) " " + FILE_DATE.format(Instant.ofEpochMilli(startedAt).atZone(zone)) else ""
        return "$base$date.$extension"
    }

    /**
     * [text] with every secret replaced by [REDACTED]: first the export's own rules ([TOKENS], which keep a private
     * key's BEGIN line so the reader sees what was there), then [scrubber], the one every other scrubber in Locus uses
     * (the vault's values, `password=…`, `DB_PASSWORD=…`, `Authorization:`, AWS keys, and the shapes of known tokens).
     */
    fun redactTokens(text: String, scrubber: SecretScrubber = PATTERNS_ONLY): String =
        scrubber.scrub(TOKENS.fold(text) { acc, regex -> acc.replace(regex) { m -> (m.groups[1]?.value ?: "") + REDACTED } })

    /** Blanks the value of `password=…`, `token: …` and the like (used for tool labels, which echo arguments). */
    fun redactAssignments(text: String): String = ASSIGNMENT.replace(text) { m -> m.groupValues[1] + REDACTED }

    private fun oneLine(text: String): String = text.trim().replace(NEWLINES, " ").let { if (it.length > 200) it.take(199).trimEnd() + "…" else it }

    private fun code(name: String) = "`" + name.replace("`", "'") + "`"

    /**
     * A changed file as the English export ([ExportWords]) says it; a shared export in another language
     * uses the screen's [changeSummary]. "New · 121 lines", "Deleted", "+12 −3".
     */
    internal fun changeSummaryEnglish(change: TrackedChange): String {
        fun lines(n: Int) = if (n == 1) "1 line" else "${formatCount(n)} lines"
        return when {
            change.isDirectory -> when (change.kind) {
                TrackedChange.Kind.CREATED -> "New folder"
                TrackedChange.Kind.DELETED -> "Folder deleted"
                TrackedChange.Kind.MODIFIED -> "Folder"
            }
            change.binary -> when (change.kind) {
                TrackedChange.Kind.CREATED -> "New binary file"
                TrackedChange.Kind.DELETED -> "Binary file deleted"
                TrackedChange.Kind.MODIFIED -> "Binary file changed"
            }
            change.kind == TrackedChange.Kind.CREATED -> if (change.added > 0) "New · ${lines(change.added)}" else "New · empty"
            change.kind == TrackedChange.Kind.DELETED -> if (change.removed > 0) "Deleted · ${lines(change.removed)}" else "Deleted"
            else -> lineCounts(change.added, change.removed) ?: "No line changes"
        }
    }

    /** The English export's date, "31 October 2026, 09:00"; a shared export uses the app's language ([exportWords]). */
    internal val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm", Locale.ENGLISH) // design-exception: the English export's fixed wording
    // A file name, not text to read: the same in every language.
    private val FILE_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ENGLISH) // design-exception: machine format for file names
    private val UNSAFE_NAME = Regex("[\\\\/:*?\"<>|\\p{Cntrl}`]")
    private val SPACES = Regex("\\s+")
    // Starts only where a run of spaces does, so a long run without a line break is read once.
    private val NEWLINES = Regex("(?<![^\\S\\n])[^\\S\\n]*+\\n\\s*+")
    // Every quantifier over the text is possessive or bounded, so crafted text costs one pass (#685).
    private val ASSIGNMENT = Regex(
        "(?i)((?:api[_-]?key|apikey|access[_-]?token|auth[_-]?token|token|secret|client[_-]?secret|password|passwd|pwd|authorization)\\s*+[=:]\\s*+[\"']?)(?:(?:bearer|basic|token)\\s++)?[^\\s\"'&,;]++",
    )

    /**
     * The export's own rules, before the scrubber: a private key keeps its BEGIN line (its body, headers and END line
     * go), and Slack's `xoxo-` tokens, which the scrubber's shapes don't list.
     */
    private val TOKENS = listOf(
        Regex("(-----BEGIN [A-Z ]{0,40}?PRIVATE KEY-----)(?:[^-]++|-(?!----(?:BEGIN|END) )){0,4096}+-----END [A-Z ]{0,40}?PRIVATE KEY-----"),
        Regex("()\\bxox[abposr]-[A-Za-z0-9-]{10,}+"),
    )
}

/**
 * The words a Markdown export is written in: English by default (the strings the core writes, which
 * tests compare); [exportWords] gives the same set in the app's language. Each format string takes
 * the values named in its English.
 */
internal class ExportWords(
    val untitled: String = "Chat",
    /** "%1$s · exported from Locus", with the chat's date. */
    val dated: String = "%1\$s · exported from Locus",
    val undated: String = "Exported from Locus",
    /** "AI wrote the parts marked %1$s.", with [locus]. */
    val ai: String = "AI wrote the parts marked %1\$s.",
    /** "%1$s:", a speaker's name before their turn. */
    val speaker: String = "%1\$s:",
    val you: String = "You",
    val locus: String = "Locus",
    val attached: String = "Attached: %1\$s",
    val summarised: String = "Earlier messages were summarised here to save space.",
    val ranAnyway: String = "You ran the blocked call anyway: %1\$s",
    val approved: String = "You approved it in Needs you: %1\$s",
    val plan: String = "Proposed a plan: %1\$s",
    val sent: String = "Sent you %1\$s",
    /** The provider's name, its host and [modelsPage]. */
    val providerDraft: String = "Drafted provider %1\$s (%2\$s) for review in %3\$s",
    val modelsPage: String = "Settings → Models and network",
    /** The proposed task's name. */
    val followUp: String = "Follow-up: %1\$s",
    val nothingNew: String = "Locus looked again and found nothing new.",
    val followUpSet: String = "Set a follow-up: %1\$s",
    val taskDraft: String = "Drafted the task %1\$s for review in Tasks",
    /** The file and its change ("+12 −3"). */
    val changed: String = "Changed %1\$s (%2\$s)",
    val changedUndone: String = "Changed %1\$s (%2\$s, undone)",
    val failed: String = "%1\$s (failed)",
    val notRun: String = "%1\$s (not run)",
    val typed: String = "Typed into the page",
    val type: String = "Type into the page",
    /** "%1$s: %2$s", a label and its value. */
    val field: String = "%1\$s: %2\$s",
    val date: (Long, ZoneId) -> String = { millis, zone -> ChatExport.DATE.format(Instant.ofEpochMilli(millis).atZone(zone)) },
    val tool: (name: String, argumentsJson: String, done: Boolean) -> String = { name, args, done -> toolLabel(name, args, done = done) },
    val check: (Verification.Outcome) -> String = { Verification.title(it).lowercase() },
    val change: (TrackedChange) -> String = ChatExport::changeSummaryEnglish,
    val receipt: (TaskReceipt) -> String = dev.locus.core.agent.TaskReceipts::exportText,
)

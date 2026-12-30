package dev.locus.feature.library

import android.content.res.Resources
import dev.locus.core.agent.EarlierChats
import dev.locus.core.agent.FileOrigin
import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.agent.home.MemoryProvenance
import dev.locus.core.agent.home.MemoryTrust
import dev.locus.core.data.repository.MemoryChat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * What Library → Memory shows about where a note came from (docs/design/memory-search.md): who saved
 * it, when, the chat it was saved in (a link when that chat still exists), and a warning when the run
 * that saved it had read outside content.
 */
internal data class MemoryOriginView(
    /** A [MemoryAuthor]. */
    val by: String,
    /** "Saved by you", "Saved by Locus in a chat", "Saved by Locus after a task", or that it isn't known. */
    val who: String,
    /** The date and time, in the user's locale: "2 Nov 2026, 14:05"; null when only the file's own time is known, not when it was saved. */
    val date: String?,
    /** The chat to open; null when it wasn't saved in one or that chat is gone. */
    val chat: MemoryChat?,
    /** Said instead of a link when the chat it was saved in has been deleted. */
    val chatGone: Boolean,
    /** Set when it was saved while reading outside content. */
    val warning: String?,
    /** A tidy-up merge's sources, by name ("coffee, coffee prefs"); null for any other note. */
    val mergedFrom: String? = null,
) {
    /** Who and when on one line: "Saved by you · 2 Nov 2026, 14:05"; who alone without a date. */
    fun line(resources: Resources): String = date?.let { resources.getString(R.string.library_memory_origin, who, it) } ?: who
}

internal fun memoryOriginView(
    resources: Resources,
    origin: MemoryProvenance,
    /** The chat it was saved in, when that chat still exists. */
    chat: MemoryChat?,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): MemoryOriginView {
    val savedInChat = origin.chatId != null && origin.by != MemoryAuthor.USER
    val who = resources.getString(
        when (origin.by) {
            MemoryAuthor.USER -> R.string.library_memory_saved_by_you
            MemoryAuthor.REFLECTION -> R.string.library_memory_saved_after_task
            MemoryAuthor.TIDY -> R.string.library_memory_saved_by_tidy
            MemoryAuthor.IMPORT -> R.string.library_memory_saved_from_import
            // The record of where it came from couldn't be read (AgentHome.provenance).
            MemoryTrust.UNKNOWN_ORIGIN -> R.string.library_memory_saved_by_unknown
            else -> if (savedInChat) R.string.library_memory_saved_in_chat else R.string.library_memory_saved_by_locus
        },
    )
    val date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withLocale(locale)
        .format(Instant.ofEpochMilli(origin.savedAt).atZone(zone))
    val warning = if (!origin.tainted) null else resources.getString(R.string.library_memory_tainted, taintSources(resources, origin.taintedBy))
    return MemoryOriginView(
        by = origin.by,
        who = who,
        date = date.takeUnless { origin.by == MemoryTrust.UNKNOWN_ORIGIN },
        chat = chat?.takeIf { savedInChat },
        chatGone = savedInChat && chat == null,
        warning = warning,
        mergedFrom = origin.mergedFrom.takeIf { it.isNotEmpty() }?.joinToString(resources.getString(R.string.library_memory_taint_separator)) { it.replace('-', ' ') },
    )
}

/** The outside content a run had read, as kinds a person recognises: "a web page, an email". */
internal fun taintSources(resources: Resources, tools: List<String>): String = tools.map { tool ->
    when {
        tool == "web_search" -> resources.getString(R.string.library_memory_taint_search)
        // Only an imported chat makes these outside content (docs/design/import-chats.md).
        tool == "chat_history_read" || tool == "chat_history_search" -> resources.getString(R.string.library_memory_taint_imported_chat)
        tool == "fetch_url" || tool == "web_read" || tool == "wikipedia" || tool.startsWith("browser_") -> resources.getString(R.string.library_memory_taint_web_page)
        tool.startsWith("email_") -> resources.getString(R.string.library_memory_taint_email)
        tool.startsWith("github_") -> "GitHub"
        tool.startsWith("mcp_") || tool.startsWith("connector_") -> resources.getString(R.string.library_memory_taint_connector)
        tool == "run_command" || tool.startsWith("linux_") || tool.startsWith("ssh_") || FileOrigin.isOwnOutput(tool) -> resources.getString(R.string.library_memory_taint_command)
        tool == EarlierChats.SOURCE -> resources.getString(R.string.library_memory_taint_earlier_chat)
        // The record of where the note came from couldn't be read.
        tool == MemoryTrust.UNKNOWN_ORIGIN -> resources.getString(R.string.library_memory_taint_outside)
        tool.startsWith("agent_") -> resources.getString(R.string.library_memory_taint_helper)
        // A run that read a note saved after outside content (docs/design/taint.md, "Memory notes from outside content").
        tool.startsWith(MemoryTrust.SOURCE_PREFIX) -> resources.getString(R.string.library_memory_taint_memory_note)
        // A workspace file that came from outside (docs/design/taint.md, "Files from outside").
        tool.startsWith(FileOrigin.SOURCE_PREFIX) -> resources.getString(R.string.library_memory_taint_file)
        // A tool Locus has no words for is named by its id.
        else -> tool.replace('_', ' ')
    }
}.distinct().joinToString(resources.getString(R.string.library_memory_taint_separator)).ifEmpty { resources.getString(R.string.library_memory_taint_outside) }

package dev.locus.feature.chat

import android.content.res.Resources
import dev.locus.core.designsystem.wordList
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.DiscoveryTools
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** What a step did, as the work line counts it, in the order the line says it. */
internal enum class WorkKind { READ, SEARCHED, PAGES, BROWSER, CHANGED, COMMANDS, LOOKED, OTHER }

/** One finished step: its [kind], and what it was about ([subject]: a file, an address), so the same file read twice is one. */
internal data class Work(val kind: WorkKind, val subject: String? = null)

/**
 * A turn's work in one line (docs/design/chat-steps.md): "Read 1 file, changed 3 files, ran 2 commands". Three kinds at
 * most, what changed something first; the rest are "4 other steps". Looking for
 * the files ([WorkKind.LOOKED]) is part of reading and changing them, so it isn't said. [steps] counts them all, for a turn whose work has
 * nothing to name yet.
 */
internal fun workLine(resources: Resources, work: List<Work>, steps: Int): String {
    val counts = work.groupBy { it.kind }.mapValues { (_, w) -> w.count { it.subject == null } + w.mapNotNull { it.subject }.distinct().size }
    val named = NAMED_FIRST.filter { it in counts }.take(MAX_KINDS).sorted()
    val other = counts.filterKeys { it !in named && it != WorkKind.LOOKED }.values.sum()
    if (named.isEmpty()) return resources.getQuantityString(R.plurals.chat_screen_steps, steps, steps)
    val parts = named.map { workPart(resources, it, counts.getValue(it)) } +
        listOfNotNull(other.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_work_other, it, it) })
    return resources.wordList(parts).replaceFirstChar { it.titlecase(resources.configuration.locales[0]) }
}

/** What to name when there are more than [MAX_KINDS] kinds. */
private val NAMED_FIRST = listOf(WorkKind.CHANGED, WorkKind.COMMANDS, WorkKind.READ, WorkKind.PAGES, WorkKind.SEARCHED, WorkKind.BROWSER)
private const val MAX_KINDS = 3

private fun workPart(resources: Resources, kind: WorkKind, n: Int): String = when (kind) {
    WorkKind.READ -> resources.getQuantityString(R.plurals.chat_work_read, n, n)
    WorkKind.SEARCHED -> resources.getString(R.string.chat_work_searched)
    WorkKind.PAGES -> resources.getQuantityString(R.plurals.chat_work_pages, n, n)
    WorkKind.BROWSER -> resources.getString(R.string.chat_work_browser)
    WorkKind.CHANGED -> resources.getQuantityString(R.plurals.chat_work_changed, n, n)
    WorkKind.COMMANDS -> resources.getQuantityString(R.plurals.chat_work_commands, n, n)
    WorkKind.LOOKED, WorkKind.OTHER -> resources.getQuantityString(R.plurals.chat_work_other, n, n)
}

/** What Locus's own [calls] did. One that hasn't ended, was declined or failed did nothing to count; a command that ended with an error still ran. */
internal fun workOf(calls: List<ChatItem.ToolCall>): List<Work> = calls.mapNotNull { call ->
    val result = call.result ?: return@mapNotNull null
    val (name, json) = DiscoveryTools.unwrap(call.name, call.argumentsJson)
    val kind = workKind(name)
    val refused = result.decision in REFUSED
    if (refused || (result.isError && kind != WorkKind.COMMANDS)) null else Work(kind, SUBJECT[kind]?.let { keys -> argument(json, keys) })
}

private val REFUSED = setOf(ApprovalDecision.USER_DENIED, ApprovalDecision.POLICY_DENIED, ApprovalDecision.REVIEWER_DENIED)

private fun workKind(name: String): WorkKind = when {
    name == "read_file" -> WorkKind.READ
    name in LOOKS_FOR_FILES -> WorkKind.LOOKED
    name in CHANGES_FILES -> WorkKind.CHANGED
    name in RUNS_COMMANDS -> WorkKind.COMMANDS
    name == "web_search" -> WorkKind.SEARCHED
    name in READS_PAGES -> WorkKind.PAGES
    name.isBrowserTool() -> WorkKind.BROWSER
    else -> WorkKind.OTHER
}

private val LOOKS_FOR_FILES = setOf("search_files", "find_files", "list_files")
private val CHANGES_FILES = setOf("write_file", "edit_file", "multi_edit", "delete_path", "move_path", "copy_path", dev.locus.core.model.GitTools.RESTORE_FILE)
private val RUNS_COMMANDS = setOf("run_command", "ssh_exec", "ssh_job_start")
private val READS_PAGES = setOf("web_read", "fetch_url")

/** The arguments that name what a kind of step is about, the first one present counting. */
private val SUBJECT = mapOf(WorkKind.READ to listOf("path"), WorkKind.CHANGED to listOf("path", "to"), WorkKind.PAGES to listOf("url"))

private fun argument(json: String, keys: List<String>): String? {
    val args = runCatching { Json.parseToJsonElement(json) as JsonObject }.getOrNull() ?: return null
    return keys.firstNotNullOfOrNull { (args[it] as? JsonPrimitive)?.contentOrNull }
}

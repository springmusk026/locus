package dev.locus.feature.library

import android.content.res.Resources
import dev.locus.core.agent.home.SkillChange
import dev.locus.core.agent.home.SkillNote
import dev.locus.core.designsystem.lowercaseFirst

/*
 * The skill review in the app's language: what a skill may do, which hosts, what it installs, the warnings
 * and what an update changes. core/agent keeps the English for the model and the logs (SkillScope.describe,
 * SkillReview's lists, SkillManifestDiff.lines); these word the same data (docs/design/localization.md).
 */

/** What each tool group of a manifest lets a skill do ([dev.locus.core.agent.SkillScope.GROUPS]). */
private val GROUP_TEXT: Map<String, Int> = mapOf(
    "files.read" to R.string.library_skill_can_files_read,
    "files.write" to R.string.library_skill_can_files_write,
    "linux" to R.string.library_skill_can_linux,
    "web" to R.string.library_skill_can_web,
    "browser" to R.string.library_skill_can_browser,
    "ssh" to R.string.library_skill_can_ssh,
    "memory" to R.string.library_skill_can_memory,
    "mcp" to R.string.library_skill_can_mcp,
    "connectors" to R.string.library_skill_can_connectors,
    "library" to R.string.library_skill_can_library,
    "helpers" to R.string.library_skill_can_helpers,
    "email" to R.string.library_skill_can_email,
    "github" to R.string.library_skill_can_github,
    "netlify" to R.string.library_skill_can_netlify,
    "vercel" to R.string.library_skill_can_vercel,
    "cloudflare" to R.string.library_skill_can_cloudflare,
    "supabase" to R.string.library_skill_can_supabase,
    "render" to R.string.library_skill_can_render,
    "device" to R.string.library_skill_can_device,
    "notify" to R.string.library_skill_can_notify,
)

/** Whether every tool group has its words (checked by the tests against SkillScope.GROUPS). */
internal fun hasGroupText(group: String): Boolean = group in GROUP_TEXT

/** One capability: "Can read files in your workspace", "Can use the MCP server “files”". */
internal fun capabilityText(res: Resources, capability: String): String {
    val id = capability.substringAfter(':', "")
    return when {
        capability.startsWith("mcp:") -> res.getString(R.string.library_skill_can_mcp_one, id)
        capability.startsWith("connector:") -> res.getString(R.string.library_skill_can_connector_one, id)
        capability.startsWith("ssh:") -> res.getString(R.string.library_skill_can_ssh_one, id)
        else -> GROUP_TEXT[capability]?.let(res::getString) ?: res.getString(R.string.library_skill_can_tool, capability)
    }
}

/** One `network` entry: "Can contact any website", "Can contact example.com and its subdomains". */
internal fun hostText(res: Resources, host: String): String = when {
    host == "*" -> res.getString(R.string.library_skill_can_any_host)
    host.startsWith("*.") -> res.getString(R.string.library_skill_can_subdomains, host.removePrefix("*."))
    else -> res.getString(R.string.library_skill_can_host, host)
}

/** "apk:jq" → "Alpine package jq"; with [unpinned], "(not pinned)" after it. */
internal fun dependencyText(res: Resources, dependency: String, unpinned: Boolean = false): String {
    val v = dependency.substringAfter(':')
    val text = when (dependency.substringBefore(':')) {
        "apk" -> res.getString(R.string.library_skill_dep_apk, v)
        "npm" -> res.getString(R.string.library_skill_dep_npm, v)
        "pip" -> res.getString(R.string.library_skill_dep_pip, v)
        "skill" -> res.getString(R.string.library_skill_dep_skill, v)
        else -> dependency
    }
    return if (unpinned) res.getString(R.string.library_skill_dep_unpinned, text) else text
}

/** A warning on the review sheet ([SkillNote.english]). */
internal fun noteText(res: Resources, note: SkillNote): String = when (note) {
    SkillNote.Undeclared -> res.getString(R.string.library_skill_note_undeclared)
    SkillNote.LinuxUnlimited -> res.getString(R.string.library_skill_note_linux)
    is SkillNote.Unpinned -> res.getString(R.string.library_skill_note_unpinned, note.packages.joinToString())
    is SkillNote.AllowedTools -> res.getString(R.string.library_skill_note_allowed_tools, note.tools)
    SkillNote.NoVersion -> res.getString(R.string.library_skill_note_no_version)
    is SkillNote.HiddenRemoved -> res.getQuantityString(R.plurals.library_skill_note_hidden_removed, note.count, note.count)
    is SkillNote.HiddenInFile -> res.getQuantityString(R.plurals.library_skill_note_hidden_in_file, note.count, note.path, note.count)
}

/** One line of what an update changes ([SkillChange.english]). */
internal fun changeText(res: Resources, change: SkillChange): String {
    fun lower(s: String) = s.lowercaseFirst(res.configuration.locales[0])
    return when (change) {
        SkillChange.NowUndeclared -> res.getString(R.string.library_skill_change_undeclared)
        is SkillChange.AddedCapability -> res.getString(R.string.library_skill_change_new, lower(capabilityText(res, change.capability)))
        is SkillChange.AddedHost -> res.getString(R.string.library_skill_change_new, lower(hostText(res, change.host)))
        is SkillChange.AddedDependency -> res.getString(R.string.library_skill_change_new_dependency, dependencyText(res, change.dependency))
        SkillChange.NowDeclared -> res.getString(R.string.library_skill_change_declared)
        is SkillChange.RemovedCapability -> res.getString(R.string.library_skill_change_removed, lower(capabilityText(res, change.capability)))
        is SkillChange.RemovedHost -> res.getString(R.string.library_skill_change_removed, lower(hostText(res, change.host)))
        is SkillChange.RemovedDependency -> res.getString(R.string.library_skill_change_removed_dependency, dependencyText(res, change.dependency))
    }
}

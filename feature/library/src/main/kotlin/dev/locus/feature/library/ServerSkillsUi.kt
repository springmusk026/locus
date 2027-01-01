package dev.locus.feature.library

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.mcp.LocalMcpHealth
import dev.locus.core.data.mcp.McpServerSkill
import dev.locus.core.data.mcp.McpSkillList
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone

// Library → Connectors → a connector: the skills its server provides (docs/design/mcp-connectors.md, "Skills from servers").
// The review of one is in ServerSkillReview.kt.

/** The skills on [entry]'s page, looked up when it opens, and again once a local server has started or a remote one has its key or another one. Nothing for a server that has none to offer. */
@Composable
internal fun ServerSkills(entry: ConnectorEntry, model: ServerSkillsModel, onOpen: (McpServerSkill) -> Unit) {
    val id = entry.connector.id
    LaunchedEffect(id, entry.health is LocalMcpHealth.Running, entry.hasSecret) { model.keepFresh(id) }
    val lists by model.lists.collectAsStateWithLifecycle()
    lists[id]?.takeIf { it.shown }?.let { ServerSkillsList(it, onOpen, onRetry = { model.refresh(id) }) }
}

@Composable
internal fun ServerSkillsList(list: McpSkillList, onOpen: (McpServerSkill) -> Unit, onRetry: () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
    SectionLabel(stringResource(R.string.library_serverskills_title), large = true)
    SupportingText(stringResource(R.string.library_serverskills_intro))
    ShortList(list.skills) { SkillOfServerRow(it, onOpen = { onOpen(it) }) }
    val note = if (list.phase == McpSkillList.Phase.READY) R.string.library_serverskills_empty.takeIf { list.skills.isEmpty() } else phaseNote(list.phase)
    note?.let { SupportingText(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    if (list.phase == McpSkillList.Phase.FAILED) SheetFailure(stringResource(R.string.library_serverskills_failed), list.error.orEmpty(), onRetry)
}

/** What a listing that isn't a whole one says about the skills shown; null when nothing does, or (a failure) more has to be said. */
internal fun phaseNote(phase: McpSkillList.Phase): Int? = when (phase) {
    McpSkillList.Phase.LOADING -> R.string.library_serverskills_loading
    McpSkillList.Phase.PARTIAL -> R.string.library_serverskills_partial
    McpSkillList.Phase.NOT_OFFERED -> R.string.library_serverskills_not_offered
    McpSkillList.Phase.STOPPED -> R.string.library_serverskills_stopped
    McpSkillList.Phase.CHECKING, McpSkillList.Phase.READY, McpSkillList.Phase.FAILED -> null
}

/** How many rows [ShortList] draws at first, and adds at each tap. */
internal const val ROWS = 50

/** [items] in one joined list, the rest after a tap: a server decides how many there are, and a sheet draws every row it is given. */
@Composable
internal fun <T> ShortList(items: List<T>, row: @Composable (T) -> Unit) {
    if (items.isEmpty()) return
    var drawn by rememberSaveable { mutableIntStateOf(ROWS) }
    JoinedList { items.take(drawn).forEach { piece { row(it) } } }
    val more = (items.size - drawn).coerceAtMost(ROWS)
    if (more > 0) TextButton(onClick = { drawn += ROWS }) { Text(pluralStringResource(R.plurals.library_serverskills_show_more, more, more)) }
}

@Composable
private fun SkillOfServerRow(skill: McpServerSkill, onOpen: () -> Unit) {
    val state = stringResource(
        when (skill.state) {
            McpServerSkill.State.NEW -> R.string.library_serverskills_new
            McpServerSkill.State.APPROVED -> R.string.library_serverskills_approved
            McpServerSkill.State.CHANGED -> R.string.library_serverskills_changed
            McpServerSkill.State.REVIEW -> R.string.library_badge_needs_review
            McpServerSkill.State.UNUSABLE -> R.string.library_serverskills_unusable
        },
    )
    val calm = skill.state == McpServerSkill.State.APPROVED || skill.state == McpServerSkill.State.NEW
    LibraryRow(
        title = skill.label,
        subtitle = skill.description,
        onClick = onOpen,
        leading = { KindIcon(LibraryKind.SKILLS, null) },
        note = state.takeIf { !calm },
        fact = listOfNotNull(state.takeIf { calm }, sizeOf(skill)).joinToString(" · ").ifEmpty { null },
    )
}

/** "3 files · 12 kB"; null when the server doesn't say what it is made of. */
@Composable
private fun sizeOf(skill: McpServerSkill): String? = skill.fileCount.takeIf { it > 0 }?.let { n ->
    pluralStringResource(R.plurals.library_serverskills_files, n, n, Formatter.formatShortFileSize(LocalContext.current, skill.bytes))
}

/** What waits in a connector's skills, in one line; null when nothing does. */
@Composable
internal fun skillChangesSummary(list: McpSkillList?): String? =
    list?.waiting?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.library_serverskills_waiting, it, it) }

/** The same, first on the connector's page. */
@Composable
internal fun SkillChangesBanner(list: McpSkillList?, onReview: (McpServerSkill) -> Unit) {
    val text = skillChangesSummary(list) ?: return
    Notice(text, Tone.Caution, title = stringResource(R.string.library_serverskills_waiting_badge)) {
        MainButton(stringResource(R.string.library_action_review), { list?.skills?.firstOrNull { it.waiting }?.let(onReview) }, Modifier.fillMaxWidth().padding(top = Spacing.sm))
    }
}

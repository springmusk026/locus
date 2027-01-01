package dev.locus.feature.library

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.mcp.LocalMcpHealth
import dev.locus.core.data.mcp.McpServerSkill
import dev.locus.core.data.mcp.McpSkillDef
import dev.locus.core.data.mcp.McpSkillFile
import dev.locus.core.data.mcp.McpSkillList
import dev.locus.core.data.mcp.PendingTool
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.directedBy
import dev.locus.core.ui.displayName

// Library → Connectors → a connector: the skills its server provides, and the review of one (docs/design/mcp-connectors.md,
// "Skills from servers"). Nothing here fetches a file until the user taps it.

/** The skills on [entry]'s page, looked up when it opens, and again once a local server has started or a remote one has its key. Nothing for a server that has none to offer. */
@Composable
internal fun ServerSkills(entry: ConnectorEntry, model: ServerSkillsModel, onOpen: (McpServerSkill) -> Unit) {
    val id = entry.connector.id
    LaunchedEffect(id, entry.health is LocalMcpHealth.Running, entry.hasSecret) { model.refresh(id) }
    val lists by model.lists.collectAsStateWithLifecycle()
    lists[id]?.takeIf { it.shown }?.let { ServerSkillsList(it, onOpen, onRetry = { model.refresh(id) }) }
}

@Composable
internal fun ServerSkillsList(list: McpSkillList, onOpen: (McpServerSkill) -> Unit, onRetry: () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
    SectionLabel(stringResource(R.string.library_serverskills_title), large = true)
    SupportingText(stringResource(R.string.library_serverskills_intro))
    if (list.skills.isNotEmpty()) JoinedList { list.skills.forEach { piece { SkillOfServerRow(it, onOpen = { onOpen(it) }) } } }
    val note = when (list.phase) {
        McpSkillList.Phase.LOADING -> R.string.library_serverskills_loading
        McpSkillList.Phase.READY -> R.string.library_serverskills_empty.takeIf { list.skills.isEmpty() }
        McpSkillList.Phase.PARTIAL -> R.string.library_serverskills_partial
        McpSkillList.Phase.NOT_OFFERED -> R.string.library_serverskills_not_offered
        McpSkillList.Phase.STOPPED -> R.string.library_serverskills_stopped
        McpSkillList.Phase.CHECKING, McpSkillList.Phase.FAILED -> null
    }
    note?.let { SupportingText(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    if (list.phase == McpSkillList.Phase.FAILED) SheetFailure(stringResource(R.string.library_serverskills_failed), list.error.orEmpty(), onRetry)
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

/** The skill under review on the page of the connector [ConnectorsTabState.open] names, and the file of it being read. */
@Composable
internal fun ServerSkillHost(connectors: List<ConnectorEntry>, ui: ConnectorsTabState, model: ServerSkillsModel) {
    val entry = connectors.firstOrNull { !it.draft && it.listKey == ui.open }
    val lists by model.lists.collectAsStateWithLifecycle()
    val reviewed = entry?.let { of -> lists[of.connector.id]?.skills?.firstOrNull { it.uri == ui.reviewingSkill }?.let { of to it } }
    // Closed with its connector: opening that again doesn't bring it back.
    LaunchedEffect(ui.open) { if (ui.open == null) ui.reviewingSkill = null }
    SheetFor(reviewed) { (of, skill) ->
        val id = of.connector.id
        // As it was opened it stays on screen while it is read: Approve is for that one, and shows a newer one first.
        var shown by remember(skill.uri) { mutableStateOf(skill) }
        var newer by remember(skill.uri) { mutableStateOf(false) }
        val fetching by model.fetching.collectAsStateWithLifecycle()
        val close = { ui.reviewingSkill = null }
        DisposableEffect(skill.uri) { onDispose { model.stopReading() } }
        ServerSkillSheet(
            ServerSkillView(shown, of.connector.displayName(LocalResources.current), fetching, newer),
            onRead = { model.open(id, shown, it) },
            onApprove = { if (skill.def == shown.def) { model.approve(id, shown); close() } else { shown = skill; newer = true } },
            onWithdraw = { model.withdraw(id, skill.uri); close() },
            onDismiss = close,
        )
    }
    val file by model.file.collectAsStateWithLifecycle()
    SheetFor(file) { SkillFileSheet(it, onDismiss = model::closeFile) }
}

/** What the sheet of one skill draws; [newer]: it changed while it was read, and this is how it is now. */
internal class ServerSkillView(val skill: McpServerSkill, val server: String, val fetching: FetchedFile? = null, val newer: Boolean = false)

/** Everything an approval covers: what the skill is for, each file with its size, and what approving means. */
@Composable
internal fun ServerSkillSheet(view: ServerSkillView, onRead: (McpSkillFile) -> Unit, onApprove: () -> Unit, onWithdraw: () -> Unit, onDismiss: () -> Unit) {
    val skill = view.skill
    LocusSheet(skill.label, onDismiss, subtitle = stringResource(R.string.library_serverskills_from, view.server)) {
        if (view.newer) Notice(stringResource(R.string.library_serverskills_newer_body), Tone.Caution, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, title = stringResource(R.string.library_serverskills_newer_title))
        skillNotice(skill)?.let { (text, tone) -> Notice(text, tone) }
        Text(skill.description, style = LocusType.rowSupporting.directedBy(skill.description))
        skill.def?.let { ServerSkillFiles(skill, it.files, view.fetching, onRead) }
        if (skill.gone.isNotEmpty()) SupportingText(stringResource(R.string.library_serverskills_gone, skill.gone.joinToString()))
        if (skill.def?.problem == null) SupportingText(stringResource(R.string.library_serverskills_means))
        if (skill.pin != null) SheetActions(onRemove = onWithdraw, remove = stringResource(R.string.library_serverskills_withdraw))
        val approvable = skill.def != null && skill.state != McpServerSkill.State.APPROVED && skill.state != McpServerSkill.State.UNUSABLE
        if (approvable) ReviewButtons(onReject = onDismiss, onApprove = onApprove, reject = stringResource(R.string.library_action_not_now))
    }
}

/** What to know before reading [skill]: why it can't be used, or why it waits. */
@Composable
private fun skillNotice(skill: McpServerSkill): Pair<String, Tone>? = when (skill.def?.problem) {
    McpSkillDef.Problem.DYNAMIC -> stringResource(R.string.library_serverskills_dynamic) to Tone.Neutral
    McpSkillDef.Problem.TOO_LARGE -> stringResource(R.string.library_serverskills_too_large, McpSkillDef.MAX_FILES, Formatter.formatShortFileSize(LocalContext.current, McpSkillDef.MAX_BYTES)) to Tone.Neutral
    McpSkillDef.Problem.INVALID -> stringResource(R.string.library_serverskills_invalid) to Tone.Neutral
    null -> when {
        skill.def == null -> stringResource(R.string.library_serverskills_unlisted) to Tone.Neutral
        skill.moved -> stringResource(R.string.library_serverskills_moved) to Tone.Caution
        skill.state == McpServerSkill.State.CHANGED -> stringResource(R.string.library_serverskills_changed_body) to Tone.Caution
        skill.state == McpServerSkill.State.REVIEW -> stringResource(R.string.library_serverskills_review_body) to Tone.Caution
        else -> null
    }
}

/** The files as the server lists them. One is fetched only when it is tapped; what came of that shows above the list. */
@Composable
private fun ServerSkillFiles(skill: McpServerSkill, files: List<McpSkillFile>, fetching: FetchedFile?, onRead: (McpSkillFile) -> Unit) {
    if (files.isEmpty()) return
    SupportingText(stringResource(R.string.library_skills_files, files.size) + " " + stringResource(R.string.library_serverskills_files_note))
    val asked = files.firstOrNull { it.path == fetching?.path }
    val failed = fetching?.error
    if (asked != null && failed != null) SheetFailure(stringResource(R.string.library_skills_open_file_failed, asked.path), failed.asString(), onRetry = { onRead(asked) })
    val context = LocalContext.current
    JoinedList {
        files.forEach { file ->
            piece {
                val change = when (skill.changeOf(file)) {
                    PendingTool.Change.NEW -> stringResource(R.string.library_serverskills_file_new)
                    PendingTool.Change.CHANGED -> stringResource(R.string.library_serverskills_file_changed)
                    else -> null
                }
                val coming = stringResource(R.string.library_serverskills_getting).takeIf { file == asked && failed == null }
                SkillFileRow(file.path, onOpen = { onRead(file) }, size = coming ?: Formatter.formatShortFileSize(context, file.size), change = change)
            }
        }
    }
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

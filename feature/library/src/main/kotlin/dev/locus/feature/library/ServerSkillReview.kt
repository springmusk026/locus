package dev.locus.feature.library

import android.text.format.Formatter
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.mcp.McpServerSkill
import dev.locus.core.data.mcp.McpSkillDef
import dev.locus.core.data.mcp.McpSkillFile
import dev.locus.core.data.mcp.McpSkillList
import dev.locus.core.data.mcp.PendingTool
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.directedBy
import dev.locus.core.ui.displayName

// Library → Connectors → a connector → one of its server's skills: the review (docs/design/mcp-connectors.md, "Skills from servers").
// Nothing here fetches a file until the user taps it.

/** The skill under review on the page of the connector [ConnectorsTabState.open] names, and the file of it being read. */
@Composable
internal fun ServerSkillHost(connectors: List<ConnectorEntry>, ui: ConnectorsTabState, model: ServerSkillsModel) {
    val entry = connectors.firstOrNull { !it.draft && it.listKey == ui.open }
    val lists by model.lists.collectAsStateWithLifecycle()
    val reviewed = entry?.let { of -> lists[of.connector.id]?.let { list -> list.skills.firstOrNull { it.uri == ui.reviewingSkill }?.let { Triple(of, list.phase, it) } } }
    // Closed with its connector: opening that again doesn't bring it back.
    LaunchedEffect(ui.open) { if (ui.open == null) ui.reviewingSkill = null }
    SheetFor(reviewed) { (of, phase, skill) ->
        val id = of.connector.id
        val fetching by model.fetching.collectAsStateWithLifecycle()
        val close = { ui.reviewingSkill = null }
        DisposableEffect(skill.uri) { onDispose { model.stopReading() } }
        ServerSkillReview(
            ServerSkillView(skill, of.connector.displayName(LocalResources.current), fetching, phase = phase),
            onRead = { read, file -> model.open(id, read, file) },
            onApprove = { model.approve(id, it); close() },
            onWithdraw = { model.withdraw(id, skill.uri); close() },
            onDismiss = close,
        )
    }
    val file by model.file.collectAsStateWithLifecycle()
    SheetFor(file) { SkillFileSheet(it, onDismiss = model::closeFile) }
}

/**
 * The review of the skill [now] gives, as the connector's page knows it. As it was opened it stays on screen while it is
 * read: Approve is for that one, and shows a newer one first.
 */
@Composable
internal fun ServerSkillReview(now: ServerSkillView, onRead: (McpServerSkill, McpSkillFile) -> Unit, onApprove: (McpServerSkill) -> Unit, onWithdraw: () -> Unit, onDismiss: () -> Unit) {
    // An approved one opened before the list arrived has nothing to read yet: it is shown once it is there.
    var opened by remember(now.skill.uri) { mutableStateOf(now.skill) }
    var newer by remember(now.skill.uri) { mutableStateOf(false) }
    val shown = if (opened.def == null) now.skill else opened
    LaunchedEffect(shown) { opened = shown }
    ServerSkillSheet(
        ServerSkillView(shown, now.server, now.fetching, newer, now.phase),
        onRead = { onRead(shown, it) },
        onApprove = { if (now.skill.def == shown.def) onApprove(shown) else { opened = now.skill; newer = true } },
        onWithdraw = onWithdraw,
        onDismiss = onDismiss,
    )
}

/** What the sheet of one skill draws; [newer]: it changed while it was read, and this is how it is now. [phase]: how far the server's list is. */
internal class ServerSkillView(
    val skill: McpServerSkill,
    val server: String,
    val fetching: FetchedFile? = null,
    val newer: Boolean = false,
    val phase: McpSkillList.Phase = McpSkillList.Phase.READY,
)

/** Everything an approval covers: what the skill is for, each file with its size, and what approving means. */
@Composable
internal fun ServerSkillSheet(view: ServerSkillView, onRead: (McpSkillFile) -> Unit, onApprove: () -> Unit, onWithdraw: () -> Unit, onDismiss: () -> Unit) {
    val skill = view.skill
    LocusSheet(skill.label, onDismiss, subtitle = stringResource(R.string.library_serverskills_from, view.server)) {
        if (view.newer) Notice(stringResource(R.string.library_serverskills_newer_body), Tone.Caution, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, title = stringResource(R.string.library_serverskills_newer_title))
        skillNotice(skill)?.let { Notice(stringResource(it), Tone.Caution) }
        unreadable(skill, view.phase)?.let { Notice(it, Tone.Neutral) }
        Text(skill.description, style = LocusType.rowSupporting.directedBy(skill.description))
        skill.def?.let { ServerSkillFiles(skill, it.files, view.fetching, onRead) }
        if (skill.gone.isNotEmpty()) SupportingText(stringResource(R.string.library_serverskills_gone, goneNames(skill.gone)))
        if (skill.def?.problem == null) SupportingText(stringResource(R.string.library_serverskills_means))
        if (skill.pin != null) SheetActions(onRemove = onWithdraw, remove = stringResource(R.string.library_serverskills_withdraw))
        val approvable = skill.def != null && skill.state != McpServerSkill.State.APPROVED && skill.state != McpServerSkill.State.UNUSABLE
        if (approvable) ReviewButtons(onReject = onDismiss, onApprove = onApprove, reject = stringResource(R.string.library_action_not_now))
    }
}

/** Why an approved [skill] waits for the user, whether or not the server lists it now; null when it doesn't. */
private fun skillNotice(skill: McpServerSkill): Int? = when {
    !skill.waiting -> null
    skill.moved -> R.string.library_serverskills_moved
    skill.state == McpServerSkill.State.REVIEW -> R.string.library_serverskills_review_body
    else -> R.string.library_serverskills_changed_body
}

/** Why [skill] can't be read or used; null when it can. That the server doesn't list it is only said once its list has been read. */
@Composable
private fun unreadable(skill: McpServerSkill, phase: McpSkillList.Phase): String? = when (skill.def?.problem) {
    McpSkillDef.Problem.DYNAMIC -> stringResource(R.string.library_serverskills_dynamic)
    McpSkillDef.Problem.TOO_LARGE -> stringResource(R.string.library_serverskills_too_large, McpSkillDef.MAX_FILES, Formatter.formatShortFileSize(LocalContext.current, McpSkillDef.MAX_BYTES))
    McpSkillDef.Problem.INVALID -> stringResource(R.string.library_serverskills_invalid)
    null -> when {
        skill.def != null -> null
        phase == McpSkillList.Phase.READY -> stringResource(R.string.library_serverskills_unlisted)
        phase == McpSkillList.Phase.FAILED -> stringResource(R.string.library_serverskills_failed)
        else -> stringResource(phaseNote(phase) ?: R.string.library_serverskills_loading)
    }
}

/** The files a skill lost, the first of them when there are many. */
private fun goneNames(paths: List<String>): String = paths.take(ROWS).joinToString() + if (paths.size > ROWS) "…" else ""

/** The files as the server lists them. One is fetched only when it is tapped; what came of that shows above the list. */
@Composable
private fun ServerSkillFiles(skill: McpServerSkill, files: List<McpSkillFile>, fetching: FetchedFile?, onRead: (McpSkillFile) -> Unit) {
    if (files.isEmpty()) return
    SupportingText(stringResource(R.string.library_skills_files, files.size) + " " + stringResource(R.string.library_serverskills_files_note))
    val asked = files.firstOrNull { it.path == fetching?.path }
    val failed = fetching?.error
    if (asked != null && failed != null) SheetFailure(stringResource(R.string.library_skills_open_file_failed, asked.path), failed.asString(), onRetry = { onRead(asked) })
    val context = LocalContext.current
    // What is new since the approval first, so no change is only behind "Show more".
    val inOrder = remember(skill) { files.sortedBy { skill.changeOf(it) == null } }
    ShortList(inOrder) { file ->
        val change = when (skill.changeOf(file)) {
            PendingTool.Change.NEW -> stringResource(R.string.library_serverskills_file_new)
            PendingTool.Change.CHANGED -> stringResource(R.string.library_serverskills_file_changed)
            else -> null
        }
        val coming = stringResource(R.string.library_serverskills_getting).takeIf { file == asked && failed == null }
        SkillFileRow(file.path, onOpen = { onRead(file) }, size = coming ?: Formatter.formatShortFileSize(context, file.size), change = change)
    }
}

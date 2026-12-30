package dev.locus.feature.library

import androidx.compose.runtime.rememberUpdatedState
import dev.locus.core.designsystem.joinedItems
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.JoinedButtons
import androidx.compose.runtime.LaunchedEffect
import dev.locus.core.designsystem.CheckRow
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.SectionLabel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.SkillManifestDiff
import dev.locus.core.agent.home.SkillNote
import dev.locus.core.agent.home.SkillReview
import dev.locus.core.data.repository.Library
import dev.locus.core.data.repository.SkillClash
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone

/**
 * Library → Skills: drafts waiting for review, the skills in use, saved workflows, and Import (a GitHub link or a zip).
 * Imports always become drafts: the user reads SKILL.md and every file before approving.
 */
@Composable
internal fun SkillsTab(
    library: Library,
    viewModel: LibraryViewModel,
    modifier: Modifier,
    workflows: LibraryWorkflowsViewModel = androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel(),
    onOpenChat: (String) -> Unit = {},
) {
    var importing by rememberSaveable { mutableStateOf(false) }
    // "draft:name" or "active:name": a draft of a skill in use has the same name.
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val status by viewModel.importStatus.collectAsStateWithLifecycle()
    val openFile by viewModel.openFile.collectAsStateWithLifecycle()
    val savedWorkflows by workflows.all.collectAsStateWithLifecycle()
    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(viewModel::importSkillZip) }
    val (drafts, active) = library.skills.partition { it.draft }
    val waiting = drafts.map { skill -> draftWaiting(skill.name, skill.description, skill.changedOutside, LibraryKind.SKILLS.icon) { open = "draft:${skill.name}" } }
    ImportedNews(status, onShow = viewModel::cancelImport)

    KindPage(modifier, add = ButtonSpec(stringResource(R.string.library_skills_import), { importing = true }, icon = LocusIcons.Import)) {
        status?.let { item(key = "import") { ImportNote(it, viewModel, onRetry = { viewModel.cancelImport(); importing = true }) } }
        waiting(waiting)
        if (active.isNotEmpty()) item(key = "own-label") { SectionLabel(stringResource(R.string.library_skills_own_label), large = true) }
        joinedItems(active, key = { "active:${it.name}" }) { SkillRow(it, onOpen = { open = "active:${it.name}" }) }
        if (library.skills.isEmpty()) {
            item(key = "none") {
                NothingYet(stringResource(R.string.library_skills_empty_title), stringResource(R.string.library_skills_empty_body))
            }
        } else {
            item(key = "note") { SectionNote(stringResource(R.string.library_skills_note), Modifier.padding(top = Spacing.sm)) }
        }
        if (savedWorkflows.isNotEmpty()) item(key = "workflows-label") { SectionLabel(stringResource(R.string.library_skills_workflows_label), large = true) }
        item(key = "workflows") { WorkflowsCard(workflows, onOpenChat) }
        if (savedWorkflows.isNotEmpty()) item(key = "workflows-note") { SectionNote(stringResource(R.string.library_skills_workflows_note), Modifier.padding(top = Spacing.sm)) }
    }

    SheetFor(library.skills.firstOrNull { open == (if (it.draft) "draft:" else "active:") + it.name }) { skill ->
        val replacesActive = skill.draft && active.any { it.name == skill.name }
        SkillSheet(skill, replacesActive, if (replacesActive) library.skillUpdates[skill.name] else null, viewModel, onDismiss = { open = null })
    }
    // The form stays with its link until there is something to review; a file that failed says so on the page.
    LaunchedEffect(status) { if (status is SkillImportStatus.Review) importing = false }
    SheetWhen(importing) {
        ImportSheet(
            status,
            onDismiss = { importing = false; if (status is SkillImportStatus.Failed) viewModel.cancelImport() },
            onGitHub = viewModel::importSkillFromGitHub,
            onZip = { importing = false; pickZip.launch(ZIP_TYPES) },
        )
    }
    SheetFor((status as? SkillImportStatus.Review)) { ImportReviewSheet(it, viewModel) }
    SheetFor(openFile) { SkillFileSheet(it, onDismiss = viewModel::closeSkillFile) }
}

private val ZIP_TYPES = arrayOf("application/zip", "application/x-zip-compressed", "application/x-zip")

/** A skill in use, and its version; one that declares nothing says so. */
@Composable
private fun SkillRow(skill: AgentHome.Skill, onOpen: () -> Unit) = LibraryRow(
    title = skill.name,
    subtitle = skill.description,
    onClick = onOpen,
    leading = { SkillTile(skill) },
    fact = listOfNotNull(
        skill.manifest.version?.let { "v${it.removePrefix("v")}" },
        stringResource(R.string.library_skills_undeclared).takeIf { !skill.manifest.declared },
    ).joinToString(" · ").ifEmpty { null },
)

/** What a skill's sheet asks before it acts. */
internal enum class SkillQuestion { CHANGED, GROWN, REMOVE }

internal val SCRIPT_EXTENSIONS = setOf("sh", "bash", "zsh", "py", "js", "mjs", "cjs", "ts", "rb", "pl", "php", "lua", "ps1", "bat", "cmd", "exe", "bin", "jar")

/** Says once that an import was saved: it is then the first thing waiting on the page. */
@Composable
private fun ImportedNews(status: SkillImportStatus?, onShow: () -> Unit) {
    val name = (status as? SkillImportStatus.Imported)?.name ?: return
    val feedback = Locus.feedback
    val message = stringResource(R.string.library_skills_imported_body, name)
    val shown by rememberUpdatedState(onShow)
    LaunchedEffect(name) {
        feedback.show(message, Tone.Live)
        shown()
    }
}

/** An import under way, or one that failed. The review and the saved draft speak for themselves. */
@Composable
private fun ImportNote(status: SkillImportStatus, viewModel: LibraryViewModel, onRetry: () -> Unit) {
    val modifier = Modifier.padding(bottom = Spacing.md)
    when (status) {
        is SkillImportStatus.Working -> ProgressRow(
            stringResource(R.string.library_skills_importing_title), stringResource(R.string.library_skills_importing_body, status.label.asString()), LocusIcons.Import, viewModel::cancelImport, modifier,
        )
        is SkillImportStatus.Failed -> ProblemSurface(stringResource(R.string.library_skills_import_failed_title), status.message.asString(), viewModel::cancelImport, modifier, onRetry = onRetry)
        is SkillImportStatus.Imported, is SkillImportStatus.Review -> Unit
    }
}

@Composable
private fun ImportSheet(status: SkillImportStatus?, onDismiss: () -> Unit, onGitHub: (String) -> Unit, onZip: () -> Unit) {
    var url by rememberSaveable { mutableStateOf("https://github.com/") }
    LocusSheet(
        title = stringResource(R.string.library_skills_import),
        subtitle = stringResource(R.string.library_skills_import_sheet_subtitle),
        onDismiss = onDismiss,
        action = stringResource(if (status is SkillImportStatus.Working) R.string.library_skills_importing_title else R.string.library_skills_import_action),
        problem = (status as? SkillImportStatus.Failed)?.message?.asString(),
        actionEnabled = status !is SkillImportStatus.Working && url.trim().let { it.contains("github.com/") && it.substringAfter("github.com/").count { c -> c == '/' } >= 1 },
        onAction = { onGitHub(url.trim()) },
    ) {
        OutlinedTextField(
            url,
            { url = it.trim() },
            label = { Text(stringResource(R.string.library_skills_import_link_label)) },
            supportingText = { Text(stringResource(R.string.library_skills_import_link_hint)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(onClick = onZip, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.library_skills_import_zip)) }
    }
}

/**
 * The import review: what the skill declares it needs, where it came from, its version and hash, and, when its name is taken,
 * how it changes the skill there and whether to keep both or replace it. A replacement that asks for more must be accepted
 * first (like Chrome's permission prompt on an extension update).
 */
@Composable
private fun ImportReviewSheet(status: SkillImportStatus.Review, viewModel: LibraryViewModel) {
    val original = status.bundle.name
    val review = status.review
    val clash = status.clash
    val diff = review.diff
    // Kept through a rotation, a fold or a window resize: the review is the view model's.
    var name by rememberSaveable(original) { mutableStateOf(suggestName(original, status)) }
    var replacing by rememberSaveable(original) { mutableStateOf(false) }
    var accepted by rememberSaveable(original) { mutableStateOf(false) }
    val problem = status.renameProblem(name)
    LocusSheet(
        title = stringResource(if (clash == SkillClash.None) R.string.library_skills_review_title else R.string.library_skills_review_exists_title, status.bundle.declaredName ?: original),
        subtitle = stringResource(
            when (clash) {
                SkillClash.None -> R.string.library_skills_review_subtitle_none
                SkillClash.Active -> R.string.library_skills_review_subtitle_active
                SkillClash.Draft -> R.string.library_skills_review_subtitle_draft
            },
        ),
        onDismiss = viewModel::cancelImport,
    ) {
        // A name in another script: the skill is kept under a latin id made from it (docs/design/skill-manifests.md).
        if (status.bundle.declaredName != null) SupportingText(stringResource(R.string.library_skills_review_saved_as, original))
        if (diff != null) UpdateDiff(diff, current = stringResource(if (clash == SkillClash.Active) R.string.library_skills_current_yours else R.string.library_skills_current_draft))
        ManifestSummary(review)
        val grown = diff?.grown == true
        if (clash != SkillClash.None) {
            ChoiceRow(
                stringResource(R.string.library_skills_review_choice),
                listOf(stringResource(R.string.library_skills_review_keep_both), stringResource(if (clash == SkillClash.Active) R.string.library_skills_review_replace_yours else R.string.library_skills_review_replace_draft)),
                selected = if (replacing) 1 else 0, onSelect = { replacing = it == 1 },
            )
            if (!replacing) {
                OutlinedTextField(
                    name,
                    { name = it.trim().lowercase() },
                    label = { Text(stringResource(R.string.library_skills_review_new_name)) },
                    isError = problem != null,
                    supportingText = problem?.let { { Text(it.asString()) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (grown) {
                JoinedList { piece { CheckRow(stringResource(R.string.library_skills_review_accept), accepted, { accepted = it }, titleMaxLines = 2) } }
            }
        }
        JoinedButtons(
            quiet = ButtonSpec(stringResource(R.string.library_action_cancel), viewModel::cancelImport),
            main = when {
                clash == SkillClash.None -> ButtonSpec(stringResource(R.string.library_skills_review_save_draft), { viewModel.saveImport() })
                replacing -> ButtonSpec(
                    stringResource(if (clash == SkillClash.Active) R.string.library_skills_review_replace_yours else R.string.library_skills_review_replace_draft),
                    { viewModel.saveImport(acceptedNewPermissions = accepted) }, enabled = !grown || accepted,
                )
                else -> ButtonSpec(stringResource(R.string.library_skills_review_save_new_name), { viewModel.renameImport(name) }, enabled = problem == null)
            },
            modifier = Modifier.padding(top = Spacing.sm),
        )
    }
}

/** What changes against the skill of the same name: new permissions, a changed copy, a new source. */
@Composable
internal fun UpdateDiff(diff: SkillManifestDiff, current: String) {
    val res = LocalResources.current
    val lines = { diff.changes().joinToString("\n") { changeText(res, it) } }
    when {
        diff.grown -> Notice(lines(), Tone.Critical, title = stringResource(R.string.library_skills_diff_more, current))
        diff.shrunk -> Notice(lines(), Tone.Brand, title = stringResource(R.string.library_skills_diff_less, current))
        diff.same -> Notice(stringResource(R.string.library_skills_diff_same, current), Tone.Neutral, title = stringResource(R.string.library_skills_diff_no_changes))
    }
    if (diff.changedWithoutVersionBump) {
        Notice(
            stringResource(R.string.library_skills_diff_no_bump_body, current, diff.versionAfter ?: stringResource(R.string.library_skills_version_none)),
            Tone.Caution,
            title = stringResource(R.string.library_skills_diff_no_bump_title),
        )
    } else if (diff.versionBefore != diff.versionAfter) {
        SupportingText(stringResource(R.string.library_skills_diff_version, diff.versionBefore ?: stringResource(R.string.library_skills_version_none), diff.versionAfter ?: stringResource(R.string.library_skills_version_none)))
    }
    if (diff.sourceChanged) {
        Text(stringResource(R.string.library_skills_diff_source, current), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
    }
}

/** A manifest in plain words: what it can do, which hosts, what it installs, and where it's from. */
@Composable
internal fun ManifestSummary(review: SkillReview) {
    val res = LocalResources.current
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (!review.declared) {
            Notice(noteText(res, SkillNote.Undeclared), Tone.Caution, title = stringResource(R.string.library_skills_undeclared))
        } else {
            Text(stringResource(R.string.library_skills_can_do), style = LocusType.cardTitle)
            val can = review.capabilityIds.map { capabilityText(res, it) } + review.hosts.map { hostText(res, it) }
            if (can.isEmpty()) Bullet(stringResource(R.string.library_skills_nothing_beyond)) else can.forEach { Bullet(it) }
            SupportingText(stringResource(R.string.library_skills_else_asks))
        }
        if (review.dependencyIds.isNotEmpty()) {
            Text(stringResource(R.string.library_skills_installs), style = LocusType.cardTitle)
            review.dependencyIds.forEach { Bullet(dependencyText(res, it, unpinned = it in review.unpinned)) }
        }
        review.noteData.filter { it != SkillNote.Undeclared }.forEach {
            Text(noteText(res, it), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
        }
        Text(stringResource(R.string.library_skills_from), style = LocusType.cardTitle)
        review.source?.let { Detail(stringResource(R.string.library_skills_detail_imported_from), it) }
        review.declaredSource?.let { Detail(stringResource(R.string.library_skills_detail_published_at), it) }
        Detail(stringResource(R.string.library_skills_detail_version), review.version ?: stringResource(R.string.library_skills_version_none_given))
        if (review.hash.isNotEmpty()) Detail(stringResource(if (review.hashDeclared) R.string.library_skills_detail_hash_pinned else R.string.library_skills_detail_hash), review.hash)
    }
}

@Composable
private fun Bullet(text: String) {
    Row {
        Text("•  ", style = LocusType.rowSupporting)
        Text(text, style = LocusType.rowSupporting)
    }
}

@Composable
private fun Detail(label: String, value: String) {
    Column {
        SupportingText(label)
        SelectionContainer { Text(value, style = if (value.startsWith("sha256:")) LocusType.code else LocusType.rowSupporting) }
    }
}

/** "pdf-tools" → the first free of "pdf-tools-2", "pdf-tools-3", … */
private fun suggestName(name: String, status: SkillImportStatus.Review): String =
    (2..99).map { "${name.take(60)}-$it" }.firstOrNull { status.renameProblem(it) == null } ?: name

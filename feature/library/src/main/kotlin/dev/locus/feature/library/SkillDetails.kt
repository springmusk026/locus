package dev.locus.feature.library

import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.FileTypeIcon
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.SkillImport
import dev.locus.core.agent.home.SkillManifestDiff
import dev.locus.core.agent.home.SkillReview
import dev.locus.core.data.repository.Library
import dev.locus.core.designsystem.ConnectorIcon
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone

/** One file of a skill, whole, or that it isn't text. */
@Composable
internal fun SkillFileSheet(file: SkillFileView, onDismiss: () -> Unit) = LocusSheet(
    title = file.path,
    subtitle = stringResource(R.string.library_skills_file_subtitle, file.skill, SkillImport.mb(file.size.toLong())),
    onDismiss = onDismiss,
) {
    if (file.text == null) SupportingText(stringResource(R.string.library_skills_binary_file), style = LocusType.rowSupporting) else CodeBox(file.text)
}

/** Everything about one skill, and for a draft its review: what it can do, its instructions and every file, then the answer. */
@Composable
internal fun SkillSheet(skill: AgentHome.Skill, replacesActive: Boolean, update: SkillManifestDiff?, viewModel: LibraryViewModel, onDismiss: () -> Unit) {
    var asking by remember { mutableStateOf<SkillQuestion?>(null) }
    LocusSheet(skill.name, onDismiss, subtitle = skill.description) {
        SkillNotices(skill, replacesActive)
        skill.source?.let { SupportingText(stringResource(R.string.library_skills_imported_from, it.describe())) }
        update?.let { UpdateDiff(it, current = stringResource(R.string.library_skills_current_active)) }
        ManifestSummary(SkillReview.of(skill))
        SupportingText(manifestLine(skill))
        if ((skill.source != null || skill.draft) && skill.raw.isNotEmpty()) {
            // An import or a draft is shown as written, so nothing (like an HTML comment) is hidden by rendering.
            Text("SKILL.md", style = LocusType.cardTitle)
            CodeBox(skill.raw)
        } else {
            CodeSurface(Modifier.fillMaxWidth()) { SourceMarkdown(skill.body, Modifier.padding(Spacing.md)) }
        }
        if (skill.files.isNotEmpty()) SkillFiles(skill, onOpen = { viewModel.openSkillFile(skill, it) })
        if (skill.draft) {
            ReviewButtons(
                onReject = { viewModel.rejectSkill(skill.name) },
                onApprove = {
                    asking = when {
                        skill.changedOutside -> SkillQuestion.CHANGED
                        update?.grown == true -> SkillQuestion.GROWN
                        else -> null
                    }
                    if (asking == null) viewModel.approveSkill(skill.name)
                },
                reject = stringResource(if (skill.changedOutside) R.string.library_helpers_discard_change else R.string.library_action_reject),
            )
        } else {
            SheetActions(onRemove = { asking = SkillQuestion.REMOVE })
        }
    }
    SheetFor(asking) { 
        SkillQuestionSheet(it, skill, update, onApprove = { viewModel.approveSkill(skill.name) }, onRemove = { viewModel.removeSkill(skill.name) }, onAsk = { next -> asking = next })
    }
}

@Composable
private fun SkillQuestionSheet(question: SkillQuestion, skill: AgentHome.Skill, update: SkillManifestDiff?, onApprove: () -> Unit, onRemove: () -> Unit, onAsk: (SkillQuestion?) -> Unit) = when (question) {
    SkillQuestion.CHANGED -> ConfirmApproveChanged(
        skill.name,
        stringResource(R.string.library_kind_skill),
        onDismiss = { onAsk(null) },
        // A change that also asks for more is asked about too.
        onConfirm = { if (update?.grown == true) onAsk(SkillQuestion.GROWN) else { onAsk(null); onApprove() } },
    )
    SkillQuestion.GROWN -> LocusSheet(
        title = stringResource(R.string.library_skills_grown_title),
        subtitle = stringResource(R.string.library_skills_grown_body, skill.name, update?.added().orEmpty().map { changeText(LocalResources.current, it) }.joinToString("\n") { "• $it" }),
        onDismiss = { onAsk(null) },
        action = stringResource(R.string.library_action_approve),
        actionTone = Tone.Caution,
        onAction = { onAsk(null); onApprove() },
    ) {}
    SkillQuestion.REMOVE -> ConfirmRemove(
        title = stringResource(R.string.library_skills_remove_title, skill.name),
        body = stringResource(R.string.library_skills_remove_body),
        action = stringResource(R.string.library_action_remove),
        onDismiss = { onAsk(null) },
        onConfirm = { onAsk(null); onRemove() },
    )
}

/** What to know before reading a skill: broken things first, then what a draft asks of the reader, joined. */
@Composable
private fun SkillNotices(skill: AgentHome.Skill, replacesActive: Boolean) {
    if (skill.changedOutside) ChangedOutsideBanner(stringResource(R.string.library_kind_skill), approvedActive = replacesActive)
    skill.manifestProblem?.let {
        Notice(stringResource(R.string.library_skills_manifest_problem, it), Tone.Critical, title = stringResource(R.string.library_skills_manifest_problem_title))
    }
    val cautions = buildList {
        if (skill.draft && skill.source != null) add(R.string.library_skills_review_before_title to stringResource(R.string.library_skills_review_before_body))
        if (skill.draft && skill.manifestInferred && skill.manifest.declared) add(R.string.library_skills_inferred_title to stringResource(R.string.library_skills_inferred_body))
        if (replacesActive && !skill.changedOutside) add(null to stringResource(R.string.library_skills_replaces_active, skill.name))
    }
    Column { cautions.forEachIndexed { i, (title, text) -> Notice(text, Tone.Caution, title = title?.let { stringResource(it) }, index = i, count = cautions.size) } }
}

/** A skill's files; each opens to read. Code that runs is marked. */
@Composable
private fun SkillFiles(skill: AgentHome.Skill, onOpen: (String) -> Unit) = Column {
    val scripts = skill.files.count(::isScript)
    SectionNote(
        if (scripts > 0) pluralStringResource(R.plurals.library_skills_files_with_scripts, scripts, skill.files.size, scripts)
        else stringResource(R.string.library_skills_files, skill.files.size),
    )
    JoinedList {
        skill.files.forEach { path ->
            piece { SkillFileRow(path, onOpen = { onOpen(path) }) }
        }
    }
}

/** One file of a skill: its path, its [size] and what [change]d about it where that is known, and whether it is code that runs. */
@Composable
internal fun SkillFileRow(path: String, onOpen: () -> Unit, size: String? = null, change: String? = null) = Row(
    Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget).clickable(onClickLabel = stringResource(R.string.library_skills_read_file), onClick = onOpen).padding(horizontal = Spacing.lg, vertical = Spacing.sm),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(Spacing.md),
) {
    FileTypeIcon(path, isDirectory = false, size = IconSize.tileSmall)
    Column(Modifier.weight(1f)) {
        Text(path, style = LocusType.code.directedBy(path))
        if (size != null) SupportingText(size)
        if (change != null) Text(change, style = LocusType.supporting, color = Locus.colors.onCautionContainer)
    }
    if (isScript(path)) Text(stringResource(R.string.library_skills_script_chip), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
    RowChevron()
}

/**
 * A skill's leading tile: GitHub's logo for one imported from GitHub (the same tile connectors use),
 * an import mark for one from a zip, the skills mark for one Locus or the user wrote.
 */
@Composable
internal fun SkillTile(skill: AgentHome.Skill) {
    when (skill.source?.kind) {
        "github" -> ConnectorIcon("github", contentDescription = stringResource(R.string.library_skills_icon_github))
        null -> KindIcon(LibraryKind.SKILLS, stringResource(R.string.library_skills_icon_skill))
        else -> KindIcon(LibraryKind.SKILLS, stringResource(R.string.library_skills_icon_zip), LocusIcons.Import)
    }
}

private fun isScript(path: String) = path.startsWith("scripts/") || path.substringAfterLast('.', "").lowercase() in SCRIPT_EXTENSIONS

/** Text as written, all of it: the sheet scrolls, not the box. */
@Composable
internal fun CodeBox(text: String) = CodeSurface(Modifier.fillMaxWidth()) {
    SelectionContainer { Text(text, Modifier.padding(Spacing.md), style = LocusType.source) }
}

/** A skill's manifest in one line for Library's list, e.g. "Declares: files.read, linux · 2 hosts". */
@Composable
private fun manifestLine(skill: AgentHome.Skill): String {
    val m = skill.manifest
    if (!m.declared) return stringResource(R.string.library_skills_manifest_undeclared)
    val parts = buildList {
        add(if (m.capabilities.isEmpty()) stringResource(R.string.library_skills_manifest_no_tools) else m.capabilities.joinToString())
        if (m.network.isNotEmpty()) add(if (m.network.size == 1) m.network.single() else pluralStringResource(R.plurals.library_skills_manifest_hosts, m.network.size, m.network.size))
        if (!m.dependencies.isEmpty) add(pluralStringResource(R.plurals.library_skills_manifest_dependencies, m.dependencies.all().size, m.dependencies.all().size))
    }
    return stringResource(R.string.library_skills_manifest_declares, parts.joinToString(" · "))
}

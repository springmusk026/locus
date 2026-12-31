package dev.locus.feature.onboarding

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.ui.Alignment
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.MainButton
import androidx.compose.material3.MaterialTheme
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.AgentHome.PersonaFile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MonoCaption
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone

/**
 * A few friendly questions; Locus writes the persona files from the answers. [full] shows everything (Settings → Agent
 * identity); setup asks the first few and keeps the rest, the files included, behind one row.
 */
@Composable
internal fun ColumnScope.IdentityFields(state: OnboardingUiState, viewModel: OnboardingViewModel, full: Boolean = false) {
    // In Settings the page has its own title.
    if (full) {
        SupportingText(stringResource(R.string.onboarding_identity_body), Modifier.padding(horizontal = Spacing.sm), style = LocusType.rowSupporting)
    } else {
        StepHeading(stringResource(R.string.onboarding_identity_title), stringResource(R.string.onboarding_identity_body))
    }
    if (!viewModel.personaLoaded) {
        StatusLine(stringResource(R.string.onboarding_shared_loading), Tone.Neutral)
        return
    }
    var more by rememberSaveable { mutableStateOf(full) }
    PersonaChanges(viewModel.personaChanges, viewModel.personaReview, onKeep = viewModel::keepPersonaChange, onDiscard = viewModel::discardPersonaChange)
    AgentQuestions(viewModel.answers, viewModel::editAnswers)
    AboutYou(viewModel.answers, more, viewModel::editAnswers)
    if (more) {
        PersonaRules(viewModel.answers, viewModel::editAnswers)
        PersonaPreview(
            viewModel.personaPreview, viewModel.answers.agentName.trim().ifBlank { AgentHome.DEFAULT_NAME }, edited = viewModel.personaOverride != null,
            polish = viewModel.personaPolish.takeIf { viewModel.canPolish(state) }, onPolish = viewModel::polishPersona, onSave = viewModel::setPersonaText,
        )
    } else {
        JoinedList {
            piece {
                ListRow(
                    stringResource(R.string.onboarding_identity_more), subtitle = stringResource(R.string.onboarding_identity_more_body), subtitleMaxLines = Int.MAX_VALUE, titleMaxLines = 2,
                    onClick = { more = true }, leading = { ShapedIcon(LocusIcons.Note) }, trailing = { Icon(LocusIcons.Disclosure, contentDescription = null) }, strong = true,
                )
            }
        }
    }
    JobStatus(viewModel.identitySave, stringResource(R.string.onboarding_shared_saving))
}

/** What the agent will read: the four files, to look through and edit, and the model's offer to write them ([polish], null without a model for it). */
@Composable
private fun PersonaPreview(preview: PersonaFiles, agentName: String, edited: Boolean, polish: Job?, onPolish: () -> Unit, onSave: (PersonaFiles?) -> Unit) {
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    if (edited) {
        StateSurface(Tone.Caution, quietEnd = true) {
            Text(stringResource(R.string.onboarding_identity_override_banner), style = LocusType.rowTitle)
            TextButton(onClick = { onSave(null) }, Modifier.align(Alignment.End)) { Text(stringResource(R.string.onboarding_identity_use_answers)) }
        }
    }
    val offer = MaterialTheme.colorScheme.secondaryContainer
    StepGroup(
        stringResource(R.string.onboarding_identity_preview_label, agentName),
        action = stringResource(R.string.onboarding_identity_edit_files), onAction = { editing = PersonaFile.IDENTITY.name },
    ) {
        JoinedList {
            PersonaFile.entries.forEach { f ->
                piece {
                    ListRow(
                        stringResource(f.titleRes()),
                        subtitle = preview[f].readable().ifBlank { stringResource(R.string.onboarding_identity_nothing_yet) },
                        subtitleMaxLines = 5,
                        onClick = { editing = f.name },
                        trailing = { SupportingText(f.fileName, style = LocusType.path) },
                        strong = true,
                    )
                }
            }
            if (polish != null) {
                piece(color = { offer }) {
                    ListRow(
                        stringResource(R.string.onboarding_identity_polish), onClick = onPolish, enabled = !polish.running, titleMaxLines = 2,
                        leading = { Icon(LocusIcons.Sparkle, contentDescription = null) },
                    )
                }
            }
        }
    }
    if (polish != null) JobStatus(polish, stringResource(R.string.onboarding_identity_polish_running))
    Hint(stringResource(R.string.onboarding_identity_files_hint))
    SheetFor(editing) { name ->
        PersonaEditorSheet(
            initial = preview,
            start = PersonaFile.valueOf(name),
            onSave = { onSave(it); editing = null },
            onDismiss = { editing = null },
        )
    }
}

/**
 * Persona files changed outside Locus (docs/design/linux-isolation.md, "Sealed instructions"): one
 * surface each, and a sheet to read the change and keep or discard it. Until then new chats use the
 * version the user saved.
 */
@Composable
private fun PersonaChanges(changes: Map<PersonaFile, String>, review: Job, onKeep: (PersonaFile) -> Unit, onDiscard: (PersonaFile) -> Unit) {
    var reviewing by rememberSaveable { mutableStateOf<String?>(null) }
    changes.keys.sortedBy { it.ordinal }.forEach { f ->
        StateSurface(Tone.Critical) {
            StateHeader(stringResource(R.string.onboarding_identity_changed_title, stringResource(f.titleRes())), Tone.Critical, icon = LocusIcons.Alert)
            Text(stringResource(R.string.onboarding_identity_changed_body, f.fileName), Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting)
            MainButton(stringResource(R.string.onboarding_identity_changed_review), { reviewing = f.name }, Modifier.padding(top = Spacing.lg).fillMaxWidth())
        }
    }
    JobStatus(review, stringResource(R.string.onboarding_shared_saving))
    val change = reviewing?.let(PersonaFile::valueOf)?.let { file -> changes[file]?.let { file to it } }
    SheetFor(change?.let { it to review.running }) { (change, running) ->
        val (file, text) = change
        LocusSheet(
            title = stringResource(R.string.onboarding_identity_review_title, file.fileName),
            subtitle = stringResource(R.string.onboarding_identity_review_body),
            onDismiss = { reviewing = null },
        ) {
            OutputBlock(text.trim().ifEmpty { stringResource(R.string.onboarding_identity_review_empty) })
            JoinedButtons(
                quiet = ButtonSpec(stringResource(R.string.onboarding_identity_review_discard), { reviewing = null; onDiscard(file) }, enabled = !running),
                main = ButtonSpec(stringResource(R.string.onboarding_identity_review_keep), { reviewing = null; onKeep(file) }, enabled = !running),
            )
        }
    }
}

/** The optional raw editor: the four Markdown files as Locus will write them. */
@Composable
private fun PersonaEditorSheet(initial: PersonaFiles, start: PersonaFile, onSave: (PersonaFiles) -> Unit, onDismiss: () -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(start.ordinal) }
    var identity by rememberSaveable { mutableStateOf(initial.identity) }
    var soul by rememberSaveable { mutableStateOf(initial.soul) }
    var user by rememberSaveable { mutableStateOf(initial.user) }
    var agents by rememberSaveable { mutableStateOf(initial.agents) }
    val files = PersonaFiles(identity, soul, user, agents)
    LocusSheet(
        title = stringResource(R.string.onboarding_identity_editor_title),
        subtitle = stringResource(R.string.onboarding_identity_editor_body),
        onDismiss = onDismiss,
        action = stringResource(R.string.onboarding_identity_editor_done),
        onAction = { onSave(files) },
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            PersonaFile.entries.forEachIndexed { i, f -> Choice(stringResource(f.titleRes()), selected = tab == i) { tab = i } }
        }
        val file = PersonaFile.entries[tab]
        ProseField(
            files[file],
            { v ->
                when (file) {
                    PersonaFile.IDENTITY -> identity = v
                    PersonaFile.SOUL -> soul = v
                    PersonaFile.USER -> user = v
                    PersonaFile.AGENTS -> agents = v
                }
            },
            label = file.fileName,
            textStyle = MonoCaption,
            minLines = 8,
            maxLines = 18,
            supportingText = files[file].length.let { n ->
                if (n > AgentHome.PERSONA_BUDGET) pluralStringResource(R.plurals.onboarding_identity_editor_over_budget, n, n, AgentHome.PERSONA_BUDGET) else stringResource(R.string.onboarding_identity_editor_budget, n, AgentHome.PERSONA_BUDGET)
            },
            isError = files[file].length > AgentHome.PERSONA_BUDGET,
        )
        if (file == PersonaFile.IDENTITY) Hint(stringResource(R.string.onboarding_identity_editor_name_hint))
    }
}

/** The questionnaire on its own, for Settings → Agent identity. */
@Composable
fun PersonaRoute(onBack: () -> Unit, viewModel: OnboardingViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // No BackHandler: back is the app's (Nav3), whose predictive back peeks at the screen underneath.
    LocusScreen(
        stringResource(R.string.onboarding_identity_route_title),
        onBack = onBack,
        largeTitle = true,
        bottomBar = {
            StepBottom {
                MainButton(
                    stringResource(if (viewModel.identitySave.running) R.string.onboarding_shared_saving else R.string.onboarding_identity_route_save),
                    { viewModel.saveIdentity(onBack) }, Modifier.fillMaxWidth(), enabled = viewModel.personaLoaded, busy = viewModel.identitySave.running,
                )
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) { IdentityFields(state, viewModel, full = true) }
    }
}

// ---- Pieces --------------------------------------------------------------------------------------

@StringRes
private fun PersonaFile.titleRes() = when (this) {
    PersonaFile.IDENTITY -> R.string.onboarding_identity_file_identity
    PersonaFile.SOUL -> R.string.onboarding_identity_file_soul
    PersonaFile.USER -> R.string.onboarding_identity_file_user
    PersonaFile.AGENTS -> R.string.onboarding_identity_file_agents
}

/** The file without Markdown headings and bullets, for the preview rows. */
private fun String.readable() = lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    .joinToString("\n") { it.removePrefix("- ").removePrefix("* ") }

@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier) {
    SupportingText(text, modifier.padding(horizontal = Spacing.sm))
}

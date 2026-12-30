package dev.locus.feature.library

import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.IconShape
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.ShapedIcon
import androidx.compose.foundation.layout.PaddingValues
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.joinSentences
import androidx.compose.runtime.mutableLongStateOf
import dev.locus.core.designsystem.shortRes
import dev.locus.core.ui.NoteText
import dev.locus.core.ui.workflowToolName
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.agent.workflow.WorkflowInputException
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.WorkflowRepository
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.model.SavedWorkflow
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.Workflow
import dev.locus.core.ui.WorkflowDraftState
import dev.locus.core.ui.WorkflowEditorSheet
import dev.locus.core.ui.RunWorkflowSheet
import dev.locus.core.ui.isBuiltInResearch
import dev.locus.core.ui.shownWorkflow
import dev.locus.core.ui.checkHow
import dev.locus.core.ui.inDisplayOrder
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Which workflow sheet Library has open. */
sealed interface LibraryWorkflowSheet {
    /** [lacksTools]: a new chat's model can't call tools, so the sheet explains instead of running. */
    data class Run(val saved: SavedWorkflow, val error: UiText? = null, val lacksTools: Boolean = false) : LibraryWorkflowSheet
    data class Edit(val saved: SavedWorkflow, val error: UiText? = null) : LibraryWorkflowSheet

    /** A copy of a built-in workflow to edit and save as the user's own; the built-in one stays as it is. */
    data class Duplicate(val saved: SavedWorkflow, val error: UiText? = null) : LibraryWorkflowSheet
    data class Remove(val saved: SavedWorkflow) : LibraryWorkflowSheet
    data class Schedule(val saved: SavedWorkflow, val error: UiText? = null) : LibraryWorkflowSheet
}

/** Library's workflows: run one in a new chat, edit or remove it (docs/design/workflows.md). */
@HiltViewModel
class LibraryWorkflowsViewModel @Inject constructor(
    private val repository: WorkflowRepository,
    projects: ProjectRepository,
) : ViewModel() {
    val all: StateFlow<List<SavedWorkflow>> = repository.all
    val projectNames: StateFlow<Map<String, String>> = projects.all.map { list -> list.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())
    private val _sheet = MutableStateFlow<LibraryWorkflowSheet?>(null)
    val sheet: StateFlow<LibraryWorkflowSheet?> = _sheet.asStateFlow()

    init {
        viewModelScope.launch { repository.refresh() }
    }

    fun open(sheet: LibraryWorkflowSheet?) {
        _sheet.value = sheet
        // A run starts a new chat on the default model: say so up front if that model can't call tools.
        if (sheet is LibraryWorkflowSheet.Run) {
            viewModelScope.launch {
                val lacks = repository.lacksTools(null)
                (_sheet.value as? LibraryWorkflowSheet.Run)?.takeIf { it.saved == sheet.saved }?.let { _sheet.value = it.copy(lacksTools = lacks) }
            }
        }
    }

    /** Runs [saved] in a new chat (its project's, for a project workflow) and opens it; [budget] is the research workflow's. */
    fun run(saved: SavedWorkflow, values: Map<String, String>, onOpenChat: (String) -> Unit, budget: TaskBudget? = null) {
        val rendered = try {
            repository.render(saved, values, budget)
        } catch (e: WorkflowInputException) {
            _sheet.value = LibraryWorkflowSheet.Run(saved, e.message?.let(UiText::Plain), (_sheet.value as? LibraryWorkflowSheet.Run)?.lacksTools == true)
            return
        }
        _sheet.value = null
        viewModelScope.launch {
            try {
                onOpenChat(repository.runInNewChat(rendered, saved.projectId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sheet.value = LibraryWorkflowSheet.Run(saved, e.message?.let(UiText::Plain) ?: UiText.Res(R.string.library_workflows_start_failed))
            }
        }
    }

    /** Saves an edited copy of a built-in workflow as a new workflow of the user's own. */
    fun saveCopy(saved: SavedWorkflow, workflow: Workflow) {
        viewModelScope.launch {
            try {
                repository.save(workflow, projectId = null, replacing = null)
                _sheet.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sheet.value = LibraryWorkflowSheet.Duplicate(saved.copy(workflow = workflow), e.message?.let(UiText::Plain) ?: UiText.Res(R.string.library_workflows_save_failed))
            }
        }
    }

    fun save(saved: SavedWorkflow, workflow: Workflow) {
        viewModelScope.launch {
            try {
                repository.save(workflow, saved.projectId, replacing = saved.workflow.id)
                _sheet.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sheet.value = LibraryWorkflowSheet.Edit(saved.copy(workflow = workflow), e.message?.let(UiText::Plain) ?: UiText.Res(R.string.library_workflows_save_failed))
            }
        }
    }

    /** Schedules [saved] with fixed [values]; it then shows in Tasks. */
    fun schedule(saved: SavedWorkflow, values: Map<String, String>, intervalMinutes: Long, onScheduled: () -> Unit) {
        try {
            repository.render(saved, values)
        } catch (e: WorkflowInputException) {
            _sheet.value = LibraryWorkflowSheet.Schedule(saved, e.message?.let(UiText::Plain))
            return
        }
        _sheet.value = null
        viewModelScope.launch {
            try {
                repository.schedule(saved, values, intervalMinutes)
                onScheduled()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sheet.value = LibraryWorkflowSheet.Schedule(saved, e.message?.let(UiText::Plain) ?: UiText.Res(R.string.library_workflows_schedule_failed))
            }
        }
    }

    private val _error = MutableStateFlow<LibraryError?>(null)

    /** Why the last remove failed, shown above the workflows until dismissed. */
    val error: StateFlow<LibraryError?> = _error.asStateFlow()

    fun dismissError() { _error.value = null }

    fun remove(saved: SavedWorkflow) {
        _sheet.value = null
        viewModelScope.launch {
            try {
                repository.delete(saved)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val why = e.message?.let(UiText::Plain) ?: UiText.Res(R.string.library_workflows_something_wrong)
                _error.value = LibraryError(
                    UiText.Res(R.string.library_workflows_something_wrong), UiText.Res(R.string.library_workflows_remove_failed, saved.workflow.name, why),
                    retry = { _error.value = null; remove(saved) },
                )
            }
        }
    }
}

/** What the list knows a workflow by: a project's, a general and a built-in one can have the same id. */
private val SavedWorkflow.listKey: String get() = (if (builtIn) "built-in:" else "own:") + key

/** The workflows in Library → Skills, each opening to its steps and actions; nothing while there are none. */
@Composable
internal fun WorkflowsCard(viewModel: LibraryWorkflowsViewModel, onOpenChat: (String) -> Unit) {
    val stored by viewModel.all.collectAsStateWithLifecycle()
    val all = remember(stored) { stored.inDisplayOrder() }
    val names by viewModel.projectNames.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val aProject = stringResource(R.string.library_workflows_a_project)
    if (all.isNotEmpty() || error != null) Column {
        error?.let { ActionProblem(it, viewModel::dismissError, Modifier.padding(bottom = Spacing.sm)) }
        JoinedList {
            all.forEach { saved -> piece { WorkflowRow(saved, saved.projectId?.let { names[it] ?: aProject }, onOpen = { open = saved.listKey }) } }
        }
    }
    SheetFor(all.firstOrNull { it.listKey == open }) { saved -> WorkflowDetails(saved, viewModel, onDismiss = { open = null }) }
    WorkflowSheets(viewModel, names, onOpenChat)
}

/** What a workflow's actions open: run it, copy or edit it, schedule it, and the question before removing it. */
@Composable
private fun WorkflowSheets(viewModel: LibraryWorkflowsViewModel, names: Map<String, String>, onOpenChat: (String) -> Unit) {
    val sheet by viewModel.sheet.collectAsStateWithLifecycle()
    SheetFor(sheet) { s ->
        when (s) {
            is LibraryWorkflowSheet.Run -> RunWorkflowSheet(
                s.saved, s.error?.asString(),
                lacksTools = s.lacksTools,
                onRun = { values, budget -> viewModel.run(s.saved, values, onOpenChat, budget) },
                onDismiss = { viewModel.open(null) },
                actionLabel = stringResource(R.string.library_workflows_run_in_chat),
            )
            is LibraryWorkflowSheet.Duplicate -> {
                // The copy starts from the built-in workflow's own (English) plan, named in the app's language.
                val copyName = stringResource(R.string.library_workflows_copy_name, shownWorkflow(s.saved).name)
                val copy = remember(s.saved) { s.saved.workflow.copy(name = copyName, createdAt = 0, updatedAt = 0) }
                WorkflowEditorSheet(
                    WorkflowDraftState.Ready(copy, projectId = null, replacing = null, error = s.error?.asString()),
                    projectName = null,
                    onSave = { w, _, _ -> viewModel.saveCopy(s.saved, w) },
                    onDismiss = { viewModel.open(null) },
                )
            }
            is LibraryWorkflowSheet.Edit -> WorkflowEditorSheet(
                WorkflowDraftState.Ready(s.saved.workflow, s.saved.projectId, replacing = s.saved.workflow.id, error = s.error?.asString()),
                projectName = s.saved.projectId?.let { names[it] },
                onSave = { w, _, _ -> viewModel.save(s.saved, w) },
                onDismiss = { viewModel.open(null) },
            )
            is LibraryWorkflowSheet.Schedule -> ScheduleSheet(s, viewModel)
            is LibraryWorkflowSheet.Remove -> ConfirmRemove(
                title = stringResource(R.string.library_workflows_remove_title, s.saved.workflow.name),
                body = stringResource(R.string.library_workflows_remove_body),
                action = stringResource(R.string.library_action_remove),
                onDismiss = { viewModel.open(null) },
                onConfirm = { viewModel.remove(s.saved) },
            )
        }
    }
}

@Composable
private fun WorkflowRow(saved: SavedWorkflow, project: String?, onOpen: () -> Unit) {
    // A built-in workflow shows its translated name, inputs and phases; a saved one, the user's own words.
    val w = shownWorkflow(saved)
    LibraryRow(
        title = w.name,
        subtitle = w.description.ifBlank { w.goal },
        onClick = onOpen,
        leading = {
            ShapedIcon(
                if (saved.builtIn) LocusIcons.Search else LocusIcons.Play, shape = IconShape.Burst,
                contentDescription = stringResource(if (saved.builtIn) R.string.library_workflows_icon_built_in else if (project != null) R.string.library_workflows_icon_project else R.string.library_workflows_icon),
            )
        },
        fact = listOfNotNull(
            if (saved.builtIn) stringResource(R.string.library_workflows_built_in) else null,
            project,
            w.updatedAt.takeIf { it > 0 }?.let { relativeTime(it) },
        ).joinToString(" · ").ifEmpty { null },
    )
}

/** One workflow: its goal, inputs, steps, what it asks before and its checks, then Run and the rest. */
@Composable
private fun WorkflowDetails(saved: SavedWorkflow, viewModel: LibraryWorkflowsViewModel, onDismiss: () -> Unit) {
    val w = shownWorkflow(saved)
    LocusSheet(w.name, onDismiss, subtitle = w.description.ifBlank { null }) {
        if (!saved.builtIn) NoteText(w.goal)
        if (w.parameters.isNotEmpty()) {
            Text(stringResource(R.string.library_workflows_inputs, w.parameters.joinToString { "${it.title} (${it.type.name.lowercase()})" }), style = LocusType.rowSupporting)
        }
        // Each step on the side it starts from, as the goal, so its number is at the edge.
        w.steps.forEachIndexed { i, step -> Text("${i + 1}. $step", Modifier.fillMaxWidth(), style = LocusType.rowSupporting.copy(textDirection = TextDirection.Content)) }
        if (w.approvals.isNotEmpty()) {
            Text(stringResource(R.string.library_workflows_asks_before, w.approvals.map { workflowToolName(it) }.distinct().joinToString()), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
        }
        w.checks.forEach { c -> SupportingText(stringResource(R.string.library_workflows_check, c.label, checkHow(c))) }
        JoinedButtons(
            quiet = ButtonSpec(stringResource(R.string.library_workflows_schedule), { viewModel.open(LibraryWorkflowSheet.Schedule(saved)) }),
            main = ButtonSpec(stringResource(R.string.library_workflows_run), { viewModel.open(LibraryWorkflowSheet.Run(saved)) }),
        )
        if (saved.builtIn) {
            // Built in: it can't be removed or changed, only copied into a workflow of the user's own.
            ActionRow(contentPadding = PaddingValues()) {
                TextButton(onClick = { viewModel.open(LibraryWorkflowSheet.Duplicate(saved)) }) { Text(stringResource(R.string.library_workflows_duplicate)) }
            }
        } else {
            SheetActions(onRemove = { viewModel.open(LibraryWorkflowSheet.Remove(saved)) }) {
                TextButton(onClick = { viewModel.open(LibraryWorkflowSheet.Edit(saved)) }) { Text(stringResource(R.string.library_action_edit)) }
            }
        }
    }
}

/** The intervals a scheduled workflow can run at: the same as Tasks'. */
private val INTERVALS = dev.locus.core.model.ScheduleIntervals.all

/**
 * "Run on a schedule": fixed inputs and an interval. Scheduled runs are read-only with nobody to ask,
 * so the sheet says up front which of the workflow's steps can't happen unattended.
 */
@Composable
internal fun ScheduleSheet(s: LibraryWorkflowSheet.Schedule, viewModel: LibraryWorkflowsViewModel) {
    // Kept for this workflow only: another one's sheet, after Android closed Locus, starts at the default.
    var interval by key(s.saved.workflow.id) { rememberSaveable { mutableLongStateOf(dev.locus.core.model.ScheduleIntervals.DEFAULT.minutes) } }
    val feedback = Locus.feedback
    val scheduledMessage = stringResource(R.string.library_workflows_scheduled)
    val limits = remember(s.saved.workflow) { dev.locus.core.agent.workflow.WorkflowScope.unattended(s.saved.workflow) }
    val research = isBuiltInResearch(s.saved)
    RunWorkflowSheet(
        s.saved, s.error?.asString(),
        // A scheduled run starts a chat on the default model, like Run; the research sheet says what it can't do unattended.
        lacksTools = false,
        scheduled = true,
        onRun = { values, _ ->
            viewModel.schedule(s.saved, values, interval) { feedback.show(scheduledMessage, Tone.Live) }
        },
        onDismiss = { viewModel.open(null) },
        actionLabel = stringResource(R.string.library_workflows_schedule),
        extra = {
            Text(stringResource(R.string.library_workflows_how_often), style = LocusType.cardTitle)
            ChoiceRow(
                stringResource(R.string.library_workflows_how_often),
                INTERVALS.map { stringResource(it.shortRes) },
                selected = dev.locus.core.model.ScheduleIntervals.indexOf(interval),
                onSelect = { interval = INTERVALS[it].minutes },
            )
            // The research sheet says in its own words what a scheduled run can't do.
            if (research) return@RunWorkflowSheet
            val lines = buildList {
                add(stringResource(R.string.library_workflows_schedule_read_only))
                if (limits.needYou.isNotEmpty()) add(stringResource(R.string.library_workflows_schedule_need_you, limits.needYou.map { workflowToolName(it) }.distinct().joinToString()))
                if (limits.changes.isNotEmpty()) add(stringResource(R.string.library_workflows_schedule_changes, limits.changes.map { workflowToolName(it) }.distinct().joinToString()))
                if (limits.noTools) add(stringResource(R.string.library_workflows_schedule_no_tools))
                add(stringResource(if (limits.fullyRuns) R.string.library_workflows_schedule_only_reads else R.string.library_workflows_schedule_run_from_chat))
            }
            Text(
                joinSentences(lines),
                style = LocusType.supporting,
                color = if (limits.fullyRuns) MaterialTheme.colorScheme.onSurfaceVariant else Locus.colors.onCautionContainer,
            )
        },
    )
}

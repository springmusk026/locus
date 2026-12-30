package dev.locus.feature.library

import androidx.compose.runtime.setValue
import dev.locus.core.designsystem.joinedItems
import dev.locus.core.designsystem.ButtonSpec
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionNote
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.ui.promptPreview
import dev.locus.core.agent.prompt.PromptTemplate
import dev.locus.core.data.repository.PromptRepository
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.model.SavedPrompt
import dev.locus.core.ui.PromptEditorSheet
import dev.locus.core.ui.StarterPromptsSheet
import dev.locus.core.ui.promptUses
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Which prompt sheet Library has open. */
sealed interface LibraryPromptSheet {
    /** [prompt] null: a new one. [error] says why the last save failed. */
    data class Edit(val prompt: SavedPrompt?, val error: UiText? = null) : LibraryPromptSheet
    data class Remove(val prompt: SavedPrompt) : LibraryPromptSheet

    /** Starter prompts by role (docs/design/saved-prompts.md, "Starter prompts"). */
    data class Starters(val error: UiText? = null) : LibraryPromptSheet
}

/** Library's saved prompts: make, edit, reorder and remove them (docs/design/saved-prompts.md). */
@HiltViewModel
class LibraryPromptsViewModel @Inject constructor(private val repository: PromptRepository) : ViewModel() {
    val all: StateFlow<List<SavedPrompt>> = repository.all
    private val _sheet = MutableStateFlow<LibraryPromptSheet?>(null)
    val sheet: StateFlow<LibraryPromptSheet?> = _sheet.asStateFlow()
    private val _error = MutableStateFlow<LibraryError?>(null)

    /** Why the last remove or move failed, shown above the prompts until dismissed. */
    val error: StateFlow<LibraryError?> = _error.asStateFlow()

    init {
        viewModelScope.launch { repository.refresh() }
    }

    fun open(sheet: LibraryPromptSheet?) {
        _sheet.value = sheet
    }

    fun dismissError() {
        _error.value = null
    }

    fun save(prompt: SavedPrompt) {
        viewModelScope.launch {
            try {
                repository.save(prompt)
                _sheet.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sheet.value = LibraryPromptSheet.Edit(prompt, UiText.Res(R.string.library_prompts_save_failed))
            }
        }
    }

    /** Adds starter prompts as ordinary saved prompts; the sheet stays open and shows them added. */
    fun addStarters(prompts: List<SavedPrompt>) {
        viewModelScope.launch {
            try {
                repository.addAll(prompts)
                if (_sheet.value is LibraryPromptSheet.Starters) _sheet.value = LibraryPromptSheet.Starters()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_sheet.value is LibraryPromptSheet.Starters) _sheet.value = LibraryPromptSheet.Starters(UiText.Res(dev.locus.core.ui.R.string.ui_starter_failed))
            }
        }
    }

    fun remove(prompt: SavedPrompt) {
        _sheet.value = null
        guarded(prompt) { repository.delete(prompt.id) }
    }

    /** Moves [prompt] one place up ([by] -1) or down (1). The `/` list and the picker follow this order. */
    fun move(prompt: SavedPrompt, by: Int) = guarded(prompt) { repository.move(prompt.id, by) }

    private fun guarded(prompt: SavedPrompt, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = LibraryError(
                    UiText.Res(R.string.library_error_save_change), UiText.Res(R.string.library_prompts_change_failed, prompt.name),
                    retry = { _error.value = null; guarded(prompt, block) },
                )
            }
        }
    }
}

/**
 * Library → Prompts: the user's saved prompts, each opening to its text and actions, then the starter prompts for someone
 * who doesn't know yet what to save. New prompt is always in reach.
 */
@Composable
internal fun PromptsTab(viewModel: LibraryPromptsViewModel = hiltViewModel()) {
    val all by viewModel.all.collectAsStateWithLifecycle()
    val sheet by viewModel.sheet.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    KindPage(add = ButtonSpec(stringResource(R.string.library_prompts_new), { viewModel.open(LibraryPromptSheet.Edit(null)) })) {
        error?.let { item(key = "error") { ActionProblem(it, viewModel::dismissError, Modifier.padding(bottom = Spacing.md)) } }
        joinedItems(all, key = { it.id }) { prompt ->
            LibraryRow(prompt.name, promptPreview(prompt.text), onClick = { open = prompt.id }, leading = { KindIcon(LibraryKind.PROMPTS, stringResource(R.string.library_prompts_icon)) })
        }
        item(key = "starters") {
            JoinedList(Modifier.padding(top = if (all.isEmpty()) 0.dp else Spacing.xl), color = MaterialTheme.colorScheme.secondaryContainer) {
                piece {
                    ListRow(
                        stringResource(dev.locus.core.ui.R.string.ui_prompt_starters), subtitle = stringResource(R.string.library_prompts_starters_body), subtitleMaxLines = Int.MAX_VALUE,
                        onClick = { viewModel.open(LibraryPromptSheet.Starters()) }, leading = { Icon(LocusIcons.Sparkle, contentDescription = null) }, trailing = { RowChevron() },
                    )
                }
            }
        }
        item(key = "note") { SectionNote(stringResource(R.string.library_prompts_note), Modifier.padding(top = Spacing.lg)) }
    }
    SheetFor(all.firstOrNull { it.id == open }) { prompt -> 
        PromptSheet(prompt, first = prompt == all.first(), last = prompt == all.last(), onOpen = viewModel::open, onMove = { viewModel.move(prompt, it) }, onDismiss = { open = null })
    }
    PromptSheets(sheet, all, viewModel)
}

/** One saved prompt whole, what it fills in, its place in the list and its actions. */
@Composable
private fun PromptSheet(prompt: SavedPrompt, first: Boolean, last: Boolean, onOpen: (LibraryPromptSheet) -> Unit, onMove: (Int) -> Unit, onDismiss: () -> Unit) {
    val template = remember(prompt.text) { PromptTemplate.parse(prompt.text) }
    LocusSheet(prompt.name, onDismiss, subtitle = promptUses(template).takeIf { !template.isPlain }) {
        CodeSurface(Modifier.fillMaxWidth()) {
            SelectionContainer { Text(prompt.text, Modifier.padding(Spacing.md), style = LocusType.source) }
        }
        SheetActions(onRemove = { onOpen(LibraryPromptSheet.Remove(prompt)) }) {
            if (!first) TextButton(onClick = { onMove(-1) }) { Text(stringResource(R.string.library_prompts_move_up)) }
            if (!last) TextButton(onClick = { onMove(1) }) { Text(stringResource(R.string.library_prompts_move_down)) }
            TextButton(onClick = { onOpen(LibraryPromptSheet.Edit(prompt)) }) { Text(stringResource(R.string.library_action_edit)) }
        }
    }
}

/** The editor, the confirmation and the starter prompts. */
@Composable
private fun PromptSheets(sheet: LibraryPromptSheet?, all: List<SavedPrompt>, viewModel: LibraryPromptsViewModel) = SheetFor(sheet?.let { it to all }) { (s, all) ->
    when (s) {
        is LibraryPromptSheet.Edit -> PromptEditorSheet(
            prompt = s.prompt,
            error = s.error?.asString(),
            onSave = viewModel::save,
            onDismiss = { viewModel.open(null) },
        )
        is LibraryPromptSheet.Remove -> ConfirmRemove(
            title = stringResource(R.string.library_prompts_remove_title, s.prompt.name),
            body = stringResource(R.string.library_prompts_remove_body),
            action = stringResource(R.string.library_action_remove),
            onDismiss = { viewModel.open(null) },
            onConfirm = { viewModel.remove(s.prompt) },
        )
        is LibraryPromptSheet.Starters -> StarterPromptsSheet(
            saved = all,
            onAdd = viewModel::addStarters,
            onDismiss = { viewModel.open(null) },
            error = s.error?.asString(),
        )
    }
}

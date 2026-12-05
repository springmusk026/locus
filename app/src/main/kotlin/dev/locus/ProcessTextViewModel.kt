package dev.locus

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.agent.TextAction
import dev.locus.core.agent.TextActionPrompts
import dev.locus.core.data.agent.TextActionEngine
import dev.locus.core.data.agent.TextActionOutcome
import dev.locus.core.ui.TextActionStep
import dev.locus.core.ui.TextActionUi
import dev.locus.core.ui.TranslateLanguage
import dev.locus.core.ui.toUiText
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

/**
 * The text-selection sheet's state (docs/design/everyday-tools.md): the selection, the step, and the one
 * request an action runs. It outlives a rotation, so a running request isn't asked twice.
 */
@HiltViewModel
class ProcessTextViewModel @Inject constructor(private val engine: TextActionEngine) : ViewModel() {
    private val state = MutableStateFlow<TextActionUi?>(null)

    /** Null until [start]; the activity shows nothing then. */
    val ui: StateFlow<TextActionUi?> = state.asStateFlow()

    private var job: Job? = null

    /**
     * Takes the selection the first time only (later calls, after a rotation, keep what's there). False when
     * there is nothing in it to work on, and the activity closes.
     */
    fun start(selected: CharSequence?, readOnly: Boolean, appLanguage: Locale): Boolean {
        if (state.value == null) {
            TextActionPrompts.select(selected)?.let { selection ->
                val languages = TranslateLanguage.choices(appLanguage)
                state.value = TextActionUi(selection, editable = !readOnly, language = languages.first(), languages = languages)
            }
        }
        return state.value != null
    }

    fun run(action: TextAction) {
        val ui = state.value ?: return
        job?.cancel()
        state.value = ui.copy(step = TextActionStep.Working(action))
        val language = ui.language.englishName.takeIf { action == TextAction.TRANSLATE }
        job = viewModelScope.launch {
            val step = when (val outcome = engine.run(action, ui.selection.text, language)) {
                is TextActionOutcome.Done -> TextActionStep.Done(action, outcome.text)
                is TextActionOutcome.NoModel -> TextActionStep.NoModel(outcome.problem?.toUiText())
                is TextActionOutcome.Failed -> TextActionStep.Failed(action, outcome.message)
            }
            state.update { it?.copy(step = step) }
        }
    }

    /** Stops the request; nothing it returns later is shown. Back to the actions. */
    fun cancel() = back()

    /** Back to the actions from any step. */
    fun back() {
        job?.cancel()
        job = null
        state.update { it?.copy(step = TextActionStep.Choose) }
    }

    fun pickLanguage() = state.update { it?.copy(step = TextActionStep.PickLanguage) }

    fun chooseLanguage(language: TranslateLanguage) = state.update { it?.copy(language = language, step = TextActionStep.Choose) }
}

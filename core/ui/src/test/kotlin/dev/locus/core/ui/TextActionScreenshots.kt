package dev.locus.core.ui

import dev.locus.core.agent.SelectedText
import dev.locus.core.agent.TextAction
import dev.locus.core.agent.TextActionPrompts
import dev.locus.core.designsystem.UiText
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test
import java.util.Locale

/** The text-selection sheet in each step (docs/design/everyday-tools.md): actions, languages, loading, result, errors. */
class TextActionScreenshots : ScreenshotTest() {
    private val selected = "Hi team, i wanted to let you know that the meeting on thursday have been moved to 3pm, please let me know if that dont work for you."
    private val selection = SelectedText(selected, selected.length)

    private fun ui(step: TextActionStep, editable: Boolean = true, selected: SelectedText = selection): TextActionUi {
        val languages = TranslateLanguage.choices(Locale.ENGLISH)
        return TextActionUi(selected, editable = editable, language = TranslateLanguage("es"), languages = languages, step = step)
    }

    private object None : TextActionCallbacks {
        override fun run(action: TextAction) = Unit
        override fun pickLanguage() = Unit
        override fun chooseLanguage(language: TranslateLanguage) = Unit
        override fun ask() = Unit
        override fun cancel() = Unit
        override fun back() = Unit
        override fun replace(text: String) = Unit
        override fun copy(text: String) = Unit
        override fun share(text: String) = Unit
        override fun openSettings() = Unit
        override fun dismiss() = Unit
    }

    private val fixed = "Hi team, I wanted to let you know that the meeting on Thursday has been moved to 3 pm. Please let me know if that doesn't work for you."

    @Test fun choose() = snap("text-action-choose", heightDp = 1000) { TextActionSheet(ui(TextActionStep.Choose), None) }

    /** A selection over the cap: the sheet says only the start is used. */
    @Test fun chooseCut() = snap("text-action-choose-cut", heightDp = 1000) {
        TextActionSheet(ui(TextActionStep.Choose, selected = SelectedText("Lorem ipsum ".repeat(900).take(TextActionPrompts.MAX_CHARS), 14_250)), None)
    }

    @Test fun languages() = snap("text-action-languages", heightDp = 1600) { TextActionSheet(ui(TextActionStep.PickLanguage), None) }

    @Test fun loading() = snap("text-action-loading") { TextActionSheet(ui(TextActionStep.Working(TextAction.TRANSLATE)), None) }

    @Test fun result() = snap("text-action-result") { TextActionSheet(ui(TextActionStep.Done(TextAction.FIX_GRAMMAR, fixed)), None) }

    /** EXTRA_PROCESS_TEXT_READONLY: no Replace, only Copy and Share. */
    @Test fun resultReadOnly() = snap("text-action-result-read-only") {
        TextActionSheet(ui(TextActionStep.Done(TextAction.FIX_GRAMMAR, fixed), editable = false), None)
    }

    /** An editable field, but the selection was cut: Replace is off, and the sheet says why. */
    @Test fun resultCut() = snap("text-action-result-cut") {
        TextActionSheet(ui(TextActionStep.Done(TextAction.SHORTER, "Short."), selected = SelectedText("a".repeat(TextActionPrompts.MAX_CHARS), 12_000)), None)
    }

    @Test fun noModel() = snap("text-action-no-model") { TextActionSheet(ui(TextActionStep.NoModel()), None) }

    @Test fun noKey() = snap("text-action-no-key") {
        TextActionSheet(ui(TextActionStep.NoModel(UiText.Plain("Add an API key for OpenRouter in Settings → Models and network."))), None)
    }

    @Test fun failed() = snap("text-action-failed") { TextActionSheet(ui(TextActionStep.Failed(TextAction.REWRITE)), None) }

    @Test fun failedWithMessage() = snap("text-action-failed-message") {
        TextActionSheet(ui(TextActionStep.Failed(TextAction.REWRITE, "429: rate limit reached, try again in 20 s")), None)
    }
}

package dev.locus.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import dev.locus.core.agent.SelectedText
import dev.locus.core.agent.TextAction
import dev.locus.core.agent.TextActionPrompts
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import java.text.NumberFormat
import java.util.Locale

/** A language Translate writes, by BCP 47 [tag]. [englishName] is what the request says; the sheet names it in the app's language. */
data class TranslateLanguage(val tag: String) {
    private val locale: Locale get() = Locale.forLanguageTag(tag)
    val englishName: String get() = locale.getDisplayName(Locale.ENGLISH)

    /** The language's name in [inLocale], capitalised as a list item ("Español", "Inglés"). */
    fun shownIn(inLocale: Locale): String = inline(inLocale).replaceFirstChar { it.titlecase(inLocale) }

    /** The name as it reads inside a sentence ("al inglés", "into Spanish"). */
    fun inline(inLocale: Locale): String = locale.getDisplayName(inLocale)

    companion object {
        /** The languages offered after the app's own: Locus's four, then widely used ones. */
        private val OFFERED = listOf("en", "es", "pt-BR", "zh-Hans", "fr", "de", "it", "ja", "ko", "hi", "ar", "ru", "nl", "tr", "id", "pl", "vi", "uk")

        /** [appLanguage] first (the default target), then [OFFERED] without it. */
        fun choices(appLanguage: Locale): List<TranslateLanguage> {
            val own = TranslateLanguage(appLanguage.toLanguageTag())
            return listOf(own) + OFFERED.filter { Locale.forLanguageTag(it).language != appLanguage.language }.map(::TranslateLanguage)
        }
    }
}

/** Where the text-selection sheet is. */
sealed interface TextActionStep {
    data object Choose : TextActionStep

    data object PickLanguage : TextActionStep

    data class Working(val action: TextAction) : TextActionStep

    data class Done(val action: TextAction, val text: String) : TextActionStep

    /** No model to ask; [problem] says why when it's a key or a sign-in rather than no model at all. */
    data class NoModel(val problem: UiText? = null) : TextActionStep

    data class Failed(val action: TextAction, val message: String? = null) : TextActionStep
}

/**
 * What the sheet shows: the [selection], whether the other app lets Locus put text back ([editable]: not
 * EXTRA_PROCESS_TEXT_READONLY), the [step] and the translation target ([language], one of [languages]).
 */
data class TextActionUi(
    val selection: SelectedText,
    val editable: Boolean,
    val language: TranslateLanguage,
    val languages: List<TranslateLanguage>,
    val step: TextActionStep = TextActionStep.Choose,
) {
    /** Replace would drop whatever was cut off, so it is only offered for the whole selection. */
    val canReplace: Boolean get() = editable && !selection.cut
}

/** What the sheet's buttons do; the activity handles leaving (Replace, Ask, Settings, dismiss). */
interface TextActionCallbacks {
    fun run(action: TextAction)
    fun pickLanguage()
    fun chooseLanguage(language: TranslateLanguage)
    fun ask()
    fun cancel()
    fun back()
    fun replace(text: String)
    fun copy(text: String)
    fun share(text: String)
    fun openSettings()
    fun dismiss()
}

/**
 * Locus in another app's text-selection menu (docs/design/everyday-tools.md): Rewrite, Fix grammar,
 * Shorter and Translate run one request on the default model; Ask opens a new chat with the text. The
 * result can be copied or shared, and put back into the field it came from when that field is editable.
 */
@Composable
fun TextActionSheet(ui: TextActionUi, on: TextActionCallbacks, modifier: Modifier = Modifier) {
    val locale = LocalConfiguration.current.locales[0]
    when (val step = ui.step) {
        TextActionStep.Choose -> ChooseSheet(ui, locale, on, modifier)
        TextActionStep.PickLanguage -> LanguageSheet(ui, locale, on, modifier)
        is TextActionStep.Working -> LocusSheet(title = workingTitle(step.action, ui.language, locale), onDismiss = on::dismiss, modifier = modifier) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
                InlineSpinner()
                SupportingText(stringResource(R.string.ui_text_action_working_note))
            }
            WideOutlined(stringResource(DesignR.string.common_cancel), on::cancel)
        }
        is TextActionStep.Done -> DoneSheet(ui, step, locale, on, modifier)
        is TextActionStep.NoModel -> LocusSheet(title = stringResource(R.string.ui_text_action_no_model_title), onDismiss = on::dismiss, modifier = modifier) {
            Banner(
                text = step.problem?.asString() ?: stringResource(R.string.ui_text_action_no_model_text),
                tone = Tone.Caution,
                actionsBelow = true,
            ) { TextButton(onClick = on::openSettings) { Text(stringResource(R.string.ui_text_action_open_settings), style = LocusType.label) } }
            WideOutlined(stringResource(DesignR.string.common_back), on::back)
        }
        is TextActionStep.Failed -> LocusSheet(title = stringResource(R.string.ui_text_action_failed_title), onDismiss = on::dismiss, modifier = modifier) {
            Banner(
                text = step.message ?: stringResource(R.string.ui_text_action_failed_text),
                tone = Tone.Critical,
                actionsBelow = true,
            ) { TextButton(onClick = { on.run(step.action) }) { Text(stringResource(DesignR.string.common_try_again), style = LocusType.label) } }
            WideOutlined(stringResource(DesignR.string.common_back), on::back)
        }
    }
}

@Composable
private fun ChooseSheet(ui: TextActionUi, locale: Locale, on: TextActionCallbacks, modifier: Modifier = Modifier) {
    LocusSheet(
        modifier = modifier,
        title = stringResource(R.string.ui_text_action_title),
        subtitle = stringResource(R.string.ui_text_action_quote, preview(ui.selection.text)),
        onDismiss = on::dismiss,
    ) {
        if (ui.selection.cut) {
            val numbers = NumberFormat.getIntegerInstance(locale)
            SupportingText(stringResource(R.string.ui_text_action_cut, numbers.format(TextActionPrompts.MAX_CHARS), numbers.format(ui.selection.selectedLength)))
        }
        CardGroup {
            ActionItem(R.string.ui_text_action_rewrite, R.string.ui_text_action_rewrite_sub, LocusIcons.Edit) { on.run(TextAction.REWRITE) }
            GroupDivider(inset = Insets.iconRow)
            ActionItem(R.string.ui_text_action_fix, R.string.ui_text_action_fix_sub, LocusIcons.Check) { on.run(TextAction.FIX_GRAMMAR) }
            GroupDivider(inset = Insets.iconRow)
            ActionItem(R.string.ui_text_action_shorter, R.string.ui_text_action_shorter_sub, LocusIcons.Compact) { on.run(TextAction.SHORTER) }
            GroupDivider(inset = Insets.iconRow)
            ListRow(
                title = stringResource(R.string.ui_text_action_translate),
                subtitle = stringResource(R.string.ui_text_action_translate_into, ui.language.inline(locale)),
                subtitleMaxLines = Int.MAX_VALUE,
                onClick = { on.run(TextAction.TRANSLATE) },
                leading = { IconTile(LocusIcons.Globe) },
                trailing = { TextButton(onClick = on::pickLanguage) { Text(stringResource(R.string.ui_text_action_change_language), style = LocusType.label) } },
            )
        }
        CardGroup {
            ActionItem(R.string.ui_text_action_ask, R.string.ui_text_action_ask_sub, LocusIcons.Chats, on::ask)
        }
        SupportingText(stringResource(R.string.ui_text_action_note))
        WideOutlined(stringResource(DesignR.string.common_cancel), on::dismiss)
    }
}

@Composable
private fun ActionItem(title: Int, subtitle: Int, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    ListRow(
        title = stringResource(title),
        subtitle = stringResource(subtitle),
        subtitleMaxLines = Int.MAX_VALUE,
        onClick = onClick,
        leading = { IconTile(icon) },
    )
}

@Composable
private fun LanguageSheet(ui: TextActionUi, locale: Locale, on: TextActionCallbacks, modifier: Modifier = Modifier) {
    LocusSheet(title = stringResource(R.string.ui_text_action_languages_title), onDismiss = on::dismiss, modifier = modifier) {
        CardGroup {
            ui.languages.forEachIndexed { i, language ->
                if (i > 0) GroupDivider()
                ListRow(
                    title = language.shownIn(locale),
                    subtitle = stringResource(R.string.ui_text_action_app_language).takeIf { i == 0 },
                    onClick = { on.chooseLanguage(language) },
                    trailing = { RadioButton(selected = language == ui.language, onClick = { on.chooseLanguage(language) }) },
                )
            }
        }
        WideOutlined(stringResource(DesignR.string.common_back), on::back)
    }
}

@Composable
private fun DoneSheet(ui: TextActionUi, step: TextActionStep.Done, locale: Locale, on: TextActionCallbacks, modifier: Modifier = Modifier) {
    LocusSheet(
        modifier = modifier,
        title = doneTitle(step.action, ui.language, locale),
        onDismiss = on::dismiss,
    ) {
        LocusCard {
            SelectionContainer { Text(step.text, style = LocusType.body) }
        }
        if (ui.editable && !ui.canReplace) SupportingText(stringResource(R.string.ui_text_action_replace_off_cut))
        // What to do with the result, together and alike: Copy, Share and (when the field takes it back)
        // Replace, last at the end where the thumb is. Going back is the wide button, as on the other steps.
        ActionRow {
            TextButton(onClick = { on.copy(step.text) }) { Text(stringResource(DesignR.string.common_copy), style = LocusType.label) }
            TextButton(onClick = { on.share(step.text) }) { Text(stringResource(DesignR.string.common_share), style = LocusType.label) }
            if (ui.canReplace) {
                TextButton(onClick = { on.replace(step.text) }) { Text(stringResource(R.string.ui_text_action_replace), style = LocusType.label) }
            }
        }
        WideOutlined(stringResource(R.string.ui_text_action_another), on::back)
    }
}

@Composable
private fun WideOutlined(label: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)) {
            Text(label, style = LocusType.label, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun workingTitle(action: TextAction, language: TranslateLanguage, locale: Locale): String = when (action) {
    TextAction.REWRITE -> stringResource(R.string.ui_text_action_working_rewrite)
    TextAction.FIX_GRAMMAR -> stringResource(R.string.ui_text_action_working_fix)
    TextAction.SHORTER -> stringResource(R.string.ui_text_action_working_shorter)
    TextAction.TRANSLATE -> stringResource(R.string.ui_text_action_working_translate, language.inline(locale))
}

@Composable
private fun doneTitle(action: TextAction, language: TranslateLanguage, locale: Locale): String = when (action) {
    TextAction.REWRITE -> stringResource(R.string.ui_text_action_done_rewrite)
    TextAction.FIX_GRAMMAR -> stringResource(R.string.ui_text_action_done_fix)
    TextAction.SHORTER -> stringResource(R.string.ui_text_action_done_shorter)
    TextAction.TRANSLATE -> stringResource(R.string.ui_text_action_done_translate, language.inline(locale))
}

/** The selection's start on one line, for the sheet's subtitle. */
private fun preview(text: String): String {
    val line = text.replace(Regex("\\s+"), " ").trim()
    return if (line.length <= PREVIEW_CHARS) line else line.take(PREVIEW_CHARS).trimEnd() + "…"
}

private const val PREVIEW_CHARS = 140

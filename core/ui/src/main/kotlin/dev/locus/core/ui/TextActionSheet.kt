package dev.locus.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.SelectedText
import dev.locus.core.agent.TextAction
import dev.locus.core.agent.TextActionPrompts
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import java.text.NumberFormat
import java.util.Locale
import dev.locus.core.designsystem.RadioRow
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.isLargeFont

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
            MainButton(stringResource(DesignR.string.common_cancel), on::cancel, Modifier.fillMaxWidth(), tonal = true)
        }
        is TextActionStep.Done -> DoneSheet(ui, step, locale, on, modifier)
        is TextActionStep.NoModel -> ProblemSheet(
            title = stringResource(R.string.ui_text_action_no_model_title),
            text = step.problem?.asString() ?: stringResource(R.string.ui_text_action_no_model_text),
            tone = Tone.Caution,
            fix = ButtonSpec(stringResource(R.string.ui_text_action_open_settings), on::openSettings),
            on, modifier,
        )
        is TextActionStep.Failed -> ProblemSheet(
            title = stringResource(R.string.ui_text_action_failed_title),
            text = step.message ?: stringResource(R.string.ui_text_action_failed_text),
            tone = Tone.Critical,
            fix = ButtonSpec(stringResource(DesignR.string.common_try_again), { on.run(step.action) }),
            on, modifier,
        )
    }
}

/** Why nothing came back: [text] on its state's colour, and [fix] beside the way back. */
@Composable
private fun ProblemSheet(title: String, text: String, tone: Tone, fix: ButtonSpec, on: TextActionCallbacks, modifier: Modifier = Modifier) {
    LocusSheet(title = title, onDismiss = on::dismiss, modifier = modifier) {
        StateSurface(tone) { Text(text, style = LocusType.body) }
        JoinedButtons(quiet = ButtonSpec(stringResource(DesignR.string.common_back), on::back), main = fix)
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
        JoinedList {
            piece { ActionItem(R.string.ui_text_action_rewrite, R.string.ui_text_action_rewrite_sub, LocusIcons.Edit) { on.run(TextAction.REWRITE) } }
            piece { ActionItem(R.string.ui_text_action_fix, R.string.ui_text_action_fix_sub, LocusIcons.Check) { on.run(TextAction.FIX_GRAMMAR) } }
            piece { ActionItem(R.string.ui_text_action_shorter, R.string.ui_text_action_shorter_sub, LocusIcons.Compact) { on.run(TextAction.SHORTER) } }
            piece { TranslateItem(ui, locale, on) }
        }
        // Not one more thing to do with the text here: it opens a chat in Locus.
        JoinedList { piece { ActionItem(R.string.ui_text_action_ask, R.string.ui_text_action_ask_sub, LocusIcons.Chats, Tone.Brand, on::ask) } }
        SupportingText(stringResource(R.string.ui_text_action_note))
        ActionRow { TextButton(onClick = on::dismiss) { Text(stringResource(DesignR.string.common_cancel), style = LocusType.label) } }
    }
}

/** Translate, and Change for its language: beside it, or under it with large text, where the word wouldn't fit beside. */
@Composable
private fun TranslateItem(ui: TextActionUi, locale: Locale, on: TextActionCallbacks) {
    val change = @Composable { TextButton(onClick = on::pickLanguage) { Text(stringResource(R.string.ui_text_action_change_language), style = LocusType.label) } }
    val below = isLargeFont()
    ListRow(
        title = stringResource(R.string.ui_text_action_translate),
        subtitle = stringResource(R.string.ui_text_action_translate_into, ui.language.inline(locale)),
        subtitleMaxLines = Int.MAX_VALUE,
        onClick = { on.run(TextAction.TRANSLATE) },
        leading = { ShapedIcon(LocusIcons.Globe) },
        trailing = if (below) null else ({ change() }),
        meta = change.takeIf { below },
        strong = true,
    )
}

@Composable
private fun ActionItem(title: Int, subtitle: Int, icon: androidx.compose.ui.graphics.vector.ImageVector, tone: Tone = Tone.Neutral, onClick: () -> Unit) {
    ListRow(
        title = stringResource(title),
        subtitle = stringResource(subtitle),
        subtitleMaxLines = Int.MAX_VALUE,
        onClick = onClick,
        leading = { ShapedIcon(icon, tone = tone) },
        strong = true,
    )
}

@Composable
private fun LanguageSheet(ui: TextActionUi, locale: Locale, on: TextActionCallbacks, modifier: Modifier = Modifier) {
    LocusSheet(title = stringResource(R.string.ui_text_action_languages_title), onDismiss = on::dismiss, modifier = modifier) {
        JoinedList {
            ui.languages.forEachIndexed { i, language ->
                piece {
                    RadioRow(
                        title = language.shownIn(locale),
                        selected = language == ui.language,
                        onSelect = { on.chooseLanguage(language) },
                        subtitle = stringResource(R.string.ui_text_action_app_language).takeIf { i == 0 },
                    )
                }
            }
        }
        ActionRow { TextButton(onClick = on::back) { Text(stringResource(DesignR.string.common_back), style = LocusType.label) } }
    }
}

@Composable
private fun DoneSheet(ui: TextActionUi, step: TextActionStep.Done, locale: Locale, on: TextActionCallbacks, modifier: Modifier = Modifier) {
    LocusSheet(
        modifier = modifier,
        title = doneTitle(step.action, ui.language, locale),
        onDismiss = on::dismiss,
    ) {
        JoinedPiece(0, 1) {
            SelectionContainer(Modifier.padding(Spacing.lg)) { Text(step.text, style = LocusType.body) }
        }
        if (ui.editable && !ui.canReplace) SupportingText(stringResource(R.string.ui_text_action_replace_off_cut))
        val copy = ButtonSpec(stringResource(DesignR.string.common_copy), { on.copy(step.text) })
        val share = ButtonSpec(stringResource(DesignR.string.common_share), { on.share(step.text) })
        // The result's own next step is the large one: back into the field it came from where that takes it, else Copy.
        if (ui.canReplace) {
            JoinedButtons(quiet = copy, main = ButtonSpec(stringResource(R.string.ui_text_action_replace), { on.replace(step.text) }))
        } else {
            JoinedButtons(quiet = share, main = copy)
        }
        ActionRow {
            if (ui.canReplace) TextButton(onClick = share.onClick) { Text(share.label, style = LocusType.label) }
            TextButton(onClick = on::back) { Text(stringResource(R.string.ui_text_action_another), style = LocusType.label) }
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

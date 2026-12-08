package dev.locus.core.ui

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.prompt.PromptStore
import dev.locus.core.agent.prompt.PromptTemplate
import dev.locus.core.agent.prompt.PromptValues
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ChipFlow
import dev.locus.core.designsystem.ChipVariant
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.SavedPrompt

/** Who a pack of starter prompts is for (docs/design/saved-prompts.md, "Starter prompts"). */
enum class StarterRole(@param:StringRes val label: Int, val icon: ImageVector) {
    STUDENTS(R.string.ui_starter_role_students, LocusIcons.Note),
    WRITERS(R.string.ui_starter_role_writers, LocusIcons.Edit),
    BUSINESS(R.string.ui_starter_role_business, LocusIcons.Target),
    RESEARCHERS(R.string.ui_starter_role_researchers, LocusIcons.Search),
    DEVELOPERS(R.string.ui_starter_role_developers, LocusIcons.Code),
    EVERYDAY(R.string.ui_starter_role_everyday, LocusIcons.Home),
}

/**
 * One starter prompt: a name and a text in the app's language, read when it is added. Once added it is an
 * ordinary saved prompt, the user's to change or remove; nothing ties it back to this list.
 */
data class StarterPrompt(val role: StarterRole, @param:StringRes val name: Int, @param:StringRes val text: Int) {
    fun toSaved(resources: Resources): SavedPrompt = SavedPrompt(id = "", name = resources.getString(name), text = resources.getString(text))
}

/** The curated starter prompts, by role, in the order the sheet shows them. */
object StarterPrompts {
    val all: List<StarterPrompt> = listOf(
        StarterPrompt(StarterRole.STUDENTS, R.string.ui_starter_flashcards_name, R.string.ui_starter_flashcards_text),
        StarterPrompt(StarterRole.STUDENTS, R.string.ui_starter_quiz_pdf_name, R.string.ui_starter_quiz_pdf_text),
        StarterPrompt(StarterRole.STUDENTS, R.string.ui_starter_explain_name, R.string.ui_starter_explain_text),
        StarterPrompt(StarterRole.STUDENTS, R.string.ui_starter_study_plan_name, R.string.ui_starter_study_plan_text),
        StarterPrompt(StarterRole.WRITERS, R.string.ui_starter_tighten_name, R.string.ui_starter_tighten_text),
        StarterPrompt(StarterRole.WRITERS, R.string.ui_starter_email_reply_name, R.string.ui_starter_email_reply_text),
        StarterPrompt(StarterRole.WRITERS, R.string.ui_starter_headlines_name, R.string.ui_starter_headlines_text),
        StarterPrompt(StarterRole.WRITERS, R.string.ui_starter_outline_name, R.string.ui_starter_outline_text),
        StarterPrompt(StarterRole.BUSINESS, R.string.ui_starter_receipts_name, R.string.ui_starter_receipts_text),
        StarterPrompt(StarterRole.BUSINESS, R.string.ui_starter_customer_reply_name, R.string.ui_starter_customer_reply_text),
        StarterPrompt(StarterRole.BUSINESS, R.string.ui_starter_competitors_name, R.string.ui_starter_competitors_text),
        StarterPrompt(StarterRole.BUSINESS, R.string.ui_starter_social_name, R.string.ui_starter_social_text),
        StarterPrompt(StarterRole.RESEARCHERS, R.string.ui_starter_sources_name, R.string.ui_starter_sources_text),
        StarterPrompt(StarterRole.RESEARCHERS, R.string.ui_starter_summarise_pdf_name, R.string.ui_starter_summarise_pdf_text),
        StarterPrompt(StarterRole.RESEARCHERS, R.string.ui_starter_papers_name, R.string.ui_starter_papers_text),
        StarterPrompt(StarterRole.RESEARCHERS, R.string.ui_starter_notes_table_name, R.string.ui_starter_notes_table_text),
        StarterPrompt(StarterRole.DEVELOPERS, R.string.ui_starter_explain_code_name, R.string.ui_starter_explain_code_text),
        StarterPrompt(StarterRole.DEVELOPERS, R.string.ui_starter_script_name, R.string.ui_starter_script_text),
        StarterPrompt(StarterRole.DEVELOPERS, R.string.ui_starter_error_name, R.string.ui_starter_error_text),
        StarterPrompt(StarterRole.DEVELOPERS, R.string.ui_starter_commit_name, R.string.ui_starter_commit_text),
        StarterPrompt(StarterRole.EVERYDAY, R.string.ui_starter_meals_name, R.string.ui_starter_meals_text),
        StarterPrompt(StarterRole.EVERYDAY, R.string.ui_starter_weekly_reminder_name, R.string.ui_starter_weekly_reminder_text),
        StarterPrompt(StarterRole.EVERYDAY, R.string.ui_starter_split_bill_name, R.string.ui_starter_split_bill_text),
        StarterPrompt(StarterRole.EVERYDAY, R.string.ui_starter_packing_name, R.string.ui_starter_packing_text),
    )

    fun of(role: StarterRole): List<StarterPrompt> = all.filter { it.role == role }
}

/**
 * A starter's text as a person reads it in a list: its blanks as [Label] and the text it works on as "…", on
 * one line.
 */
fun starterPreview(text: String): String {
    val template = PromptTemplate.parse(text)
    val values = PromptValues(selection = "…", clipboard = "…", fields = template.fields.associate { it.key to "[${it.label}]" })
    return template.expand(values).replace(Regex("\\s+"), " ").trim()
}

/**
 * Starter prompts by role (docs/design/saved-prompts.md, "Starter prompts"): a row of roles, that role's prompts
 * with Add on each, and Add all for the pack. Added ones show as added (by name or text, as
 * [PromptStore.alreadySaved] counts them) and become ordinary saved prompts, in the app's language. The sheet stays
 * open, so several roles can be added in a row.
 */
@Composable
fun StarterPromptsSheet(
    saved: List<SavedPrompt>,
    onAdd: (List<SavedPrompt>) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    error: String? = null,
) {
    var role by rememberSaveable { mutableIntStateOf(0) }
    val resources = LocalResources.current
    val current = StarterRole.entries[role]
    // Read in the language shown now, so what is added reads as the user does.
    val pack = remember(current, resources) { StarterPrompts.of(current).map { it.toSaved(resources) } }
    val missing = pack.filterNot { PromptStore.alreadySaved(it, saved) }
    LocusSheet(title = stringResource(R.string.ui_starter_title), subtitle = stringResource(R.string.ui_starter_subtitle), onDismiss = onDismiss, modifier = modifier) {
        error?.let { Banner(it, Tone.Critical) }
        ChipFlow {
            StarterRole.entries.forEachIndexed { i, r ->
                LocusChip(stringResource(r.label), variant = ChipVariant.Filter, selected = i == role, onClick = { role = i })
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            SectionLabel(
                stringResource(current.label),
                action = if (missing.isNotEmpty()) pluralStringResource(R.plurals.ui_starter_add_all, missing.size, missing.size) else null,
                onAction = if (missing.isNotEmpty()) ({ onAdd(missing) }) else null,
            )
            CardGroup {
                pack.forEachIndexed { i, p ->
                    if (i > 0) GroupDivider(inset = Insets.iconRow)
                    StarterRow(p, added = PromptStore.alreadySaved(p, saved), onAdd = { onAdd(listOf(p)) })
                }
            }
        }
        SupportingText(stringResource(R.string.ui_starter_note))
    }
}

@Composable
private fun StarterRow(prompt: SavedPrompt, added: Boolean, onAdd: () -> Unit) {
    val preview = remember(prompt.text) { starterPreview(prompt.text) }
    ListRow(
        title = prompt.name,
        subtitle = preview,
        subtitleMaxLines = 3,
        titleMaxLines = 2,
        leading = { IconTile(LocusIcons.Prompt) },
        trailing = {
            if (added) {
                Icon(
                    LocusIcons.Check,
                    contentDescription = stringResource(R.string.ui_starter_added, prompt.name),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = Spacing.md).size(IconSize.medium),
                )
            } else {
                TextButton(onClick = onAdd) { Text(stringResource(R.string.ui_starter_add)) }
            }
        },
    )
}

package dev.locus.feature.settings

import android.content.res.Resources
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import dev.locus.core.data.network.SavedNetworkSecrets
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SecretContent
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.StatusPill
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.rememberTypedSecret
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.FieldOwner
import dev.locus.core.model.FieldProblem
import dev.locus.core.model.RequestFieldRules
import dev.locus.core.model.RequestFields

/** One field added to a provider's requests, in the editor: its name, and its new value as JSON when the user typed one. */
internal data class FieldDraft(val name: String, val newValue: String? = null) {
    /** Never the value: it may be a secret. */
    override fun toString() = "FieldDraft($name, new=${newValue != null})"
}

/** [problem] in words that name the field and say why. */
internal fun fieldProblemInWords(res: Resources, problem: FieldProblem): String = when (problem) {
    FieldProblem.NotJson -> res.getString(R.string.settings_fields_problem_json)
    FieldProblem.NotObject -> res.getString(R.string.settings_fields_problem_object)
    FieldProblem.TooLong -> res.getString(R.string.settings_fields_problem_long, RequestFields.MAX_LENGTH)
    FieldProblem.TooMany -> res.getString(R.string.settings_fields_problem_many, RequestFields.MAX_FIELDS)
    FieldProblem.TooDeep -> res.getString(R.string.settings_fields_problem_deep, RequestFields.MAX_DEPTH)
    is FieldProblem.Duplicate -> problem.name?.let { res.getString(R.string.settings_fields_problem_twice, it) } ?: res.getString(R.string.settings_fields_problem_twice_inside)
    is FieldProblem.NeedsObject -> res.getString(R.string.settings_fields_problem_needs_object, problem.name)
    is FieldProblem.Owned -> res.getString(ownerText(problem.owner), problem.path)
}

private fun ownerText(owner: FieldOwner): Int = when (owner) {
    FieldOwner.MODEL -> R.string.settings_fields_owner_model
    FieldOwner.CONVERSATION -> R.string.settings_fields_owner_conversation
    FieldOwner.TOOLS -> R.string.settings_fields_owner_tools
    FieldOwner.REPLY -> R.string.settings_fields_owner_reply
    FieldOwner.THINKING -> R.string.settings_fields_owner_thinking
    FieldOwner.LIMIT -> R.string.settings_fields_owner_limit
    FieldOwner.HISTORY -> R.string.settings_fields_owner_history
    FieldOwner.CACHE -> R.string.settings_fields_owner_cache
}

/** The provider editor's "Extra request fields" row, under Network; opens [ProviderFieldsSheet]. */
@Composable
internal fun ProviderFieldsRow(draft: NetworkDraft, onOpen: () -> Unit) {
    CardGroup {
        ListRow(
            title = stringResource(R.string.settings_fields_title),
            subtitle = if (draft.fields.isEmpty()) stringResource(R.string.settings_fields_none) else draft.fields.joinToString(", ") { it.name },
            subtitleMaxLines = 2,
            onClick = onOpen,
            leading = { IconTile(LocusIcons.Code) },
            trailing = { RowChevron() },
        )
    }
}

/** The fields added to every request of a provider (#898): their names, with a way to remove each, and "Add fields". */
@Composable
internal fun ProviderFieldsSheet(
    providerId: String,
    providerName: String,
    format: ApiFormat,
    draft: NetworkDraft,
    savedSecrets: SavedNetworkSecrets,
    onDismiss: () -> Unit,
) {
    var adding by remember { mutableStateOf(false) }
    LocusSheet(
        title = stringResource(R.string.settings_fields_title),
        subtitle = stringResource(R.string.settings_pnet_subtitle, providerName),
        onDismiss = onDismiss,
        action = stringResource(R.string.settings_pnet_done),
        onAction = onDismiss,
    ) {
        CardGroup {
            draft.fields.forEachIndexed { i, field ->
                if (i > 0) GroupDivider()
                val saved = savedSecrets.hasField(providerId, field.name)
                val owner = RequestFieldRules.owner(format, field.name)
                ListRow(
                    title = field.name,
                    titleMaxLines = 2,
                    subtitle = when {
                        // Locus started sending it itself since it was added.
                        owner != null -> fieldProblemInWords(LocalResources.current, FieldProblem.Owned(field.name, owner))
                        field.newValue != null -> stringResource(R.string.settings_pnet_header_new_value)
                        saved -> stringResource(R.string.settings_pnet_header_saved)
                        else -> null
                    },
                    subtitleMaxLines = Int.MAX_VALUE,
                    // Under the name: beside the button it pushed the button out of the row at a large font.
                    meta = if (owner == null && field.newValue == null && !saved) ({ StatusPill(stringResource(R.string.settings_pnet_header_no_value), Tone.Caution) }) else null,
                    trailing = {
                        IconButton(onClick = { draft.fields.removeAt(i) }) {
                            Icon(LocusIcons.Trash, contentDescription = stringResource(R.string.settings_pnet_header_remove, field.name))
                        }
                    },
                )
            }
            if (draft.fields.isNotEmpty()) GroupDivider()
            AddRow(stringResource(R.string.settings_fields_add)) { adding = true }
        }
        SupportingText(stringResource(R.string.settings_fields_note))
        SupportingText(stringResource(R.string.settings_fields_cost_note))
    }

    if (adding) {
        AddFieldsSheet(
            format = format,
            existing = draft.fields.map { it.name },
            onAdd = { added ->
                draft.addFields(added)
                adding = false
            },
            onDismiss = { adding = false },
        )
    }
}

/** A JSON object typed or pasted, checked as it's typed, with what it adds listed under it. */
@Composable
private fun AddFieldsSheet(format: ApiFormat, existing: List<String>, onAdd: (Map<String, String>) -> Unit, onDismiss: () -> Unit) {
    // A value may be a credential: in memory only, never in saved state (#554), and the window is secure while it shows.
    var text by rememberTypedSecret("provider-fields-json")
    SecretContent()
    val parsed = remember(text, format) { if (text.isBlank()) null else RequestFields.parse(text, format) }
    val fields = parsed?.fields.orEmpty()
    // Another spelling of a saved name is the same field to some servers, so it takes its place.
    fun replaces(name: String) = existing.any { RequestFieldRules.normalize(it) == RequestFieldRules.normalize(name) }
    val tooMany = existing.size + fields.keys.count { !replaces(it) } > RequestFields.MAX_FIELDS
    val problem = parsed?.problem ?: FieldProblem.TooMany.takeIf { tooMany }
    LocusSheet(
        title = stringResource(R.string.settings_fields_add),
        onDismiss = onDismiss,
        action = stringResource(R.string.settings_pnet_add),
        actionEnabled = fields.isNotEmpty() && problem == null,
        onAction = { onAdd(fields.mapValues { it.value.toString() }) },
    ) {
        OutlinedTextField(
            text,
            { text = it },
            label = { Text(stringResource(R.string.settings_fields_json)) },
            placeholder = { Text(stringResource(R.string.settings_fields_json_placeholder), style = LocusType.mono) },
            textStyle = LocusType.mono,
            isError = problem != null,
            supportingText = { Text(problem?.let { fieldProblemInWords(LocalResources.current, it) } ?: stringResource(R.string.settings_fields_json_hint)) },
            minLines = 4,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth(),
        )
        if (problem == null && fields.isNotEmpty()) {
            SectionLabel(stringResource(R.string.settings_fields_preview))
            CardGroup {
                fields.entries.forEachIndexed { i, (name, value) ->
                    if (i > 0) GroupDivider()
                    ListRow(
                        title = name,
                        titleMaxLines = 2,
                        subtitle = value.toString(),
                        subtitleMaxLines = 4,
                        meta = if (replaces(name)) ({ SupportingText(stringResource(R.string.settings_fields_replaces)) }) else null,
                    )
                }
            }
        }
        SupportingText(stringResource(R.string.settings_fields_placeholders, "{chat_id}", "{app_version}"))
    }
}

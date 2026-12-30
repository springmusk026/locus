package dev.locus.feature.library

import dev.locus.core.designsystem.MainButton
import androidx.compose.runtime.rememberUpdatedState
import dev.locus.core.designsystem.asString
import androidx.compose.runtime.LaunchedEffect
import dev.locus.core.designsystem.JoinedList
import android.content.res.Resources
import androidx.compose.ui.platform.LocalResources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.integrations.Integration
import dev.locus.core.data.mcp.McpTemplate
import dev.locus.core.data.mcp.McpTemplates
import dev.locus.core.data.mcp.SavedKeys
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.ConnectorIcon
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.rememberTypedSecret
import dev.locus.core.ui.authSummaryText
import dev.locus.core.ui.bylineText
import dev.locus.core.ui.descriptionText
import dev.locus.core.ui.displayName
import dev.locus.core.ui.fieldLabel
import dev.locus.core.ui.labelText
import dev.locus.core.ui.needsText
import dev.locus.core.ui.noteText
import dev.locus.core.ui.pasteText
import dev.locus.core.ui.scopesText
import dev.locus.core.ui.sentAsText
import dev.locus.core.designsystem.CheckRow

/** Templates grouped for the picker, in [McpTemplate.Category] order. */
internal fun templateGroups(templates: List<McpTemplate> = McpTemplates.all): List<Pair<McpTemplate.Category, List<McpTemplate>>> =
    McpTemplate.Category.entries.mapNotNull { c -> templates.filter { it.category == c }.takeIf { it.isNotEmpty() }?.let { c to it } }

/** Step one of Add an MCP server: a known server, or a custom one. */
@Composable
internal fun McpTemplatePicker(onPick: (McpTemplate) -> Unit, onCustom: () -> Unit, onDismiss: () -> Unit) {
    LocusSheet(
        title = stringResource(R.string.library_connectors_add_mcp),
        subtitle = stringResource(R.string.library_mcp_picker_subtitle),
        onDismiss = onDismiss,
    ) {
        JoinedList {
            piece { PickerRow(stringResource(R.string.library_mcp_picker_custom_title), stringResource(R.string.library_mcp_picker_custom_subtitle), needs = null, leading = { ConnectorIcon("custom") }, onClick = onCustom) }
        }
        val res = LocalResources.current
        templateGroups().forEach { (category, templates) ->
            Column {
                SectionLabel(category.labelText(res), large = true)
                JoinedList {
                    templates.forEach { t -> piece { PickerRow(t.displayName(res), t.descriptionText(res), t.authSummaryText(res), leading = { ConnectorIcon(t.id) }) { onPick(t) } } }
                }
            }
        }
    }
}

/** A picker's row: what the service is, then what it needs on its own line, so the requirement is never the part an ellipsis cuts. */
@Composable
internal fun PickerRow(title: String, description: String, needs: String?, leading: @Composable () -> Unit, onClick: () -> Unit) = ListRow(
    title, subtitle = description, onClick = onClick, leading = leading, titleMaxLines = 2, subtitleMaxLines = Int.MAX_VALUE, strong = true,
    meta = needs?.let { { SupportingText(it) } },
)

/** What the user fills in for a template: the URL (with options), a key, or a local server's variables. */
internal class TemplateForm(
    val template: McpTemplate,
    /** The key's text, held by the caller: in memory only, never in saved state (#595). */
    private val keyState: MutableState<String> = mutableStateOf(""),
    /** Each variable's text by name, held the same way. */
    private val envStates: Map<String, MutableState<String>> = template.local?.env.orEmpty().associateWith { mutableStateOf("") },
) {
    var url by mutableStateOf(template.url)
    var key by keyState
    var env: Map<String, String>
        get() = envStates.mapValues { it.value.value }
        set(value) = value.forEach { (name, v) -> envStates[name]?.value = v }

    /**
     * The user tapped "Use the key saved for …": Locus copies the built-in's key inside the vault. Only
     * this flag is held here, never the key.
     */
    var useSavedKey by mutableStateOf(false)

    /** A saved key only goes to the template's own host; an edited host needs a pasted key. */
    val savedKeyBlocked: Boolean get() = useSavedKey && !SavedKeys.sameHost(template, url)

    val isValid: Boolean
        get() = when {
            template.local != null -> env.values.all { it.isNotBlank() }
            !url.startsWith("https://") || url.length <= "https://".length || url.any { it.isWhitespace() } -> false
            useSavedKey -> !savedKeyBlocked
            template.key?.optional != false || template.signIn -> true
            else -> key.isNotBlank()
        }

    fun envPairs(): List<Pair<String, String>> = env.entries.map { it.key to it.value }

    companion object {
        /** Keeps the URL and the saved-key choice across rotation; the key and variables come back from [key] and [env]. */
        fun saver(template: McpTemplate, key: MutableState<String>, env: Map<String, MutableState<String>>) =
            androidx.compose.runtime.saveable.listSaver<TemplateForm, String>(
                save = { f -> listOf(f.url, f.useSavedKey.toString()) },
                restore = { s -> TemplateForm(template, key, env).apply { url = s[0]; useSavedKey = s[1].toBoolean() } },
            )
    }
}

/** Step two: what this server is, how it signs in, and the key if it needs one. */
@Composable
internal fun McpTemplateSheet(
    template: McpTemplate,
    linuxInstalled: Boolean,
    onAdd: (TemplateForm) -> Unit,
    onDismiss: () -> Unit,
    /** The built-in integration whose saved key this server can take ([SavedKeys.source]), when one is saved. */
    savedKeyFrom: Integration? = null,
    /** How the add is going: the sheet stays open until it's [ServiceSetup.added]. */
    setup: ServiceSetup = ServiceSetup(),
) {
    val close by rememberUpdatedState(onDismiss)
    LaunchedEffect(setup.added) { if (setup.added) close() }
    // The key and the variables stay in memory only (#595); the saved state keeps the URL and the saved-key choice.
    val keyState = rememberTypedSecret("mcp-template-key:${template.id}")
    val envStates = template.local?.env.orEmpty().associateWith { name -> rememberTypedSecret("mcp-template-env:${template.id}:$name") }
    val form = rememberSaveable(template.id, saver = TemplateForm.saver(template, keyState, envStates)) { TemplateForm(template, keyState, envStates) }
    if (savedKeyFrom == null && form.useSavedKey) form.useSavedKey = false
    val uriHandler = LocalUriHandler.current
    val res = LocalResources.current
    val action = when {
        setup.adding -> stringResource(R.string.library_service_adding)
        template.local != null -> stringResource(R.string.library_action_add)
        form.useSavedKey -> stringResource(R.string.library_action_add)
        template.signIn && form.key.isBlank() -> stringResource(R.string.library_connectors_sign_in)
        else -> stringResource(R.string.library_action_add)
    }
    LocusSheet(
        title = template.displayName(res),
        subtitle = template.descriptionText(res),
        onDismiss = onDismiss,
        action = action,
        actionEnabled = form.isValid && !setup.adding,
        problem = setup.error?.asString(),
        onAction = { onAdd(form) },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ConnectorIcon(template.id)
            Column(Modifier.weight(1f).padding(start = Spacing.md)) {
                Text(template.bylineText(res), style = LocusType.rowSupporting)
                SupportingText(template.authSummaryText(res))
            }
        }
        template.noteText(res)?.let { SupportingText(it) }
        val local = template.local
        if (local != null) {
            LocalTemplateFields(local, form, linuxInstalled)
        } else {
            OutlinedTextField(form.url, { form.url = it.trim() }, label = { Text(stringResource(R.string.library_connectors_custom_url)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (template.signIn) {
                Text(
                    template.key?.let { stringResource(R.string.library_mcp_sheet_sign_in_or_paste, template.vendor, it.pasteText(res)) }
                        ?: stringResource(R.string.library_mcp_sheet_sign_in, template.vendor),
                    style = LocusType.supporting,
                )
            }
            val savedFrom = savedKeyFrom?.takeIf { template.key != null }
            if (savedFrom != null) SavedKeyChoice(savedFrom, template, form)
            template.key?.takeUnless { form.useSavedKey }?.let { key ->
                PasswordField(
                    form.key, { form.key = it },
                    label = key.labelText(res).let { if (key.optional || template.signIn) stringResource(R.string.library_mcp_sheet_key_optional, it) else it },
                    supportingText = template.scopesText(res)?.let { stringResource(R.string.library_mcp_sheet_key_sent_as_needs, key.sentAsText(res), it) }
                        ?: stringResource(R.string.library_mcp_sheet_key_sent_as, key.sentAsText(res)),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            template.key?.let { key -> TextButton(onClick = { uriHandler.openUri(key.url) }) { Text(stringResource(R.string.library_mcp_sheet_get_token)) } }
            TextButton(onClick = { uriHandler.openUri(template.docsUrl) }) { Text(stringResource(R.string.library_mcp_sheet_docs)) }
        }
    }
}

/**
 * "Use the key saved for <Integration>": off until the user taps it, and then it says where the key
 * will also go. The key is copied inside the vault when the server is added; it never shows here.
 */
@Composable
private fun SavedKeyChoice(integration: Integration, template: McpTemplate, form: TemplateForm) {
    JoinedList {
        piece {
            CheckRow(
                title = stringResource(R.string.library_mcp_saved_key_title, integration.displayName(LocalResources.current)),
                checked = form.useSavedKey,
                onCheckedChange = { form.useSavedKey = it },
                subtitle = stringResource(R.string.library_mcp_saved_key_subtitle),
                subtitleMaxLines = 2,
            )
        }
    }
    if (form.useSavedKey) {
        if (form.savedKeyBlocked) {
            Notice(
                stringResource(R.string.library_mcp_saved_key_blocked, integration.displayName(LocalResources.current), template.host),
                Tone.Caution,
            ) { MainButton(stringResource(R.string.library_mcp_saved_key_address_back), { form.url = template.url }, Modifier.fillMaxWidth().padding(top = Spacing.sm)) }
        } else {
            Text(savedKeyNote(LocalResources.current, integration, template), style = LocusType.supporting)
        }
    }
}

/** The confirmation under "Use the key saved for …": where the key will also be sent. */
internal fun savedKeyNote(resources: Resources, integration: Integration, template: McpTemplate): String =
    resources.getString(R.string.library_mcp_saved_key_note, integration.displayName(resources), template.host, template.key?.sentAsText(resources).toString())

@Composable
private fun ColumnScope.LocalTemplateFields(local: McpTemplate.Local, form: TemplateForm, linuxInstalled: Boolean) {
    if (!linuxInstalled) {
        Notice(
            stringResource(R.string.library_localmcp_linux_missing_body, stringResource(dev.locus.core.linux.R.string.linux_install_path)),
            Tone.Neutral,
            title = stringResource(R.string.library_localmcp_linux_missing_title),
        )
    }
    Text(stringResource(R.string.library_mcp_local_runs_inside), style = LocusType.supporting)
    Text(local.command, style = LocusType.code)
    val res = LocalResources.current
    SupportingText(stringResource(R.string.library_mcp_local_needs, local.needsText(res)))
    local.env.forEach { name ->
        val value = form.env[name].orEmpty()
        val onValue = { v: String -> form.env = form.env + (name to v) }
        // A setting that isn't secret (an address, a user name) shows as typed; the rest are secrets.
        if (name in local.plain) {
            OutlinedTextField(
                value, onValue,
                label = { Text(local.fieldLabel(res, name)) },
                supportingText = { Text(stringResource(R.string.library_mcp_local_stored)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            PasswordField(value, onValue, label = local.fieldLabel(res, name), supportingText = stringResource(R.string.library_mcp_local_stored))
        }
    }
}

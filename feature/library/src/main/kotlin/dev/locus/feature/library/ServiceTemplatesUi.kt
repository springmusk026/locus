package dev.locus.feature.library

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.vector.ImageVector
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.model.withAsciiNumber
import dev.locus.core.data.connectors.errorText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.connectors.ConnectionCheck
import dev.locus.core.data.connectors.ConnectorTemplate
import dev.locus.core.data.connectors.ConnectorTemplates
import dev.locus.core.data.connectors.warningText
import dev.locus.core.data.mcp.HomeAssistantSafety
import dev.locus.core.data.mcp.McpTemplate
import dev.locus.core.data.mcp.McpTemplates
import dev.locus.core.designsystem.ConnectorIcon
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocalNetworkGate
import dev.locus.core.designsystem.LocalNetworkNote
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.rememberTypedSecret
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.color
import dev.locus.core.model.ServiceAddress
import dev.locus.core.ui.asString
import dev.locus.core.ui.authSummaryText
import dev.locus.core.ui.bylineText
import dev.locus.core.ui.descriptionText
import dev.locus.core.ui.fullWarningText
import dev.locus.core.ui.hostHintText
import dev.locus.core.ui.labelText
import dev.locus.core.ui.noteText
import dev.locus.core.ui.scopesText
import dev.locus.core.ui.sentAsText
import dev.locus.core.ui.sentenceLabel
import dev.locus.core.ui.usernameLabelText
import dev.locus.core.ui.whereText

/** The MCP templates the service picker also offers: the personal ones, set up like a service. */
internal val personalMcpTemplates: List<McpTemplate> get() = McpTemplates.all.filter { it.category == McpTemplate.Category.HOME }

/** Step one of Add a connector: a self-hosted or personal service from the catalogue, or on to the MCP servers. */
@Composable
internal fun ServicePicker(onPickService: (ConnectorTemplate) -> Unit, onPickMcp: (McpTemplate) -> Unit, onMcpServers: () -> Unit, onDismiss: () -> Unit) {
    LocusSheet(
        title = stringResource(R.string.library_connectors_add),
        subtitle = stringResource(R.string.library_service_picker_subtitle),
        onDismiss = onDismiss,
    ) {
        val res = LocalResources.current
        JoinedList {
            piece {
                ListRow(
                    stringResource(R.string.library_connectors_mcp_door), subtitle = stringResource(R.string.library_connectors_mcp_door_body), subtitleMaxLines = Int.MAX_VALUE,
                    onClick = onMcpServers, leading = { KindIcon(LibraryKind.CONNECTORS, contentDescription = null) }, trailing = { RowChevron() }, strong = true,
                )
            }
        }
        Column {
            SectionLabel(stringResource(R.string.library_service_picker_home), large = true)
            JoinedList {
                personalMcpTemplates.forEach { t ->
                    piece { PickerRow(t.name, t.descriptionText(res), t.authSummaryText(res), leading = { ConnectorIcon(t.id, name = t.name) }) { onPickMcp(t) } }
                }
            }
        }
        Column {
            SectionLabel(stringResource(R.string.library_service_picker_self_hosted), large = true)
            JoinedList {
                ConnectorTemplates.all.forEach { t ->
                    piece { PickerRow(t.name, t.descriptionText(res), stringResource(R.string.library_service_picker_needs, t.auth.sentenceLabel(res)), leading = { ConnectorIcon(t.id, name = t.name) }) { onPickService(t) } }
                }
            }
        }
    }
}

/** What the user types for a service: its address, a user name when it needs one, and the key. */
internal class ServiceForm(
    initialAddress: String = "",
    /** The key's text, held by the caller: in memory only, never in saved state (#595). */
    keyState: MutableState<String> = mutableStateOf(""),
) {
    var address by mutableStateOf(initialAddress)
    var username by mutableStateOf("")
    var key by keyState

    val checked: ServiceAddress.Checked get() = ServiceAddress.check(address)

    fun ready(template: ConnectorTemplate): Boolean =
        checked.ok && key.isNotBlank() && (!template.auth.needsUsername || username.isNotBlank())

    companion object {
        /** Keeps the address and user name across rotation; the key comes back from [key]. */
        fun saver(key: MutableState<String>) = androidx.compose.runtime.saveable.listSaver<ServiceForm, String>(
            save = { listOf(it.address, it.username) },
            restore = { s -> ServiceForm(s[0], key).apply { username = s[1] } },
        )

        /**
         * A template's form, starting from [initialForm] (renders) or [initialAddress]: the address and user name in
         * saved state, the key in memory only (#595).
         */
        @Composable
        fun rememberForm(templateId: String, initialForm: ServiceForm?, initialAddress: String = ""): ServiceForm {
            val keyState = rememberTypedSecret("service-key:$templateId", initialForm?.key.orEmpty())
            return rememberSaveable(templateId, saver = saver(keyState)) {
                ServiceForm(initialForm?.address ?: initialAddress, keyState).apply { username = initialForm?.username.orEmpty() }
            }
        }
    }
}

/** Step two for an HTTP service: its address and key, Test connection, and what it can do. */
@Composable
internal fun ServiceTemplateSheet(
    template: ConnectorTemplate,
    setup: ServiceSetup,
    localNetwork: LocalNetworkGate,
    onTest: (address: String, username: String, key: String) -> Unit,
    onAdd: (address: String, username: String, key: String) -> Unit,
    onEdited: () -> Unit,
    onDismiss: () -> Unit,
    initialAddress: String = "",
    /** What the fields start with (renders); null starts from [initialAddress]. */
    initialForm: ServiceForm? = null,
) {
    val form = ServiceForm.rememberForm(template.id, initialForm, initialAddress)
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(setup.added) { if (setup.added) onDismiss() }
    val busy = setup.testing || setup.adding
    val res = LocalResources.current
    LocusSheet(
        title = template.name,
        subtitle = template.descriptionText(res),
        onDismiss = onDismiss,
        action = stringResource(if (setup.adding) R.string.library_service_adding else R.string.library_action_add),
        actionEnabled = form.ready(template) && !busy,
        onAction = {
            // Read now: the typed key is gone once the sheet closes, which can be before the permission answer.
            val (address, username, key) = Triple(form.address, form.username, form.key)
            form.checked.url?.let { url -> localNetwork.run(url) { onAdd(address, username, key) } }
        },
    ) {
        AddressField(form, template.hostHintText(res), localNetwork) { form.address = it; onEdited() }
        val auth = template.auth
        if (auth.needsUsername) {
            OutlinedTextField(
                form.username, { form.username = it.trim(); onEdited() },
                label = { Text(auth.usernameLabelText(res) ?: stringResource(R.string.library_service_user_name)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, autoCorrectEnabled = false, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        PasswordField(
            form.key, { form.key = it; onEdited() },
            label = auth.labelText(res),
            supportingText = stringResource(R.string.library_service_key_hint, template.whereText(res), auth.sentAsText(res)),
        )
        template.noteText(res)?.let { SupportingText(it) }
        TestButton(enabled = form.ready(template) && !busy, testing = setup.testing) {
            val (address, username, key) = Triple(form.address, form.username, form.key)
            form.checked.url?.let { url -> localNetwork.run(url) { onTest(address, username, key) } }
        }
        ConnectionResult(setup)
        OperationsSummary(template)
        TextButton(onClick = { uriHandler.openUri(template.docsUrl) }) { Text(stringResource(R.string.library_service_api_docs)) }
    }
}

/** The address field with its check: an error, the LAN warning, or Android's local network note. */
@Composable
private fun ColumnScope.AddressField(form: ServiceForm, hint: String, localNetwork: LocalNetworkGate, onChange: (String) -> Unit) {
    val checked = form.checked
    val showError = form.address.isNotBlank() && checked.error != null
    OutlinedTextField(
        form.address, { onChange(it.trim()) },
        label = { Text(stringResource(R.string.library_service_address_label)) },
        placeholder = { Text(hint) },
        singleLine = true,
        isError = showError,
        supportingText = { Text(if (showError) checked.errorText?.asString().orEmpty() else stringResource(R.string.library_service_address_hint)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
    checked.warningText?.let { Notice(it.asString(), Tone.Caution, title = stringResource(R.string.library_service_not_encrypted)) }
    checked.url?.let { LocalNetworkNote(it, localNetwork) }
}

@Composable
private fun TestButton(enabled: Boolean, testing: Boolean, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(enabled = enabled, onClick = onClick) {
            if (testing) {
                InlineSpinner(size = IconSize.small)
                Spacer(Modifier.size(Spacing.sm))
            }
            Text(stringResource(R.string.library_service_test))
        }
    }
}

/** The outcome of Test connection or Add, as the email sheet shows its checks. */
@Composable
internal fun ConnectionResult(setup: ServiceSetup) {
    setup.error?.let { Notice(it.asString(), Tone.Critical, title = stringResource(R.string.library_service_add_failed)) }
    when (val result = setup.result) {
        null -> if (setup.testing) SupportingText(stringResource(R.string.library_service_trying))
        is ConnectionCheck.Passed -> Notice(result.detail.asString(), Tone.Live, title = stringResource(R.string.library_service_result_works))
        is ConnectionCheck.Failed -> Notice(
            result.message.asString().ifBlank { stringResource(R.string.library_service_test_failed_body) }, Tone.Critical, title = stringResource(R.string.library_service_result_failed),
        )
    }
}

/** What the connector can do, and which calls ask first. */
@Composable
private fun OperationsSummary(template: ConnectorTemplate) {
    val reads = template.operations.filter { it.sideEffect == "read" }.map { it.name.replace('_', ' ') }
    val writes = template.operations.filter { it.sideEffect == "write" || it.sideEffect == "destructive" }.map { it.name.replace('_', ' ') }
    val outward = template.outward.map { it.replace('_', ' ') }
    SectionLabel(stringResource(R.string.library_service_can_do), large = true)
    JoinedList {
        piece { AbilityRow(stringResource(R.string.library_service_reads), stringResource(R.string.library_service_reads_body, reads.joinToString(", ")), LocusIcons.Eye) }
        if (writes.isNotEmpty()) piece { AbilityRow(stringResource(R.string.library_service_changes), stringResource(R.string.library_service_changes_body, writes.joinToString(", ")), LocusIcons.Edit) }
        if (outward.isNotEmpty()) piece { AbilityRow(stringResource(R.string.library_service_publishes), stringResource(R.string.library_service_publishes_body, outward.joinToString(", ")), LocusIcons.Share) }
    }
}

@Composable
private fun AbilityRow(title: String, body: String, icon: ImageVector) = ListRow(title, subtitle = body, subtitleMaxLines = Int.MAX_VALUE, leading = { Icon(icon, contentDescription = null) }, strong = true)

/** The Home Assistant setup: address, token, the Assist-only or full endpoint, and what always asks. */
@Composable
internal fun HomeAssistantSheet(
    template: McpTemplate,
    setup: ServiceSetup,
    localNetwork: LocalNetworkGate,
    onTest: (address: String, token: String) -> Unit,
    onAdd: (address: String, full: Boolean, token: String, rules: Connector.HomeAssistantRules) -> Unit,
    onEdited: () -> Unit,
    onDismiss: () -> Unit,
    /** What the fields start with (renders); null starts empty. */
    initialForm: ServiceForm? = null,
) {
    val hosted = template.selfHosted ?: return
    val form = ServiceForm.rememberForm(template.id, initialForm)
    var full by rememberSaveable { mutableStateOf(false) }
    val rules = rememberSaveable(saver = RulesForm.Saver) { RulesForm(Connector.HomeAssistantRules()) }
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(setup.added) { if (setup.added) onDismiss() }
    val busy = setup.testing || setup.adding
    val ready = form.checked.ok && form.key.isNotBlank() && rules.parsed != null && !busy
    val res = LocalResources.current
    LocusSheet(
        title = template.name,
        subtitle = template.descriptionText(res),
        onDismiss = onDismiss,
        action = stringResource(if (setup.adding) R.string.library_service_adding else R.string.library_action_add),
        actionEnabled = ready,
        onAction = {
            val parsed = rules.parsed ?: return@LocusSheet
            // Read now: the typed token is gone once the sheet closes, which can be before the permission answer.
            val (address, key, wantsFull) = Triple(form.address, form.key, full)
            form.checked.url?.let { url -> localNetwork.run(url) { onAdd(address, wantsFull, key, parsed) } }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ConnectorIcon(template.id, name = template.name)
            androidx.compose.foundation.layout.Column(Modifier.weight(1f).padding(start = Spacing.md)) {
                Text(template.bylineText(res), style = LocusType.rowSupporting)
                SupportingText(template.authSummaryText(res))
            }
        }
        template.noteText(res)?.let { SupportingText(it) }
        AddressField(form, hosted.hostHint, localNetwork) { form.address = it; onEdited() }
        PasswordField(
            form.key, { form.key = it; onEdited() },
            label = template.key?.labelText(res) ?: stringResource(R.string.library_service_token_label),
            supportingText = stringResource(R.string.library_service_bearer_hint, template.scopesText(res)?.replaceFirstChar { it.uppercase() }.orEmpty()),
        )
        TestButton(enabled = form.checked.ok && form.key.isNotBlank() && !busy, testing = setup.testing) {
            val (address, key) = form.address to form.key
            form.checked.url?.let { url -> localNetwork.run(url) { onTest(address, key) } }
        }
        ConnectionResult(setup)
        JoinedList {
            piece {
                SwitchRow(
                    title = stringResource(R.string.library_service_full_access),
                    subtitle = stringResource(R.string.library_service_full_access_off, hosted.path).takeIf { !full },
                    checked = full,
                    onCheckedChange = { full = it },
                )
            }
        }
        if (full) Notice(template.fullWarningText(res).orEmpty(), Tone.Caution, title = stringResource(R.string.library_service_full_access_banner))
        HomeRulesFields(rules)
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            template.key?.let { key -> TextButton(onClick = { uriHandler.openUri(key.url) }) { Text(stringResource(R.string.library_service_about_tokens)) } }
            TextButton(onClick = { uriHandler.openUri(template.docsUrl) }) { Text(stringResource(R.string.library_mcp_sheet_docs)) }
        }
    }
}

/** The always-confirm rules as typed: extra entries (one per line or comma) and the setpoint range. */
internal class RulesForm(initial: Connector.HomeAssistantRules) {
    var extra by mutableStateOf(initial.alwaysConfirm.joinToString(", "))
    var min by mutableStateOf(number(initial.climateMin))
    var max by mutableStateOf(number(initial.climateMax))

    private fun rulesOrProblem(): Pair<Connector.HomeAssistantRules?, UiText?> {
        val lo = decimal(min)
        val hi = decimal(max)
        if (lo == null || hi == null) return null to UiText.Res(R.string.library_rules_range_not_numbers)
        val entries = extra.split(',', '،', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val rules = Connector.HomeAssistantRules(entries, lo, hi)
        val problem = runCatching { rules.validate() }.exceptionOrNull()?.let { e -> e.message?.let(UiText::Plain) ?: UiText.Res(R.string.library_rules_check_fields) }
        return (if (problem == null) rules else null) to problem
    }

    /** The rules, or null while a field can't be read or the range is backwards. */
    val parsed: Connector.HomeAssistantRules? get() = rulesOrProblem().first

    /** Why [parsed] is null, for the user. */
    val problem: UiText? get() = rulesOrProblem().second

    companion object {
        private fun number(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()

        private fun decimal(s: String) = s.trim().withAsciiNumber().replace(',', '.').toDoubleOrNull()

        val Saver = androidx.compose.runtime.saveable.listSaver<RulesForm, String>(
            save = { listOf(it.extra, it.min, it.max) },
            restore = { s -> RulesForm(Connector.HomeAssistantRules()).apply { extra = s[0]; min = s[1]; max = s[2] } },
        )
    }
}

/** What always needs a tap: the built-in list (fixed), the user's additions and the setpoint range. */
@Composable
internal fun HomeRulesFields(rules: RulesForm) {
    SectionLabel(stringResource(R.string.library_rules_title), large = true)
    val shown = rules.parsed ?: Connector.HomeAssistantRules()
    JoinedList {
        piece { AbilityRow(stringResource(R.string.library_rules_physical_security), stringResource(R.string.library_rules_physical_security_body, HomeAssistantSafety.builtInSummary(shown)), LocusIcons.Lock) }
    }
    val large = LocalDensity.current.fontScale >= 1.5f
    val minField = @Composable { m: Modifier ->
        OutlinedTextField(
            rules.min, { rules.min = it }, label = { Text(stringResource(R.string.library_rules_lowest)) }, singleLine = true, modifier = m,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next),
        )
    }
    val maxField = @Composable { m: Modifier ->
        OutlinedTextField(
            rules.max, { rules.max = it }, label = { Text(stringResource(R.string.library_rules_highest)) }, singleLine = true, modifier = m,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next),
        )
    }
    if (large) {
        minField(Modifier.fillMaxWidth())
        maxField(Modifier.fillMaxWidth())
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            minField(Modifier.weight(1f))
            maxField(Modifier.weight(1f))
        }
    }
    OutlinedTextField(
        rules.extra, { rules.extra = it },
        label = { Text(stringResource(R.string.library_rules_extra_label)) },
        placeholder = { Text(stringResource(R.string.library_rules_extra_placeholder)) },
        supportingText = { Text(stringResource(R.string.library_rules_extra_hint)) },
        modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
    )
    rules.problem?.let { Text(it.asString(), style = LocusType.supporting, color = Locus.colors.onCriticalContainer) }
}

/** Library's editor for an added Home Assistant server's always-confirm rules. */
@Composable
internal fun HomeRulesSheet(connector: Connector, onSave: (Connector.HomeAssistantRules) -> Unit, onDismiss: () -> Unit) {
    val rules = rememberSaveable(connector.id, saver = RulesForm.Saver) { RulesForm(connector.homeAssistant ?: Connector.HomeAssistantRules()) }
    LocusSheet(
        title = stringResource(R.string.library_connectors_what_always_asks),
        subtitle = stringResource(R.string.library_rules_sheet_subtitle, connector.name),
        onDismiss = onDismiss,
        action = stringResource(R.string.library_action_save),
        actionEnabled = rules.parsed != null,
        onAction = { rules.parsed?.let(onSave) },
    ) {
        HomeRulesFields(rules)
    }
}

/** The address a template connector was made for: its base URL without the template's API path. */
internal fun ConnectorTemplate.addressOf(baseUrl: String): String = baseUrl.removeSuffix(this.baseUrl.removePrefix(ServiceAddress.HOST))

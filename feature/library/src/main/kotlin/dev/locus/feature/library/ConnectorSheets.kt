package dev.locus.feature.library

import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.ChoiceRow
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.mcp.McpTemplates
import dev.locus.core.data.mcp.SavedKeys
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.data.repository.Library
import dev.locus.core.data.repository.text
import dev.locus.core.designsystem.LocalNetworkNote
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.ui.CleartextNote
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.ui.asString
import dev.locus.core.ui.displayName

// Library → Connectors: the sheets the tab's buttons open, in the order ConnectorsTab (LibraryScreen.kt)
// composes them.

/** Add a connector's picker, and the MCP servers' catalogue behind its first row. */
@Composable
internal fun AddPickerSheets(addingMcp: String?, onAddingMcp: (String?) -> Unit, actions: ConnectorActions) {
    SheetWhen(addingMcp == McpStep.PICK) {
        McpTemplatePicker(
            onPick = { onAddingMcp(McpStep.template(it.id)) },
            onCustom = { onAddingMcp(McpStep.CUSTOM) },
            onDismiss = { onAddingMcp(null) },
        )
    }
    SheetWhen(addingMcp == McpStep.SERVICES) {
        ServicePicker(
            onPickService = { actions.resetServiceSetup(); onAddingMcp(McpStep.service(it.id)) },
            onPickMcp = { actions.resetServiceSetup(); onAddingMcp(McpStep.template(it.id)) },
            onMcpServers = { onAddingMcp(McpStep.PICK) },
            onDismiss = { onAddingMcp(null) },
        )
    }
}

/** What the add sheets share: the add's progress and the local-network question. */
internal class ServiceSetupHost(val setup: ServiceSetup, val localNetwork: dev.locus.core.designsystem.LocalNetworkGate)

/** A service template's setup sheet, or Home Assistant's (a self-hosted MCP template). */
@Composable
internal fun ServiceSetupSheets(addingMcp: String?, host: ServiceSetupHost, onAddingMcp: (String?) -> Unit, actions: ConnectorActions) {
    val setup = host.setup
    val service = McpStep.serviceId(addingMcp)?.let { (id, address) -> dev.locus.core.data.connectors.ConnectorTemplates.byId(id)?.let { it to address } }
    SheetFor(service?.let { it to setup }) { (service, setup) ->
        val (template, address) = service
        ServiceTemplateSheet(
            template,
            setup = setup,
            localNetwork = host.localNetwork,
            initialAddress = address,
            onTest = { a, u, k -> actions.testService(template, a, u, k) },
            onAdd = { a, u, k -> actions.addService(template, a, u, k) },
            onEdited = { if (setup.result != null || setup.error != null) actions.resetServiceSetup() },
            onDismiss = { actions.resetServiceSetup(); onAddingMcp(null) },
        )
    }
    SheetFor(McpStep.templateId(addingMcp)?.let(McpTemplates::byId)?.takeIf { it.selfHosted != null }?.let { it to setup }) { (template, setup) ->
        HomeAssistantSheet(
            template,
            setup = setup,
            localNetwork = host.localNetwork,
            onTest = { a, t -> actions.testHomeAssistant(a, t) },
            onAdd = { a, full, t, rules -> actions.addHomeAssistant(a, full, t, rules) },
            onEdited = { if (setup.result != null || setup.error != null) actions.resetServiceSetup() },
            onDismiss = { actions.resetServiceSetup(); onAddingMcp(null) },
        )
    }
}

/** What always asks for the Home Assistant server being edited; closes itself once the server is gone. */
@Composable
internal fun HomeRulesHost(library: Library, ui: ConnectorsTabState, actions: ConnectorActions) {
    val server = library.connectors.firstOrNull { !it.draft && it.connector.id == ui.editingRules }?.connector
    if (ui.editingRules != null && server == null) LaunchedEffect(ui.editingRules) { ui.editingRules = null }
    SheetFor(server) { c ->
        HomeRulesSheet(c, onSave = { actions.setHomeAssistantRules(c.id, it); ui.editingRules = null }, onDismiss = { ui.editingRules = null })
    }
}

/** An MCP template's sheet (not a self-hosted one): its address, key or sign-in, and variables. */
@Composable
internal fun McpTemplateHost(
    addingMcp: String?,
    library: Library,
    host: ServiceSetupHost,
    onAddingMcp: (String?) -> Unit,
    actions: ConnectorActions,
) {
    SheetFor(McpStep.templateId(addingMcp)?.let(McpTemplates::byId)?.takeIf { it.selfHosted == null }?.let { it to host.setup }) { (template, setup) ->
        McpTemplateSheet(
            template,
            setup = setup,
            linuxInstalled = library.linuxInstalled,
            // Only the name of a built-in whose saved key fits this server; the key itself stays in the vault.
            savedKeyFrom = SavedKeys.source(template)?.takeIf { it.id in library.savedIntegrationKeys },
            onAdd = { form ->
                val (url, key, env) = Triple(form.url, form.key, form.envPairs())
                val saved = form.useSavedKey
                // Adding connects right away (to sign in), so a local-network address asks first.
                if (template.local != null) actions.addMcpTemplate(template, url, key, env, false)
                else host.localNetwork.run(url) { actions.addMcpTemplate(template, url, key.takeUnless { saved }, env, saved) }
            },
            onDismiss = { actions.resetServiceSetup(); onAddingMcp(null) },
            onOpenLinux = actions.openLinux,
        )
    }
}

/** The custom server form's values; [ConnectorsTab] saves each, so they survive rotation. */
@androidx.compose.runtime.Stable
internal class CustomMcpForm(
    localState: androidx.compose.runtime.MutableIntState,
    nameState: androidx.compose.runtime.MutableState<String>,
    urlState: androidx.compose.runtime.MutableState<String>,
    tokenState: androidx.compose.runtime.MutableState<String>,
    sentState: androidx.compose.runtime.MutableIntState,
    keyNameState: androidx.compose.runtime.MutableState<String>,
    /** The Local (Linux) server's command, arguments and variables. */
    val local: LocalMcpForm,
) {
    /** 0: Remote (HTTP), 1: Local (Linux). */
    var mode by localState
    var name by nameState
    var url by urlState
    var token by tokenState

    /** How the key is sent: [BEARER], [HEADER] or [ADDRESS]. */
    var sent by sentState

    /** The header's or address parameter's name. */
    var keyName by keyNameState

    /** [sent] and [keyName] as a connector says them. */
    val sentAs: Connector.Auth get() = when (sent) {
        HEADER -> Connector.Auth("header", name = keyName)
        ADDRESS -> Connector.Auth("query", name = keyName)
        else -> Connector.Auth("bearer")
    }

    val touched: Boolean get() = name.isNotBlank() || (url.isNotBlank() && url != "https://") || token.isNotBlank() || keyName.isNotBlank() || local.touched

    /** Whether Add can go on. Only a bearer token can be left out (the server may ask for a sign-in instead). */
    val isValid: Boolean get() = name.isNotBlank() && if (mode == 0) hasAddress && hasKey else local.isValid

    private val hasAddress: Boolean get() = (url.startsWith("https://") || url.startsWith("http://")) && url.length > SHORTEST_URL
    private val hasKey: Boolean get() = sent == BEARER || (token.isNotBlank() && Connector.keyNameProblem(sentAs) == null)

    companion object {
        const val BEARER = 0
        const val HEADER = 1
        const val ADDRESS = 2
        private const val SHORTEST_URL = 10
    }
}

/** Add an MCP server's Custom server: a remote one by address, or a local one by command. */
@Composable
internal fun CustomMcpSheet(
    custom: CustomMcpForm,
    linuxInstalled: Boolean,
    host: ServiceSetupHost,
    onAddingMcp: (String?) -> Unit,
    actions: ConnectorActions,
) {
    val form = custom.local
    val res = LocalResources.current
    val setup = host.setup
    val onClose = { actions.resetServiceSetup(); onAddingMcp(null) }
    LaunchedEffect(setup.added) { if (setup.added) onClose() }
    LocusSheet(
        title = stringResource(R.string.library_connectors_add_mcp),
        subtitle = stringResource(if (custom.mode == 0) R.string.library_connectors_custom_subtitle_remote else R.string.library_connectors_custom_subtitle_local),
        onDismiss = onClose,
        // A half-filled server isn't lost to a stray tap outside (#554).
        unsavedChanges = custom.touched,
        action = stringResource(if (setup.adding) R.string.library_service_adding else R.string.library_action_add),
        actionEnabled = custom.isValid && !setup.adding,
        problem = setup.error?.asString(),
        onAction = {
            if (custom.mode == 0) {
                val (n, u, t) = Triple(custom.name, custom.url, custom.token.ifBlank { null })
                // Adding connects right away (to ask whether the server needs a sign-in).
                val sentAs = custom.sentAs
                host.localNetwork.run(u) { actions.addMcpServer(n, u, t, sentAs) }
            } else {
                actions.addLocalMcpServer(custom.name, form.command, form.argList(), form.envPairs())
            }
        },
    ) {
        ChoiceRow(
            stringResource(R.string.library_connectors_custom_where), listOf(stringResource(R.string.library_connectors_custom_remote), stringResource(R.string.library_connectors_custom_local)),
            selected = custom.mode, onSelect = { custom.mode = it },
        )
        ProseField(custom.name, { custom.name = it }, label = stringResource(R.string.library_connectors_custom_name), singleLine = true)
        if (custom.mode == 0) {
            RemoteMcpFields(custom, host.localNetwork)
        } else {
            LocalMcpFields(form, linuxInstalled = linuxInstalled, onOpenLinux = actions.openLinux, onExample = { ex -> form.command = ex.command; if (custom.name.isBlank()) custom.name = ex.nameIn(res) })
        }
    }
}

/** A remote custom server's address (with the cleartext and local-network notes), how its key is sent, and the key. */
@Composable
private fun ColumnScope.RemoteMcpFields(custom: CustomMcpForm, localNetwork: dev.locus.core.designsystem.LocalNetworkGate) {
    OutlinedTextField(custom.url, { custom.url = it.trim() }, label = { Text(stringResource(R.string.library_connectors_custom_url)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    // Plain http:// is meant for servers on this phone or the home network; say so for anything else.
    CleartextNote(custom.url)
    LocalNetworkNote(custom.url, localNetwork)
    SupportingText(stringResource(R.string.library_connectors_custom_sent))
    ChoiceRow(
        stringResource(R.string.library_connectors_custom_sent),
        listOf(
            stringResource(R.string.library_connectors_custom_sent_bearer),
            stringResource(R.string.library_connectors_custom_sent_header),
            stringResource(R.string.library_connectors_custom_sent_address),
        ),
        selected = custom.sent,
        onSelect = { custom.sent = it },
    )
    if (custom.sent != CustomMcpForm.BEARER) KeyNameField(custom)
    if (custom.sent == CustomMcpForm.ADDRESS) {
        Text(
            stringResource(R.string.library_connectors_custom_address_warning),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = LocusType.supporting,
            color = Locus.colors.onCautionContainer,
        )
    }
    val bearer = custom.sent == CustomMcpForm.BEARER
    PasswordField(
        custom.token, { custom.token = it.trim() },
        label = stringResource(if (bearer) R.string.library_connectors_custom_token else R.string.library_connectors_custom_key),
        supportingText = if (bearer) stringResource(R.string.library_connectors_custom_token_hint) else null,
    )
}

/** The name of the header or address parameter the key goes in; once something is typed, why it can't be used. */
@Composable
private fun KeyNameField(custom: CustomMcpForm) {
    val header = custom.sent == CustomMcpForm.HEADER
    val problem = Connector.keyNameProblem(custom.sentAs)?.takeIf { custom.keyName.isNotEmpty() }?.text(custom.keyName)?.asString()
    val hint = stringResource(if (header) R.string.library_connectors_custom_header_hint else R.string.library_connectors_custom_parameter_hint)
    // design-exception: a header's or parameter's name, an identifier
    OutlinedTextField(
        custom.keyName, { custom.keyName = it.trim() },
        label = { Text(stringResource(if (header) R.string.library_connectors_custom_header else R.string.library_connectors_custom_parameter)) },
        supportingText = { Text(problem ?: hint) },
        isError = problem != null,
        singleLine = true,
        textStyle = LocusType.code,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Sets a connector's key or a local server's variable: [target] is the connector and the secret's name; [ConnectorsTab] saves [value]. */
@Composable
internal fun KeySheet(
    target: Pair<ConnectorEntry, String>,
    value: String,
    onValueChange: (String) -> Unit,
    ui: ConnectorsTabState,
    actions: ConnectorActions,
) {
    val (entry, secretName) = target
    LocusSheet(
        title = stringResource(R.string.library_connectors_key_title, entry.connector.displayName(LocalResources.current)),
        subtitle = if (entry.connector.local != null) stringResource(R.string.library_connectors_key_subtitle_local)
        else stringResource(R.string.library_connectors_key_subtitle_remote, entry.connector.host),
        onDismiss = { ui.secretFor = null },
        action = stringResource(R.string.library_action_save),
        actionEnabled = value.isNotBlank(),
        onAction = { actions.setSecret(entry.connector.id, secretName, value); ui.secretFor = null },
    ) {
        PasswordField(value, onValueChange, label = secretName)
    }
}

/** The tool changes of the connector under review; closes itself once nothing is left to review. */
@Composable
internal fun ToolReviewHost(
    library: Library,
    toolChanges: Map<String, List<dev.locus.core.data.mcp.PendingTool>>,
    ui: ConnectorsTabState,
    actions: ConnectorActions,
) {
    val reviewed = ui.reviewingTools?.let { id -> toolChanges[id].orEmpty().takeIf { it.isNotEmpty() }?.let { id to it } }
    // Approved (or the server changed back) while open: nothing left to review.
    if (ui.reviewingTools != null && reviewed == null) LaunchedEffect(ui.reviewingTools) { ui.reviewingTools = null }
    SheetFor(reviewed) { (id, pending) ->
        val name = library.connectors.firstOrNull { !it.draft && it.connector.id == id }?.connector?.displayName(LocalResources.current) ?: id
        // The list as it was opened stays on screen while it is read: Approve is for that one, and shows a newer one first.
        var shown by remember(id) { mutableStateOf(pending) }
        var changed by remember(id) { mutableStateOf(false) }
        val approve = {
            when (val newer = actions.approveTools(id, shown)) {
                null -> ui.reviewingTools = null
                else -> { shown = newer; changed = true }
            }
        }
        McpToolChangesSheet(name, shown, onApprove = approve, onDismiss = { ui.reviewingTools = null }, changed = changed)
    }
}

/** Confirms removing [entry], saying what goes with it. */
@Composable
internal fun RemoveConnectorSheet(entry: ConnectorEntry, ui: ConnectorsTabState, actions: ConnectorActions) {
    val c = entry.connector
    ConfirmRemove(
        title = stringResource(R.string.library_connectors_remove_title, c.displayName(LocalResources.current)),
        body = stringResource(
            when {
                c.local != null -> R.string.library_connectors_remove_body_local
                c.kind == "mcp" -> R.string.library_connectors_remove_body_mcp
                else -> R.string.library_connectors_remove_body_connector
            },
        ),
        action = stringResource(R.string.library_action_remove),
        onDismiss = { ui.removing = null },
        onConfirm = { actions.removeConnector(c.id); ui.removing = null },
    )
}

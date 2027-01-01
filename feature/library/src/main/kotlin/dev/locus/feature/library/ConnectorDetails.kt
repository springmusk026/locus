package dev.locus.feature.library

import androidx.compose.foundation.layout.padding
import dev.locus.core.designsystem.directedBy
import dev.locus.core.ui.descriptionText
import dev.locus.core.ui.displayName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.key
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.restore.LeftOutOfBackup
import dev.locus.core.data.connectors.ConnectorTemplates
import dev.locus.core.data.mcp.HomeAssistantSafety
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.data.repository.KeyState
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

// Library → Connectors: everything about one connector, in the sheet its row opens. A draft's review is the same sheet: all it
// can reach and do is there to read before Approve at the end.

/** The connector [ConnectorsTabState.open] names; closes itself once it's gone (rejected or removed). */
@Composable
internal fun ConnectorHost(view: ConnectorsView, ui: ConnectorsTabState, onAddingMcp: (String?) -> Unit, actions: ConnectorActions) {
    SheetFor(view.connectors.firstOrNull { it.listKey == ui.open }) { entry ->
        val c = entry.connector
        LocusSheet(c.displayName(LocalResources.current), onDismiss = { ui.open = null }, subtitle = connectorSubtitle(c)) {
            // What the server lists is about the connector in use, never about a draft that would update it.
            if (!entry.draft) {
                val pending = view.toolChanges[c.id].orEmpty()
                if (pending.isNotEmpty()) ToolChangesBanner(pending, onReview = { ui.reviewingTools = c.id })
                SkillChangesBanner(view.skills[c.id], onReview = { ui.reviewingSkill = it.uri })
                view.partLists[c.id]?.let { PartToolListBanner(it, onCheckAgain = { done -> actions.checkToolsAgain(c.id, done) }) }
            }
            c.descriptionText(LocalResources.current).takeIf { it.isNotBlank() }?.let { Text(it, style = LocusType.rowSupporting.directedBy(it)) }
            if (c.local != null) {
                LocalServerDetails(
                    entry,
                    onAddSecret = { name -> ui.secretFor = entry to name },
                    onStart = { actions.startLocalMcp(c.id) },
                    onStop = { actions.stopLocalMcp(c.id) },
                    onRemove = { ui.removing = entry },
                    onAddAgain = { ui.open = null; onAddingMcp(McpStep.CUSTOM) },
                )
            } else {
                RemoteDetails(entry, ui, onAddingMcp, actions)
            }
            if (c.kind == "mcp" && !entry.draft) ServerSkills(entry, actions.skills, onOpen = { ui.reviewingSkill = it.uri })
            // A command with a part left out of a backup can only be entered again.
            if (entry.draft) ReviewButtons(
                onReject = { actions.rejectConnector(c.id) }, onApprove = { actions.approveConnector(c) },
                approveEnabled = c.local?.let(LeftOutOfBackup::inCommand) != true,
            )
        }
    }
}

/** A connector or remote MCP server: the one address it talks to, its operations, its key and what can be done with it. */
@Composable
private fun ColumnScope.RemoteDetails(entry: ConnectorEntry, ui: ConnectorsTabState, onAddingMcp: (String?) -> Unit, actions: ConnectorActions) {
    val c = entry.connector
    SupportingText(stringResource(R.string.library_connectors_only_talks_to, c.host))
    if (c.operations.isNotEmpty()) JoinedList { c.operations.forEach { op -> piece { OperationRow(op) } } }
    connectorKeyNote(LocalResources.current, entry)?.let { Text(it, style = LocusType.supporting) }
    KeyActions(entry, ui, onAddingMcp, actions)
}

/** One operation: what it is for, the request it makes, and whether it asks first. */
@Composable
private fun OperationRow(op: Connector.Operation) = Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
    if (op.description.isNotBlank()) Text(op.description, style = LocusType.rowSupporting.directedBy(op.description))
    Text(stringResource(operationLabel(op.sideEffect), op.method.uppercase(), op.path, op.name), style = LocusType.code)
}

/** How an operation's line reads for its side effect. */
private fun operationLabel(sideEffect: String): Int = when (sideEffect) {
    "read" -> R.string.library_connectors_op_read
    "destructive" -> R.string.library_connectors_op_destructive
    "outward" -> R.string.library_connectors_op_outward
    else -> R.string.library_connectors_op_writes
}

/** Sign in, or the key; what always asks, for Home Assistant; and Remove once it's approved. */
@Composable
private fun KeyActions(entry: ConnectorEntry, ui: ConnectorsTabState, onAddingMcp: (String?) -> Unit, actions: ConnectorActions) = ActionRow(contentPadding = PaddingValues()) {
    val c = entry.connector
    if (c.auth.type == "oauth") {
        if (!entry.draft) TextButton(onClick = { actions.signIn(c.id, c.shownName) }) { Text(stringResource(if (entry.hasSecret) R.string.library_connectors_sign_in_again else R.string.library_connectors_sign_in)) }
    } else if (c.auth.type != "none") {
        if (entry.key == KeyState.Unconfirmed) TextButton(onClick = { actions.confirmKey(c) }) { Text(stringResource(R.string.library_connectors_use_for_host, c.host)) }
        val fromTemplate = ConnectorTemplates.byId(c.template)?.takeIf { c.kind == "http" && !entry.draft }
        TextButton(onClick = { if (fromTemplate != null) onAddingMcp(McpStep.service(fromTemplate.id, fromTemplate.addressOf(c.baseUrl))) else ui.secretFor = entry to c.auth.secret }) {
            Text(stringResource(if (entry.hasSecret || entry.key == KeyState.Unconfirmed) R.string.library_connectors_replace_key else R.string.library_connectors_add_key))
        }
    }
    if (!entry.draft) {
        if (HomeAssistantSafety.applies(c)) TextButton(onClick = { ui.editingRules = c.id }) { Text(stringResource(R.string.library_connectors_what_always_asks)) }
        TextButton(onClick = { ui.removing = entry }) { Text(stringResource(R.string.library_action_remove), color = Locus.colors.onCriticalContainer) }
    }
}

package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.tools.EditPreview
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.designsystem.AccentTile
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.accentFor
import dev.locus.core.designsystem.codeSpans
import dev.locus.core.ui.FileDiffRows
import dev.locus.core.ui.largeFont
import dev.locus.feature.chat.ChatDiffHighlighter
import dev.locus.feature.chat.R

/** The agent asks before a tool call: its own options as buttons (Allow once, Always allow, Reject…). */
@Composable
internal fun PermissionCard(permission: ExternalPermission, agentName: String, onAnswer: (Long, String?) -> Unit) {
    val call = permission.call
    LocusCard(
        Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        outline = Locus.colors.caution.copy(alpha = Emphasis.toneOutline),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val (accent, icon) = accentFor(call.kind.toolName())
            AccentTile(accent, icon, size = IconSize.tileSmall)
            Column(Modifier.weight(1f).padding(start = Spacing.md)) {
                Text(
                    if (permission.fromLocus) stringResource(R.string.external_permission_locus_title, agentName) else stringResource(R.string.external_permission_title, agentName),
                    style = LocusType.cardTitle,
                )
                // Whole, with its `code` as code: what's asked is read in full before it's allowed (the dock's cards scroll).
                SupportingText(codeSpans(call.title), style = LocusType.rowSupporting)
                if (permission.fromLocus) SupportingText(stringResource(R.string.external_permission_locus_body))
            }
        }
        // With notifications off, the agent's next request would wait unseen while Locus is in the background.
        dev.locus.core.ui.NotificationsOffLine(Modifier.padding(top = Spacing.xs))
        val diff = call.content.filterIsInstance<AcpToolContent.Diff>().firstOrNull()
        if (diff != null) FileDiffRows(remember(diff) { EditPreview.of(diff.path, diff.oldText, diff.newText) }, highlighter = ChatDiffHighlighter)
        call.content.filterIsInstance<AcpToolContent.Text>().firstOrNull()?.takeIf { it.text.isNotBlank() }?.let { OutputBlock(it.text) }
        call.input?.takeIf { diff == null && it.trim() != call.title.trim() }?.let { CommandBlock(it, Modifier.padding(top = Spacing.sm)) }
        PermissionButtons(permission, onAnswer)
    }
}

/** The agent's options; the first that allows once (else the first that allows) is the filled button. */
@Composable
private fun PermissionButtons(permission: ExternalPermission, onAnswer: (Long, String?) -> Unit) {
    val options = permission.options
    val primary = options.firstOrNull { it.kind == AcpOptionKind.ALLOW_ONCE } ?: options.firstOrNull { it.kind?.allows == true }
    val button = @Composable { o: AcpPermissionOption, modifier: Modifier ->
        val label = when (o.id) {
            ExternalAgentSession.ALLOW -> stringResource(R.string.external_permission_allow)
            ExternalAgentSession.REJECT -> stringResource(R.string.external_permission_deny)
            else -> o.name
        }
        if (o == primary) {
            Button(onClick = { onAnswer(permission.id, o.id) }, modifier = modifier) { Text(label) }
        } else {
            OutlinedButton(onClick = { onAnswer(permission.id, o.id) }, modifier = modifier) { Text(label) }
        }
    }
    if (options.size >= STACK_AT || largeFont()) {
        // As Locus's own approval card at a large font: full width, stacked, so no label wraps alone onto a line.
        Column(Modifier.fillMaxWidth().padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            stackOrder(options, primary).forEach { button(it, Modifier.fillMaxWidth()) }
        }
    } else {
        ActionRow(Modifier.padding(top = Spacing.sm), contentPadding = PaddingValues()) {
            // End-aligned, the primary last (nearest the thumb), as on Locus's approval card.
            stackOrder(options, primary).reversed().forEach { button(it, Modifier) }
        }
    }
}

/** The primary first, the other allows, then the rejects last. */
private fun stackOrder(options: List<AcpPermissionOption>, primary: AcpPermissionOption?): List<AcpPermissionOption> =
    options.sortedBy { o ->
        when {
            o == primary -> 0
            o.kind?.allows == false -> 2
            else -> 1
        }
    }

/** From this many options the buttons stack, full width. */
private const val STACK_AT = 3

package dev.locus.feature.chat.agents

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.agent.tools.EditPreview
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.designsystem.AccentTile
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.WorkingMark
import dev.locus.core.designsystem.accentFor
import dev.locus.core.ui.FileDiffRows
import dev.locus.core.ui.largeFont
import dev.locus.feature.chat.ChatDiffHighlighter
import dev.locus.feature.chat.R

/** The Locus tool whose colour and icon fit an ACP tool kind. */
private fun AcpToolKind.toolName(): String = when (this) {
    AcpToolKind.READ -> "read_file"
    AcpToolKind.EDIT -> "edit_file"
    AcpToolKind.DELETE -> "delete_file"
    AcpToolKind.MOVE -> "move_file"
    AcpToolKind.SEARCH -> "search_files"
    AcpToolKind.EXECUTE -> "run_command"
    AcpToolKind.FETCH -> "web_read"
    AcpToolKind.THINK, AcpToolKind.SWITCH_MODE, AcpToolKind.OTHER -> ""
}

/** A tool call of the agent's: what it is and how it went; tap for its output and diffs. */
@Composable
internal fun ToolCallCard(call: AcpToolCall) {
    var open by rememberSaveable(call.id) { mutableStateOf(false) }
    val hasDetails = call.content.isNotEmpty() || call.locations.isNotEmpty() || call.input != null
    LocusCard(Modifier.animateContentSize(), contentPadding = PaddingValues(horizontal = Spacing.md, vertical = Spacing.sm)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)
                .then(if (hasDetails) Modifier.clickable(role = Role.Button, onClickLabel = stringResource(if (open) R.string.external_tool_hide else R.string.external_tool_show)) { open = !open } else Modifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val (accent, icon) = accentFor(call.kind.toolName())
            AccentTile(accent, icon, size = IconSize.tileSmall)
            Column(Modifier.weight(1f).padding(horizontal = Spacing.md)) {
                Text(call.title.ifBlank { stringResource(R.string.external_tool_untitled) }, style = LocusType.rowSupporting, maxLines = 2, overflow = TextOverflow.Ellipsis)
                call.locations.firstOrNull()?.takeIf { it != call.title }?.let { SupportingText(it, maxLines = 1) }
            }
            ToolStatus(call.status)
            if (hasDetails) {
                Icon(
                    LocusIcons.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(start = Spacing.xs).size(IconSize.small).rotate(if (open) CHEVRON_UP else CHEVRON_DOWN),
                )
            }
        }
        if (open) ToolDetails(call)
    }
}

@Composable
private fun ToolStatus(status: AcpToolStatus) {
    when (status) {
        AcpToolStatus.PENDING, AcpToolStatus.IN_PROGRESS -> {
            val running = stringResource(R.string.external_tool_running)
            WorkingMark(Modifier.semantics { contentDescription = running }, compact = true)
        }
        AcpToolStatus.COMPLETED -> Icon(LocusIcons.Check, contentDescription = stringResource(R.string.external_tool_done), tint = Locus.colors.live, modifier = Modifier.size(IconSize.small))
        AcpToolStatus.FAILED -> Icon(LocusIcons.Error, contentDescription = stringResource(R.string.external_tool_failed), tint = Locus.colors.critical, modifier = Modifier.size(IconSize.small))
    }
}

@Composable
private fun ToolDetails(call: AcpToolCall) {
    Column(Modifier.fillMaxWidth().padding(bottom = Spacing.xs), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        if (call.locations.size > 1) SupportingText(call.locations.joinToString("\n"))
        call.input?.let { CommandBlock(it) }
        call.content.forEach { c ->
            when (c) {
                is AcpToolContent.Text -> if (c.text.isNotBlank()) OutputBlock(c.text)
                is AcpToolContent.Diff -> {
                    val diff = remember(c) { EditPreview.of(c.path, c.oldText, c.newText) }
                    SupportingText(c.path, maxLines = 1)
                    FileDiffRows(diff, highlighter = ChatDiffHighlighter)
                }
                is AcpToolContent.Terminal -> SupportingText(stringResource(R.string.external_tool_terminal))
            }
        }
    }
}

/** A tool's text output: scrolls in place past a few lines. */
@Composable
private fun OutputBlock(text: String) {
    CodeSurface(Modifier.fillMaxWidth()) {
        SelectionContainer {
            Text(
                text,
                Modifier.heightIn(max = Sizes.inlineScroll).verticalScroll(rememberScrollState()).padding(horizontal = Spacing.md, vertical = Spacing.sm),
                style = LocusType.code,
            )
        }
    }
}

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
                SupportingText(call.title, style = LocusType.rowSupporting, maxLines = 3)
                if (permission.fromLocus) SupportingText(stringResource(R.string.external_permission_locus_body))
            }
        }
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

/** The details chevron's turn: pointing up when open, down when closed. */
private const val CHEVRON_UP = -90f
private const val CHEVRON_DOWN = 90f

/** From this many options the buttons stack, full width. */
private const val STACK_AT = 3

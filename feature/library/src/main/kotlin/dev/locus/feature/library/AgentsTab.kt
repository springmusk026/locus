package dev.locus.feature.library

import dev.locus.core.designsystem.joinedItems
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.vector.ImageVector
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SheetFor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.tools.AgentProfile
import dev.locus.core.data.repository.Library
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SheetWhen
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone

/**
 * Library → Helpers: the helper (sub-agent) types the agent can start. Ones the agent drafts with agent_create wait here for
 * review, like skills; then the user's own, and the built-in ones for reference.
 */
@Composable
internal fun AgentsTab(library: Library, viewModel: LibraryViewModel, modifier: Modifier) {
    // "own:name", "draft:name" or "built-in:type".
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val (drafts, own) = library.agents.partition { it.draft }
    val waiting = drafts.map { agent ->
        draftWaiting(agent.name, agent.description, agent.changedOutside, LibraryKind.HELPERS.icon) { open = "draft:${agent.name}" }
    }
    KindPage(modifier) {
        waiting(waiting)
        item(key = "own-label") { SectionLabel(stringResource(R.string.library_helpers_own_label), large = true) }
        if (own.isEmpty()) item(key = "none") { NothingYet(stringResource(R.string.library_helpers_empty), stringResource(R.string.library_helpers_empty_body)) }
        joinedItems(own, key = { "own:${it.name}" }) { agent ->
            LibraryRow(agent.name, agent.description, onClick = { open = "own:${agent.name}" }, leading = { KindIcon(LibraryKind.HELPERS, stringResource(R.string.library_helpers_own_icon)) })
        }
        item(key = "built-in-label") { SectionLabel(stringResource(R.string.library_helpers_built_in_label), large = true) }
        joinedItems(AgentProfile.BUILT_IN, key = { "built-in:${it.type}" }) { profile ->
            LibraryRow(
                profile.label, profile.description, onClick = { open = "built-in:${profile.type}" },
                leading = { KindIcon(LibraryKind.HELPERS, stringResource(R.string.library_helpers_built_in_icon), helperIcon(profile.type)) }, lines = Int.MAX_VALUE,
            )
        }
        item(key = "intro") { SectionNote(stringResource(R.string.library_helpers_intro), Modifier.padding(top = Spacing.lg)) }
    }
    SheetFor(library.agents.firstOrNull { open == (if (it.draft) "draft:" else "own:") + it.name }) { agent ->
        HelperSheet(agent, viewModel, approvedActive = own.any { it.name == agent.name }, onDismiss = { open = null })
    }
    SheetFor(AgentProfile.BUILT_IN.firstOrNull { open == "built-in:${it.type}" }) { profile ->
        LocusSheet(profile.label, onDismiss = { open = null }, subtitle = profile.description) {
            ToolsLine(profile.tools)
            HelperRuns(
                stringResource(if (profile.model == AgentProfile.MODEL_HELPER) R.string.library_helpers_model_helper else R.string.library_helpers_model_chat),
                profile.effort?.label, profile.maxSteps, background = false,
            )
        }
    }
}

/** A skill or helper that isn't in use until it's reviewed; one changed outside Locus is the more pressing. */
@Composable
internal fun draftWaiting(name: String, description: String, changedOutside: Boolean, icon: ImageVector, onOpen: () -> Unit) = Waiting(
    key = name,
    title = name,
    label = stringResource(if (changedOutside) R.string.library_changed_outside_badge else R.string.library_badge_needs_review),
    body = description,
    icon = if (changedOutside) LocusIcons.Alert else icon,
    action = stringResource(R.string.library_action_review),
    onOpen = onOpen,
    tone = if (changedOutside) Tone.Critical else Tone.Caution,
)

/** Everything about one of the user's helpers, and for a draft its review: its tools and instructions, then the answer. */
@Composable
private fun HelperSheet(agent: AgentHome.AgentDefinition, viewModel: LibraryViewModel, approvedActive: Boolean, onDismiss: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    LocusSheet(agent.name, onDismiss, subtitle = agent.description) {
        if (agent.changedOutside) ChangedOutsideBanner(stringResource(R.string.library_kind_helper), approvedActive)
        if (agent.draft && agent.taintSources.isNotEmpty()) TaintedDraftBanner(agent.taintSources)
        ToolsLine(agent.tools)
        HelperRuns(
            when (agent.model.lowercase()) {
                "inherit", "same" -> stringResource(R.string.library_helpers_model_chat)
                "helper" -> stringResource(R.string.library_helpers_model_helper)
                else -> agent.model
            },
            agent.effort, agent.maxSteps, agent.background,
        )
        if (agent.draft) {
            // These become the helper's instructions: shown as written, so rendering hides nothing.
            CodeBox(agent.body)
            ReviewButtons(
                onReject = { viewModel.rejectAgent(agent.name) },
                onApprove = { if (agent.changedOutside) confirming = true else viewModel.approveAgent(agent.name) },
                reject = stringResource(if (agent.changedOutside) R.string.library_helpers_discard_change else R.string.library_action_reject),
            )
        } else {
            CodeSurface(Modifier.fillMaxWidth()) { SourceMarkdown(agent.body, Modifier.padding(Spacing.md)) }
            SheetActions(onRemove = { confirming = true })
        }
    }
    SheetWhen(confirming && agent.draft) {
        ConfirmApproveChanged(
            agent.name,
            stringResource(R.string.library_kind_helper),
            onDismiss = { confirming = false },
            onConfirm = { confirming = false; viewModel.approveAgent(agent.name) },
        )
    }
    SheetWhen(confirming && !agent.draft) {
        ConfirmRemove(
            title = stringResource(R.string.library_helpers_remove_title, agent.name),
            body = stringResource(R.string.library_helpers_remove_body),
            action = stringResource(R.string.library_action_remove),
            onDismiss = { confirming = false },
            onConfirm = { confirming = false; viewModel.removeAgent(agent.name) },
        )
    }
}

/** What a helper runs on: "Chat's model · up to 20 steps · runs in the background". */
@Composable
private fun HelperRuns(model: String, effort: String?, maxSteps: Int?, background: Boolean) = SupportingText(
    listOfNotNull(
        model,
        effort?.let { stringResource(R.string.library_helpers_effort, it) },
        maxSteps?.let { pluralStringResource(R.plurals.library_helpers_max_steps, it, it) },
        if (background) stringResource(R.string.library_helpers_background) else null,
    ).joinToString(" · "),
)

/**
 * On a draft agent_create made after the chat read outside content ([AgentHome.AgentDefinition.taintSources]), as the
 * provider and task draft reviews warn (#708).
 */
@Composable
private fun TaintedDraftBanner(sources: List<String>) {
    Notice(
        stringResource(R.string.library_helpers_tainted_text, taintSources(LocalResources.current, sources)),
        Tone.Caution,
        title = stringResource(R.string.library_helpers_tainted_title),
    )
}

/** A built-in helper's mark, by what it's for. */
internal fun helperIcon(type: String): androidx.compose.ui.graphics.vector.ImageVector = when (type) {
    "researcher" -> LocusIcons.Search
    "coder" -> LocusIcons.Code
    "explorer" -> LocusIcons.Folder
    "ops" -> LocusIcons.Terminal
    "browser" -> LocusIcons.Globe
    else -> LocusIcons.Sparkle
}

@Composable
private fun ToolsLine(tools: List<String>) {
    SupportingText(stringResource(R.string.library_helpers_tools, tools.joinToString()))
}


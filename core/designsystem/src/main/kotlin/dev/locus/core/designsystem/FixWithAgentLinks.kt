package dev.locus.core.designsystem

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.model.FixRequest
import kotlinx.coroutines.flow.StateFlow

/**
 * "Fix with …" (docs/design/fix-with-agent.md). The app root provides it ([ProvideFixWithAgent]) as "make a new
 * chat with a draft about this failure and open it", so a failure deep in a card or a sheet offers it without every
 * screen in between passing a callback down. In a preview or a test without it, the action isn't shown.
 */
@Stable
class FixWithAgentLinks(
    /** The coding agent's name a fix would go to now; null: Locus's own chat. */
    val agentName: StateFlow<String?>,
    /** Looks again which agents are ready (at most once a minute), when an action shows. */
    val refresh: () -> Unit = {},
    /** Failures that always go to Locus's own chat (Linux itself, where an agent would run), so their label says so. */
    val locusFor: Set<FixRequest.Kind> = emptySet(),
    /** Opens the new chat with the draft; never sends it. */
    val fix: (FixRequest) -> Unit,
)

// The app root's one action for every failure deep in a card or sheet, as LocalSettingsLinks is for Settings links.
@Suppress("CompositionLocalAllowlist")
internal val LocalFixWithAgent = staticCompositionLocalOf<FixWithAgentLinks?> { null }

/** Makes [links] what [rememberFixWithAgent] and [FixWithAgentButton] use for everything in [content]. */
@Composable
fun ProvideFixWithAgent(links: FixWithAgentLinks, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalFixWithAgent provides links, content = content)
}

/** The action's words and what it does, for a place with its own control (a menu item); null where it isn't offered. */
class FixAction(val label: String, val run: (FixRequest) -> Unit)

/** The action for a failure of [kind], or null where it isn't offered. */
@Composable
fun rememberFixWithAgent(kind: FixRequest.Kind): FixAction? {
    val links = LocalFixWithAgent.current ?: return null
    LaunchedEffect(links) { links.refresh() }
    val name by links.agentName.collectAsState()
    val agent = name.takeUnless { kind in links.locusFor }
    val label = agent?.let { stringResource(R.string.designsystem_fix_with_agent, it) } ?: stringResource(R.string.designsystem_fix_with_locus)
    return FixAction(label, links.fix)
}

/**
 * "Fix with Codex" (or "Ask Locus to fix it"): a quiet text action beside a failure's own Try again. [request] is
 * read on the tap, so a long log isn't copied on every recomposition; [kind] is what it will be, for the label.
 */
@Composable
fun FixWithAgentButton(kind: FixRequest.Kind, request: () -> FixRequest, modifier: Modifier = Modifier) {
    val action = rememberFixWithAgent(kind) ?: return
    FixWithAgentButton(action, request, modifier)
}

/** [FixWithAgentButton] for [action] from [rememberFixWithAgent], where the caller needs to know first whether it shows. */
@Composable
fun FixWithAgentButton(action: FixAction, request: () -> FixRequest, modifier: Modifier = Modifier) {
    TextButton(onClick = { action.run(request()) }, modifier = modifier.heightIn(min = Sizes.touchTarget)) {
        Icon(LocusIcons.Tool, contentDescription = null, modifier = Modifier.padding(end = Spacing.xs).size(IconSize.small))
        Text(action.label)
    }
}

package dev.locus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.locus.core.data.fix.FixWithAgent
import dev.locus.core.designsystem.FixWithAgentLinks
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.Tone
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * "Fix with …" for every screen (docs/design/fix-with-agent.md): a failure's action makes a new chat with the
 * scrubbed draft as its unsent text and opens it. Nothing is sent; a second tap while the chat is being made does
 * nothing.
 */
@Composable
internal fun rememberFixWithAgentLinks(
    fix: FixWithAgent,
    opening: FixOpening = viewModel { FixOpening() },
    openChat: (chatId: String) -> Unit,
): FixWithAgentLinks {
    val open by rememberUpdatedState(openChat)
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val feedback = Locus.feedback
    // Only while the screen is started: a chat added to a back stack already saved would be lost.
    val done by opening.done.collectAsStateWithLifecycle()
    LaunchedEffect(done) {
        val result = done ?: return@LaunchedEffect
        opening.shown()
        val opened = result.opened
        val wanted = opened?.wanted
        // The draft is the chat's own unsent text already (ChatDrafts), not the route's.
        if (opened == null) feedback.show(resources.getString(R.string.app_fix_failed), Tone.Critical) else open(opened.chatId)
        if (wanted != null && opened.agent == null) {
            feedback.show(resources.getString(R.string.app_fix_agent_unavailable, wanted.name), Tone.Caution)
        }
    }
    return remember(fix, opening, resources) {
        FixWithAgentLinks(
            // Eagerly: by the time a failure shows, the label already names the agent rather than flicking from Locus to it.
            agentName = fix.target.map { it?.name }.stateIn(scope, SharingStarted.Eagerly, null),
            refresh = fix::refresh,
            locusFor = FixWithAgent.LOCUS_ONLY,
            fix = { request -> opening.open { fix.open(request, FixWithAgent.words(resources)) } },
        )
    }
}

package dev.locus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalResources
import dev.locus.core.data.fix.FixWithAgent
import dev.locus.core.designsystem.FixWithAgentLinks
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Fix with …" for every screen (docs/design/fix-with-agent.md): a failure's action makes a new chat with the
 * scrubbed draft as its unsent text and opens it. Nothing is sent; a second tap while the chat is being made does
 * nothing.
 */
@Composable
internal fun rememberFixWithAgentLinks(fix: FixWithAgent, openChat: (chatId: String) -> Unit): FixWithAgentLinks {
    val open by rememberUpdatedState(openChat)
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val feedback = Locus.feedback
    return remember(fix) {
        val opening = AtomicBoolean(false)
        FixWithAgentLinks(
            // Eagerly: by the time a failure shows, the label already names the agent rather than flicking from Locus to it.
            agentName = fix.target.map { it?.name }.stateIn(scope, SharingStarted.Eagerly, null),
            refresh = fix::refresh,
            locusFor = FixWithAgent.LOCUS_ONLY,
            fix = { request ->
                if (opening.compareAndSet(false, true)) {
                    scope.launch {
                        try {
                            val opened = fix.open(request, FixWithAgent.words(resources))
                            // The draft is the chat's own unsent text already (ChatDrafts), not the route's.
                            open(opened.chatId)
                            val wanted = opened.wanted
                            if (wanted != null && opened.agent == null) {
                                feedback.show(resources.getString(R.string.app_fix_agent_unavailable, wanted.name), Tone.Caution)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                            feedback.show(resources.getString(R.string.app_fix_failed, e.message.orEmpty()), Tone.Critical)
                        } finally {
                            opening.set(false)
                        }
                    }
                }
            },
        )
    }
}

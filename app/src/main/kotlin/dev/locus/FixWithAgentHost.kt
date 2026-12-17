package dev.locus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalResources
import androidx.navigation3.runtime.NavKey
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
 * scrubbed draft and opens it with the draft in its box. Nothing is sent; a second tap while the chat is being made
 * does nothing.
 */
@Composable
internal fun rememberFixWithAgentLinks(fix: FixWithAgent, backStack: MutableList<NavKey>): FixWithAgentLinks {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val feedback = Locus.feedback
    return remember(fix, backStack) {
        val opening = AtomicBoolean(false)
        FixWithAgentLinks(
            agentName = fix.target.map { it?.name }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_MS), null),
            refresh = fix::refresh,
            fix = { request ->
                if (opening.compareAndSet(false, true)) {
                    scope.launch {
                        try {
                            val opened = fix.open(request, FixWithAgent.words(resources))
                            backStack.add(ChatRoute(opened.chatId, opened.draft))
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

private const val STOP_MS = 5_000L

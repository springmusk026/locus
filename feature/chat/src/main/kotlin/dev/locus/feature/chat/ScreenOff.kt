package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.ExternalRuns
import dev.locus.core.data.agent.WakeStop
import javax.inject.Inject

/** The screen-off time's notice in a coding agent's chat ([ScreenOffBanner]); Locus's own chats have it in their run's state. */
internal class ScreenOffState(val why: WakeStop, val onKeepGoing: () -> Unit = {}, val onDismiss: () -> Unit = {})

@HiltViewModel
class ScreenOffViewModel @Inject constructor(runner: AgentRunner, private val external: ExternalRuns) : ViewModel() {
    val notices = runner.wakeNotices

    fun shownIn(chatId: String) = notices.shownIn(chatId, external.working)
}

/** What chat [chatId] says about the screen-off time now; null while there is some, its agent doesn't work, or its user closed it. */
@Composable
internal fun rememberScreenOff(chatId: String, viewModel: ScreenOffViewModel = hiltViewModel(key = "screen-off:$chatId")): ScreenOffState? {
    val notices = viewModel.notices
    val why by remember(viewModel, chatId) { viewModel.shownIn(chatId) }.collectAsStateWithLifecycle(null)
    return remember(notices, chatId, why) { why?.let { ScreenOffState(it, notices::keepGoing) { notices.close(chatId, it) } } }
}

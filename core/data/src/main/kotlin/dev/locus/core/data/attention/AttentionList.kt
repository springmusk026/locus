package dev.locus.core.data.attention

import dev.locus.core.browser.AgentBrowser
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.browser.chatHandOvers
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one "needs you" list (docs/design/needs-you.md): what every chat, Locus's and the coding agents', waits on the
 * user for now, oldest first. Built from [AgentRunner.states] and [ExternalAgents.asks]; nothing is polled. Kept for
 * the app's life, so an item keeps the time it was first seen.
 */
@Singleton
class AttentionList internal constructor(source: Flow<List<Attention>>, scope: CoroutineScope, muted: Flow<Set<String>> = flowOf(emptySet()), clock: () -> Long) {
    @Inject constructor(
        runner: AgentRunner,
        agents: ExternalAgents,
        browser: AgentBrowser,
        settings: SettingsRepository,
        @ApplicationScope scope: CoroutineScope,
    ) : this(
        combine(
            runner.states.map { attentionOf(it, emptyMap()) }.distinctUntilChanged(),
            agents.asks,
            chatHandOvers(runner.states, browser.handOvers.waiting).map { it.keys }.distinctUntilChanged(),
        ) { locus, asks, handOvers -> locus + attentionOf(emptyMap(), asks, handOvers) },
        scope,
        settings.settings.map { it.mutedChats },
        System::currentTimeMillis,
    )

    val items: StateFlow<List<AttentionItem>> = source
        .distinctUntilChanged()
        .runningFold(emptyList<AttentionItem>()) { previous, now -> trackAttention(previous, now, clock()) }
        .combine(muted.distinctUntilChanged()) { items, quiet -> items.map { it.copy(muted = it.chatId in quiet) } }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    companion object {
        /** For tests: the list over [source], on [scope], with [clock]. */
        fun forTest(source: Flow<List<Attention>>, scope: CoroutineScope, muted: Flow<Set<String>> = flowOf(emptySet()), clock: () -> Long) =
            AttentionList(source, scope, muted, clock)
    }
}

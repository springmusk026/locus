package dev.locus.core.data.browser

import dev.locus.core.browser.HandOver
import dev.locus.core.data.agent.RunState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The hand-overs ([waiting], by whose browser it is) of chats whose run the user follows: the run works, and isn't a
 * scheduled one, which waits for nobody. A helper's browser isn't a chat's.
 */
fun chatHandOvers(states: Flow<Map<String, RunState>>, waiting: Flow<Map<String, HandOver>>): Flow<Map<String, HandOver>> =
    combine(
        states.map { all -> all.filterValues { it.running && !it.scheduled }.keys }.distinctUntilChanged(),
        waiting,
    ) { running, handed -> handed.filterKeys { it in running } }.distinctUntilChanged()

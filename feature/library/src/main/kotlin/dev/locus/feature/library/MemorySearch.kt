package dev.locus.feature.library

import dev.locus.core.data.repository.Library
import dev.locus.core.data.repository.MemoryMatches
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest

/** What Library → Memory shows under its search field. */
internal sealed interface MemorySearchState {
    /** Nothing to search for: every note shows. */
    data object All : MemorySearchState

    /** The notes that match [query]; none is a result too. */
    data class Found(val query: String, val matches: MemoryMatches) : MemorySearchState

    /** The notes couldn't be read; [MemorySearch.retry] tries again. */
    data object Failed : MemorySearchState
}

/**
 * The search in Library → Memory (docs/design/memory-search.md, "Search in Library"). It runs again when the notes change,
 * so an edited, moved or forgotten note shows as it is now. While the next search runs, the last one's results stay.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class MemorySearch(
    /** The notes of a library that match a query; null when it has nothing to search for yet. */
    private val find: suspend (query: String, library: Library) -> MemoryMatches?,
    library: Flow<Library>,
    scope: CoroutineScope,
) {
    private val _query = MutableStateFlow("")

    /** What's typed in the field. */
    val query: StateFlow<String> = _query.asStateFlow()

    private val attempt = MutableStateFlow(0)

    val state: StateFlow<MemorySearchState> = combine(_query, attempt) { q, _ -> q }
        .transformLatest { q ->
            if (q.isBlank()) {
                emit(MemorySearchState.All)
            } else {
                delay(TYPING_PAUSE_MS)
                emitAll(library.mapLatest { search(q.trim(), it) })
            }
        }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), MemorySearchState.All)

    fun search(query: String) { _query.value = query }

    fun retry() { attempt.value++ }

    private suspend fun search(query: String, library: Library): MemorySearchState = try {
        find(query, library)?.let { MemorySearchState.Found(query, it) } ?: MemorySearchState.All
    } catch (e: CancellationException) {
        throw e
    } catch (_: java.io.IOException) {
        MemorySearchState.Failed
    }

    private companion object {
        /** Typing goes on for a moment before the notes are searched. */
        const val TYPING_PAUSE_MS = 150L
        const val STOP_AFTER_MS = 5_000L
    }
}

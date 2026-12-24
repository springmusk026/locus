package dev.locus.core.testing

import androidx.datastore.core.DataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A DataStore kept in memory: updates are serialised like the real one, and [data] replays the latest value. With
 * [steps], each update that changes something is a step named after [name], since the real one writes a file then.
 */
class InMemoryDataStore<T>(initial: T, private val steps: Steps? = null, private val name: String = "DataStore") : DataStore<T> {
    private val state = MutableStateFlow(initial)
    private val lock = Mutex()

    override val data: Flow<T> = state

    /** The current value, for assertions. */
    val value: T get() = state.value

    override suspend fun updateData(transform: suspend (t: T) -> T): T = lock.withLock {
        val next = transform(state.value)
        if (steps != null && next != state.value) steps.write("$name.updateData") { state.value = next } else state.value = next
        next
    }
}

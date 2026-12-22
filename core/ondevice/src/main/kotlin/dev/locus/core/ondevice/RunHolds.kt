package dev.locus.core.ondevice

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * Which on-device model each agent run that is still going has used ([dev.locus.core.llm.ModelRun], #811): while one
 * holds the loaded model, [IdleUnloader] doesn't count it as idle (unless memory is short). Each run holds only the
 * model it used last. A run's hold goes when its job completes; a job that has completed already is let go at once,
 * so no job is ever kept. Pure, so it is unit-tested.
 */
class RunHolds {
    private val _held = MutableStateFlow<Map<Job, String>>(emptyMap())

    /** The model each running run used last, by its job. */
    val held: StateFlow<Map<Job, String>> = _held.asStateFlow()

    /** [job]'s run has used [modelId] (loaded for it); it holds it until the job completes or it uses another. */
    fun hold(job: Job, modelId: String) {
        val before = _held.getAndUpdate { it + (job to modelId) }
        // Only the call that added it watches for its end. A job that completed already runs this at once.
        if (job !in before) job.invokeOnCompletion { _held.update { it - job } }
    }

    /** Whether a running run holds the model [loaded] says is in memory (null: none). */
    fun holding(loaded: Flow<String?>): Flow<Boolean> =
        combine(loaded, _held) { id, held -> id != null && id in held.values }.distinctUntilChanged()
}

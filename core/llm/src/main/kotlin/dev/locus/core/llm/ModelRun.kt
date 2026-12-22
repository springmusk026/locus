package dev.locus.core.llm

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The agent run a model request belongs to: [job] is the run's own job, which completes when the run ends. An
 * on-device model a run has used isn't unloaded as idle until that job completes, unless memory is short (core/ondevice
 * `RunHolds`, #811). Installed by whoever starts a run (core/data `AgentRunner`, background helpers); everything the
 * run calls inherits it, through `flow {}`, `flowOn` and child coroutines. One-shot requests outside a run (titles,
 * side questions) have none.
 */
class ModelRun(val job: Job) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ModelRun>
}

/** Runs [block] as an agent run of the calling coroutine's job ([ModelRun]): model requests in it hold that job. */
suspend fun <T> asModelRun(block: suspend () -> T): T = withContext(ModelRun(currentCoroutineContext().job)) { block() }

package dev.locus.core.testing

import dev.locus.core.data.updates.StoreUpdateState
import dev.locus.core.data.updates.StoreUpdateType
import dev.locus.core.data.updates.StoreUpdates
import dev.locus.core.data.updates.UpdateFlowLauncher
import kotlinx.coroutines.flow.MutableStateFlow

/** A store's in-app updates in memory: what it says, and which screens and restarts were asked for. */
class FakeStoreUpdates(initial: StoreUpdateState = StoreUpdateState.Idle) : StoreUpdates {
    override val state = MutableStateFlow(initial)

    /** What [refresh] turns the state into; null leaves it. */
    var answer: StoreUpdateState? = null
    val flows = mutableListOf<StoreUpdateType>()
    var refreshes = 0
        private set
    var completed = 0
        private set
    val results = mutableListOf<Int>()

    override suspend fun refresh() {
        refreshes++
        answer?.let { state.value = it }
    }

    override suspend fun startFlow(type: StoreUpdateType, launcher: UpdateFlowLauncher): Boolean {
        flows += type
        return true
    }

    override fun onFlowResult(resultCode: Int) {
        results += resultCode
    }

    override fun completeUpdate() {
        completed++
        state.value = StoreUpdateState.Installing
    }

    override fun dismissProblem() {
        if (state.value is StoreUpdateState.Failed) state.value = StoreUpdateState.Idle
    }
}

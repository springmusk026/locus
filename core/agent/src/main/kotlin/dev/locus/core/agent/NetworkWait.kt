package dev.locus.core.agent

import dev.locus.core.llm.ChatModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One request's waits for the phone's network (docs/design/stream-timeouts.md, "Waiting for the network"). A request
 * whose connection failed while the phone has no network ([ChatModel.online]) goes again once there is one, and the
 * failure isn't counted as a try. [tell] is told when a wait begins (true) and ends (false).
 *
 * While it waits, the request still goes out every [ROUND_MS]: without a network it fails at once and costs nothing, and
 * it gets through if the phone's report was wrong. After [MAX_ROUNDS] of them, about ten minutes, failures count again.
 */
internal class NetworkWait(private val tell: suspend (waiting: Boolean) -> Unit = {}) {
    private var rounds = 0
    private var waiting = false

    /** After [model]'s connection failed: true once the request should go again, false when the failure counts as any other. */
    suspend fun goesAgain(model: ChatModel): Boolean {
        val online = model.online
        if (online == null || online.value || rounds >= MAX_ROUNDS) {
            ended()
            return false
        }
        rounds++
        if (!waiting) {
            waiting = true
            tell(true)
        }
        if (withTimeoutOrNull(ROUND_MS) { online.first { it } } != null) ended()
        return true
    }

    /** The network is back, or the request got through without it being reported. */
    suspend fun ended() {
        if (!waiting) return
        waiting = false
        tell(false)
    }

    companion object {
        const val ROUND_MS = 30_000L
        const val MAX_ROUNDS = 20
    }
}

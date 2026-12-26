package dev.locus.core.agent

import dev.locus.core.llm.ChatModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How long a run has been without a connection: from the first request that failed for want of a network until one gets
 * an answer. The run's requests share it (a step, a summary, one written in the background), so their waits don't add
 * up: together they last [LIMIT], however long each try takes to fail.
 */
internal class NetworkOutage(private val time: TimeSource) {
    private var since: TimeMark? = null

    /** What is left of [LIMIT]; the first call starts it. */
    @Synchronized
    fun left(): Duration = LIMIT - (since ?: time.markNow().also { since = it }).elapsedNow()

    @Synchronized
    fun over() {
        since = null
    }

    companion object {
        val LIMIT = 10.minutes
    }
}

/**
 * One request's waits for the phone's network (docs/design/stream-timeouts.md, "Waiting for the network"). A request
 * whose connection failed while the phone has no network ([ChatModel.online]) goes again once there is one. [tell] is
 * told when a wait begins (true) and ends (false).
 *
 * While it waits, the request still goes out every [ROUND]: without a network it fails and costs nothing, and it gets
 * through if the phone's report was wrong. Once the run's [outage] has lasted its limit, or after [MAX_ROUNDS] (a
 * network that keeps coming and going), failures count as any other.
 */
internal class NetworkWait(private val outage: NetworkOutage, private val tell: suspend (waiting: Boolean) -> Unit = {}) {
    private var rounds = 0
    private var waiting = false

    /** After [model]'s connection failed: true once the request should go again, false when the failure counts as any other. */
    suspend fun goesAgain(model: ChatModel): Boolean {
        val online = model.online
        val left = if (online == null || online.value || rounds >= MAX_ROUNDS) Duration.ZERO else outage.left()
        if (online == null || left <= Duration.ZERO) {
            ended()
            return false
        }
        rounds++
        if (!waiting) {
            waiting = true
            tell(true)
        }
        if (withTimeoutOrNull(minOf(ROUND, left)) { online.first { it } } != null) ended()
        return true
    }

    /** The provider answered, with a reply or an error: the connection works, whatever the phone reports. */
    suspend fun answered() {
        outage.over()
        ended()
    }

    private suspend fun ended() {
        if (!waiting) return
        waiting = false
        tell(false)
    }

    companion object {
        val ROUND = 30.seconds
        const val MAX_ROUNDS = 20
    }
}

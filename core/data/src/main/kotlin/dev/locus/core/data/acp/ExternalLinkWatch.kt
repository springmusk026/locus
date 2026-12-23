package dev.locus.core.data.acp

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The times of [ExternalLinkWatch] and [ExternalReconnect] (docs/design/external-agents.md, "When the SSH connection
 * drops"), here so tests can shorten them. [now] is a clock in milliseconds that only goes forward.
 */
data class ExternalLinkTimings(
    /** How long a running turn may be silent before Locus asks whether the machine is still there. */
    val silence: Duration = 45.seconds,
    /** How long each of the two checks after a silence waits for an answer. */
    val turnCheck: Duration = 20.seconds,
    /** How long each of the two checks after the phone switched networks waits for an answer. */
    val switchCheck: Duration = 10.seconds,
    /** The pauses between attempts to reconnect, after the first one at once; the last one repeats. */
    val pauses: List<Duration> = listOf(1.seconds, 2.seconds, 4.seconds, 8.seconds, 15.seconds, 30.seconds),
    /** How long after the drop Locus gives up reconnecting by itself. */
    val limit: Duration = 5.minutes,
    val now: () -> Long = { System.nanoTime() / NANOS_PER_MS },
) {
    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}

/**
 * Watches an SSH agent's connection for a link that died without saying so (Wi-Fi to mobile data, a tunnel): sshlib's
 * keep-alive gets no answer, so it can't tell, and the agent's output would wait for a dead socket for minutes. Wraps
 * the [transport]; every line read counts as heard. While [run] runs:
 *
 * - after the phone's default network switched ([switches] goes up), it asks at once ([AcpTransport.alive]), up to
 *   [ExternalLinkTimings.switchCheck] per try, two tries;
 * - while a turn runs ([turn]) and nothing was heard for [ExternalLinkTimings.silence], it asks once, waits
 *   [ExternalLinkTimings.turnCheck], then once more.
 *
 * Anything heard (a line, or a check answered) counts as alive. With no answer at all it cuts the connection
 * ([AcpTransport.drop]), which then ends as [AcpEnd.Disconnected] and is picked up by [ExternalReconnect]. While
 * the chat is idle only a network switch causes a check: nothing is sent on a timer.
 */
internal class ExternalLinkWatch(
    private val transport: AcpTransport,
    private val switches: StateFlow<Long>,
    private val turn: Flow<Boolean>,
    private val timings: ExternalLinkTimings,
) : AcpTransport by transport {
    /** Goes up with each line read and each check answered. */
    private val heard = MutableStateFlow(0L)
    private val checking = Mutex()

    override suspend fun readLine(): String? = transport.readLine()?.also { heard.update { it + 1 } }

    /** Watches until cancelled (the connection ended). */
    suspend fun run() = coroutineScope {
        launch {
            var seen = switches.value
            switches.collect { g ->
                if (g == seen) return@collect
                seen = g
                check(timings.switchCheck, SWITCHED)
            }
        }
        launch {
            while (true) {
                turn.first { it }
                val before = heard.value
                // Quiet: nothing heard for the whole time, and the turn still running.
                val quiet = withTimeoutOrNull(timings.silence) { combine(heard, turn) { h, t -> h != before || !t }.first { it } } == null
                if (quiet) check(timings.turnCheck, SILENT)
            }
        }
    }

    /** Two tries of [each] to hear from the machine; then the connection is cut, and this waits for its end when it's the transport's too. */
    private suspend fun check(each: Duration, why: String) = checking.withLock {
        repeat(TRIES) { if (answers(each)) return@withLock }
        transport.drop(why)
        // A kept agent's transport attaches again and goes on; then so does the watch.
        if (transport.ended() != null) awaitCancellation()
    }

    /** Whether, within [within], the machine answered a check or the agent wrote anything. */
    private suspend fun answers(within: Duration): Boolean {
        val before = heard.value
        val asked = flow { if (transport.alive()) emit(Unit) }
        val answered = withTimeoutOrNull(within) { merge(asked, heard.filter { it != before }.map { }).first() } != null
        if (answered) heard.update { it + 1 }
        return answered
    }

    companion object {
        private const val TRIES = 2

        /** Why the connection was cut, as [AcpEnd.Disconnected] says it. */
        const val SWITCHED = "the phone switched networks and the machine didn't answer"
        const val SILENT = "the machine stopped answering"
    }
}

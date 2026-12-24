package dev.locus.core.data.acp

import kotlinx.serialization.Serializable

/**
 * A kept agent's run as the phone has to know it to attach again, also after Android ended Locus
 * (docs/design/external-agents.md, "Keeping the turn alive"): saved with the transcript it belongs to ([KeptStore]).
 */
@Serializable
data class KeptRun(
    /** The run's id: its folder on the machine. */
    val run: String,
    /** How many bytes of the agent's output are in the transcript: always whole lines. */
    val taken: Long = 0,
    /** The number of the last line written to the agent. */
    val sent: Long = 0,
    /** The lines up to [sent] that the machine hasn't confirmed, oldest first. */
    val pending: List<String> = emptyList(),
    /** The agent's requests still to be answered, as they came. */
    val asks: List<String> = emptyList(),
    /** The running turn's request id: its answer ends the turn. */
    val turn: Long = 0,
    /** The agent's program ([RemoteProgram]); [start] is empty when the machine couldn't say. */
    val pid: Long = 0,
    val start: String = "",
    /** The agent's answer to `initialize`, as it came. */
    val info: String? = null,
    /** When the turn started, and whether the user was stopping it. */
    val since: Long = 0,
    val stopping: Boolean = false,
) {
    val program: RemoteProgram? get() = RemoteProgram(pid, start).takeIf { it.valid }

    /** Small enough to save with each transcript: not while a large picture is on its way. */
    val fits: Boolean get() = pending.sumOf { it.length } + asks.sumOf { it.length } + info.orEmpty().length <= MAX_CHARS

    private companion object {
        const val MAX_CHARS = 4_000_000
    }
}

/**
 * What passed between the phone and a kept agent, both ways: numbers each line to the agent and keeps it until the
 * machine confirmed it, knows up to which byte the agent's output was taken, and which of its requests wait for an
 * answer. Every change is one step under one lock, so a [snapshot] never has an answer and its question both open.
 */
internal class KeptLedger(saved: KeptRun) {
    val run: String = saved.run
    private var state = saved
    private val asks = LinkedHashMap<String, String>()

    /** The end of the last line handed to the reader ([KeptTransport]): where an attach goes on. */
    @get:Synchronized @set:Synchronized
    var queued: Long = saved.taken

    @get:Synchronized
    val turn: Long get() = state.turn

    /** The turn the machine was last told of: while it's one, the agent goes on there without the phone. */
    @Volatile var told: Long = saved.turn

    @get:Synchronized
    val program: RemoteProgram? get() = state.program

    /** Numbers [line] and keeps it until it's confirmed. */
    @Synchronized
    fun add(line: String) {
        state = state.copy(sent = state.sent + 1, pending = state.pending + line)
    }

    /** The agent's request [key] came as [line]. */
    @Synchronized
    fun asked(key: String, line: String) {
        asks[key] = line
        // One a saved run left open, now asked again.
        state = state.copy(asks = state.asks - line)
    }

    /** Request [key] is answered with [line]. */
    @Synchronized
    fun answered(key: String, line: String) {
        asks.remove(key)
        add(line)
    }

    /** The machine handed the agent the lines up to [got]; false when that's more than were ever sent from here. */
    @Synchronized
    fun confirmed(got: Long): Boolean {
        val open = state.sent - got
        if (open < 0) return false
        if (open < state.pending.size) state = state.copy(pending = state.pending.takeLast(open.toInt()))
        return true
    }

    /** The lines after number [seq] that aren't confirmed, with their numbers. */
    @Synchronized
    fun after(seq: Long): List<Pair<Long, String>> {
        val first = state.sent - state.pending.size + 1
        return state.pending.mapIndexed { i, line -> first + i to line }.filter { it.first > seq }
    }

    /** The output up to [end] is in the transcript. */
    @Synchronized
    fun took(end: Long) {
        state = state.copy(taken = end)
    }

    @Synchronized
    fun change(change: (KeptRun) -> KeptRun) {
        state = change(state)
    }

    /** The run as it stands. */
    @Synchronized
    fun snapshot(): KeptRun = state.copy(asks = state.asks + asks.values)
}

/** [json] in ASCII only: every other character as `\uXXXX`, which is the same JSON (they only stand inside strings). */
internal fun asciiJson(json: String): String {
    if (json.all { it.code in PRINTABLE }) return json
    return buildString(json.length) {
        for (c in json) if (c.code in PRINTABLE) append(c) else append("\\u").append(c.code.toString(HEX).padStart(HEX_DIGITS, '0'))
    }
}

private val PRINTABLE = 0x20..0x7E
private const val HEX = 16
private const val HEX_DIGITS = 4

package dev.locus.core.agent

import dev.locus.core.model.ConnectorPictures
import dev.locus.core.model.Message
import dev.locus.core.model.Part

/**
 * How many more MCP servers' pictures the model's context may take ([ConnectorPictures.MAX_IN_CONTEXT] and
 * [ConnectorPictures.MAX_BYTES_IN_CONTEXT]), counted from what's in it when the call runs. The calls of one step share
 * one budget, so calls run together can't each take the whole rest. Whether a picture fits is decided once, when its
 * result is written: it never changes later, so the requests built from that result stay the same.
 */
class ConnectorPictureBudget(private var count: Int, private var bytes: Long) {
    /** Takes room for one picture of [size] bytes; false (and nothing taken) when it doesn't fit. */
    @Synchronized
    fun take(size: Long): Boolean {
        if (count + 1 > ConnectorPictures.MAX_IN_CONTEXT || bytes + size > ConnectorPictures.MAX_BYTES_IN_CONTEXT) return false
        count++
        bytes += size
        return true
    }

    /** One budget per step of a run: the calls that see the same transcript (one step's) share it. */
    class Steps {
        private var current: Pair<Int, ConnectorPictureBudget>? = null
        private var parked: List<Part.ToolResult> = emptyList()

        /** A step resumed after parking for approval: its [done] results count too, though the transcript hasn't got them yet. */
        @Synchronized
        fun resume(done: List<Part.ToolResult>) {
            parked = done
            current = null
        }

        @Synchronized
        fun of(transcript: List<Message>): ConnectorPictureBudget =
            current?.takeIf { it.first == transcript.size }?.second
                ?: after(Compaction.modelContext(transcript), parked).also {
                    current = transcript.size to it
                    // The next step's transcript holds them.
                    parked = emptyList()
                }
    }

    companion object {
        /** The budget left by what [context] (the model's view of the chat) and the [waiting] results already hold. */
        fun after(context: List<Message>, waiting: List<Part.ToolResult> = emptyList()): ConnectorPictureBudget {
            val (n, b) = ConnectorPictures.inContext(context)
            val more = waiting.flatMap { it.images }.filter(ConnectorPictures::isOne)
            return ConnectorPictureBudget(n + more.size, b + more.sumOf { it.sizeBytes })
        }
    }
}

package dev.locus.core.agent.tools

/** Lets a wait inside a blocking file tool end when the agent is stopped: the tool says on its thread how to tell. */
object StopSignal {
    private const val SLICE_MS = 100L
    private val active = ThreadLocal<() -> Boolean>()

    /** Runs [block]; a [pause] in it, on this thread, ends once [isActive] is false. */
    fun <T> during(isActive: () -> Boolean, block: () -> T): T {
        val outer = active.get()
        active.set(isActive)
        try {
            return block()
        } finally {
            if (outer == null) active.remove() else active.set(outer)
        }
    }

    /** Waits [ms]; false as soon as the call was stopped. */
    fun pause(ms: Long): Boolean {
        val isActive = active.get() ?: { true }
        var left = ms
        while (left > 0 && isActive()) {
            Thread.sleep(minOf(left, SLICE_MS))
            left -= SLICE_MS
        }
        return isActive()
    }
}

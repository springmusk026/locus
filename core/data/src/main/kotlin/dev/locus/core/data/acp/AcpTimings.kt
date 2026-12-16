package dev.locus.core.data.acp

/**
 * Where the time goes when an agent chat opens (docs/design/external-agents.md, "Reopening a chat"): one line per
 * step (reading the saved transcript, starting the program, initialize, the sign-in check, opening the session, a
 * replay's size). Debug builds only: [sink] stays null in a release build, so nothing is built or written there.
 * Lines carry the chat id's first characters, the step, milliseconds and counts, never a message's text.
 */
object AcpTimings {
    /** Where the lines go; set by the app in debug builds (Logcat), and by tests. */
    @Volatile var sink: ((String) -> Unit)? = null

    val on: Boolean get() = sink != null

    fun log(chatId: String, step: String, ms: Long, detail: String = "") {
        val out = sink ?: return
        out(listOf("acp", chatId.take(ID_CHARS), step, "${ms}ms", detail).filter { it.isNotEmpty() }.joinToString(" "))
    }

    /** Runs [block] and logs how long it took as [step]; with no sink it only runs it. */
    inline fun <T> time(chatId: String, step: String, detail: (T) -> String = { "" }, block: () -> T): T {
        if (!on) return block()
        val start = System.nanoTime()
        var done = false
        try {
            val result = block()
            done = true
            log(chatId, step, (System.nanoTime() - start) / NANOS_PER_MS, detail(result))
            return result
        } finally {
            // A step that threw (a timeout, the agent ending) still says how long it took.
            if (!done) log(chatId, step, (System.nanoTime() - start) / NANOS_PER_MS, "failed")
        }
    }

    private const val ID_CHARS = 8
    const val NANOS_PER_MS = 1_000_000L
}

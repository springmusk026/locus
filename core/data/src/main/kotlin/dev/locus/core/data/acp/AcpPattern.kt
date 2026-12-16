package dev.locus.core.data.acp

/**
 * An agent's `pattern` for a text field, checked so a pattern written to backtrack forever (ReDoS) can't freeze the
 * screen or a notification's Reply: a long pattern or answer isn't run, each pattern is compiled once, and a match
 * that takes longer than [BUDGET_NANOS] stops. A pattern that can't be decided is advisory: the answer goes, and the
 * agent, which checks its own schema, can ask again.
 */
internal object AcpPattern {
    const val MAX_PATTERN_CHARS = 1_000
    const val MAX_INPUT_CHARS = 10_000
    private const val BUDGET_NANOS = 50_000_000L
    private const val CACHED = 32

    /** Compiled patterns by source; null for one that doesn't compile. */
    private val compiled = HashMap<String, Regex?>()

    /** False only when [text] surely doesn't match [pattern]. */
    fun matches(pattern: String, text: String): Boolean {
        val regex = if (pattern.length > MAX_PATTERN_CHARS || text.length > MAX_INPUT_CHARS) null else compile(pattern)
        return regex == null || runCatching { regex.containsMatchIn(Deadline(text, System.nanoTime() + BUDGET_NANOS)) }.getOrDefault(true)
    }

    private fun compile(pattern: String): Regex? = synchronized(compiled) {
        if (compiled.size >= CACHED && pattern !in compiled) compiled.clear()
        compiled.getOrPut(pattern) { runCatching { Regex(pattern) }.getOrNull() }
    }

    /** [text] that stops the matcher reading it once [until] (System.nanoTime) has passed. */
    private class Deadline(private val text: CharSequence, private val until: Long) : CharSequence {
        override val length: Int get() = text.length

        override fun get(index: Int): Char {
            if (System.nanoTime() > until) throw TimedOut()
            return text[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = Deadline(text.subSequence(startIndex, endIndex), until)

        override fun toString(): String = text.toString()
    }

    private class TimedOut : RuntimeException("pattern took too long")
}

/**
 * Ids for an agent's permission requests and questions: unique across the chat's sessions (a reconnect or a restart
 * starts a new one) and across processes, since they follow the clock. A notification's or Telegram's button for a
 * request of an earlier session then finds nothing, instead of answering the new session's request with the same
 * number.
 */
internal class ExternalRequestIds(clock: () -> Long = System::currentTimeMillis) {
    private val last = java.util.concurrent.atomic.AtomicLong(clock() * PER_MILLI)

    fun next(): Long = last.incrementAndGet()

    companion object {
        private const val PER_MILLI = 1_000L

        /** The process's ids, shared by every chat. */
        val shared = ExternalRequestIds()
    }
}

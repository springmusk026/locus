package dev.locus.core.browser

/**
 * How much one chat's browser may download into the workspace (#543; docs/design/browser.md,
 * "Downloads"). A page can start downloads by itself (a script on a timer, a redirect loop), with the
 * agent profile's cookies, so besides the per-file cap ([Transfers.MAX_DOWNLOAD_BYTES]) a session may
 * have at most [maxInFlight] running, start at most [maxCount] in any [windowMs], write at most
 * [maxBytes] in that window, and at most [maxTotalBytes] while the session lasts (its tabs close when
 * it's idle or the chat ends, and the budget with it). Refused downloads are reported to the agent like
 * a read-only refusal. Thread-safe.
 */
class DownloadBudget(
    private val clock: () -> Long = System::currentTimeMillis,
    private val windowMs: Long = WINDOW_MS,
    private val maxCount: Int = MAX_COUNT,
    private val maxBytes: Long = MAX_BYTES,
    private val maxInFlight: Int = MAX_IN_FLIGHT,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
) {
    private val starts = ArrayDeque<Long>()
    private val written = ArrayDeque<Pair<Long, Long>>()
    private var inFlight = 0
    private var total = 0L

    /** Why a download of [declared] bytes (-1 or 0 when unknown) can't start now, or null when it may ([start] then). */
    @Synchronized fun refusal(declared: Long): String? {
        val now = clock()
        forgetBefore(now - windowMs)
        val bytes = written.sumOf { it.second } + declared.coerceAtLeast(0)
        val minutes = windowMs / MINUTE_MS
        return when {
            inFlight >= maxInFlight -> "$maxInFlight downloads from this browser are still running"
            starts.size >= maxCount -> "this browser already started $maxCount downloads in the last $minutes minutes"
            bytes > maxBytes -> "this browser already downloaded ${maxBytes / MB} MB in the last $minutes minutes"
            total + declared.coerceAtLeast(0) >= maxTotalBytes -> "this browser already downloaded ${maxTotalBytes / MB} MB; ask the user to download more themselves"
            else -> null
        }
    }

    /** A download the [refusal] allowed is starting. */
    @Synchronized fun start() {
        starts.addLast(clock())
        inFlight++
    }

    /** A started download ended, having written [bytes]. */
    @Synchronized fun finish(bytes: Long) {
        inFlight = (inFlight - 1).coerceAtLeast(0)
        if (bytes > 0) {
            written.addLast(clock() to bytes)
            total += bytes
        }
    }

    private fun forgetBefore(t: Long) {
        while (starts.isNotEmpty() && starts.first() < t) starts.removeFirst()
        while (written.isNotEmpty() && written.first().first < t) written.removeFirst()
    }

    companion object {
        private const val MINUTE_MS = 60_000L
        private const val MB = 1024L * 1024
        const val WINDOW_MS = 10 * MINUTE_MS
        const val MAX_COUNT = 20
        const val MAX_BYTES = 1024 * MB
        const val MAX_IN_FLIGHT = 3
        const val MAX_TOTAL_BYTES = 4 * 1024 * MB
    }
}

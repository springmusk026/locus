package dev.locus.core.data.mcp

import dev.locus.core.agent.ToolProgress
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.Progress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * One call's progress notices on their way to the chat's live line ([report]; null when nobody watches, and then the
 * server isn't asked for any). They come from outside: [scrub] takes the connector's secrets out, and the words are cut
 * to one short line. At most one every [MIN_GAP_MS], so a chatty server can't keep the screen redrawing.
 */
internal class McpProgress(
    private val server: String,
    private val report: ((ToolProgress?) -> Unit)?,
    private val scrub: (String) -> String,
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MS },
) {
    private var shownAt: Long? = null
    private var over = false

    /** The call's options: its time limit, and the notices when somebody watches. */
    val options = RequestOptions(onProgress = report?.let { { p: Progress -> notice(p) } }, timeout = CALL_TIMEOUT)

    @Synchronized
    private fun notice(p: Progress) {
        val now = clock()
        if (over || shownAt?.let { now - it < MIN_GAP_MS } == true) return
        shownAt = now
        val percent = p.total?.takeIf { it > 0 }?.let { (p.progress / it * HUNDRED).coerceIn(0.0, HUNDRED).toInt() }
        // Scrubbed again once cleaned: dropping a hidden character can put a secret back together.
        val message = p.message?.let { scrub(McpLinks.shown(scrub(it), MAX_MESSAGE)) }?.ifBlank { null }
        report?.invoke(ToolProgress(server, percent, message))
    }

    /** The call is over: the line goes, and a notice that comes late changes nothing. */
    @Synchronized
    fun end() {
        over = true
        report?.invoke(null)
    }

    companion object {
        /** What one call may take. The SDK's own limit, a minute, cut off calls that were still working. */
        val CALL_TIMEOUT: Duration = 5.minutes
        private const val MIN_GAP_MS = 500L
        private const val MAX_MESSAGE = 120
        private const val HUNDRED = 100.0
        private const val NANOS_PER_MS = 1_000_000
    }
}

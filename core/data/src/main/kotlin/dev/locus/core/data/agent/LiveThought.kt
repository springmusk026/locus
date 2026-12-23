package dev.locus.core.data.agent

/** How long a step has been thinking, for the chat's live block: from where it began to its first answer text or tool call. */
internal class LiveThought {
    var since: Long? = null
        private set

    /** How long it thought; null while it thinks. */
    var ms: Long? = null
        private set
    private var shown = false

    /** Thinking goes on, showing [text] (maybe nothing yet). Whether it only now began or resumed. */
    fun go(text: String): Boolean {
        val starts = since == null || ms != null
        if (since == null) since = System.currentTimeMillis()
        ms = null
        shown = shown || text.isNotEmpty()
        return starts
    }

    /** The answer or a call began. Whether that ended a thought; one that showed nothing is forgotten, as the saved turn won't have it. */
    fun end(): Boolean {
        val began = since?.takeIf { ms == null } ?: return false
        if (shown) ms = System.currentTimeMillis() - began else reset()
        return true
    }

    fun reset() {
        since = null
        ms = null
        shown = false
    }
}

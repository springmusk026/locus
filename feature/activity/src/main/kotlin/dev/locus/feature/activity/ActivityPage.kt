package dev.locus.feature.activity

/**
 * Which scope Activity is showing, for its page motion and predictive back (docs/design/design-system.md,
 * "Page motion"): [Everything] (the scope the screen opened on), or the one [chat] "View all in this chat"
 * opened over it, which back widens again.
 */
data class ActivityPage(val chat: String?) {
    /** Everything at the bottom, a chat's view one page over it. */
    val depth: Int get() = if (chat == null) 0 else 1

    companion object {
        val Everything = ActivityPage(null)

        fun of(state: ActivityUiState): ActivityPage = if (state.scopedHere) ActivityPage(state.conversationId) else Everything
    }
}

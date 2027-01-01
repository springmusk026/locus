package dev.locus.feature.chat

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import dev.locus.core.model.FollowUp

/** Where this chat's follow-ups stand, by id, and Cancel on a card (docs/design/scheduled-runs.md, "Follow-ups"). */
@Immutable
internal class FollowUpActions(
    val plans: Map<String, FollowUp> = emptyMap(),
    /** Null where nothing can be changed (an imported archive, previews). */
    val cancel: ((String) -> Unit)? = null,
)

// A local, as LocalTaskDrafts is: the card sits deep in the transcript, whose rows know nothing of follow-ups.
@Suppress("CompositionLocalAllowlist")
internal val LocalFollowUps = compositionLocalOf { FollowUpActions() }

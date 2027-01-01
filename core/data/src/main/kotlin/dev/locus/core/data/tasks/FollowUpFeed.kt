package dev.locus.core.data.tasks

import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.FollowUp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject

/** A follow-up still to come, as Tasks lists it. [chatTitle] is null for a locked chat, of which nothing may show. */
data class WaitingFollowUp(val followUp: FollowUp, val chatTitle: String?)

/** The follow-ups still to come, soonest first, for the Tasks screen (docs/design/scheduled-runs.md, "Follow-ups"). */
class FollowUpFeed @Inject constructor(val plans: FollowUpPlans, conversations: ConversationRepository, appLock: AppLock) {
    val waiting: Flow<List<WaitingFollowUp>> = combine(plans.changes, conversations.all, appLock.status) { stored, chats, lock ->
        val titles = chats.associate { it.id to it.title }
        stored.list.filter { it.waiting && it.conversationId in titles }.sortedBy { it.at }.map { f ->
            // Until the lock is read, nothing of a chat is named.
            WaitingFollowUp(f, titles[f.conversationId]?.takeUnless { lock?.redactInApp(f.conversationId) != false })
        }
    }.distinctUntilChanged()
}

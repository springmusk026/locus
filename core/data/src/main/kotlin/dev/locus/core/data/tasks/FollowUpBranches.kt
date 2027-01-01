package dev.locus.core.data.tasks

import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.FollowUp
import dev.locus.core.model.FollowUps
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPairs
import dev.locus.core.model.startsTurn

/** How long the step that set a follow-up may take to be stored when it isn't waiting for an answer. */
private const val STORED_WITHIN_MS = 15L * 60 * 1000

/** Whether the call that set [f] is on the branch its chat is on: after a rewind, an edit or a switch its check belongs to another talk. */
internal suspend fun ConversationRepository.isStillInChat(f: FollowUp): Boolean = FollowUps.isSetIn(history(f.conversationId), f.id)

/**
 * Whether the step that set [f] may still have to be stored, at [now], so its call isn't missed yet: it was set a moment ago, or the chat
 * ends in a step with an unanswered call. A step that waits for an approval stores its results when the user has answered.
 */
internal suspend fun ConversationRepository.mayStillBeStored(f: FollowUp, now: Long): Boolean =
    now < f.createdAt + STORED_WITHIN_MS || history(f.conversationId).let { all ->
        // Only the last step counts: one the user went on from stores nothing any more.
        val last = all.indexOfLast { it.startsTurn() || it.role == Role.ASSISTANT }
        ToolPairs.unanswered(all.drop(last.coerceAtLeast(0))).isNotEmpty()
    }

/**
 * Those of [list] that wait in chat [conversationId] though it went back to before the call that set them, at [now]. They take no place on the branch the
 * chat is on and go on waiting: back on their own branch, they hold its place and run. Two never wait on one branch, since
 * each was set where the other's call isn't. One whose call isn't stored anywhere yet keeps the place for as long as that
 * takes ([mayStillBeStored]), so one step can't set two.
 */
internal suspend fun ConversationRepository.onOtherBranches(conversationId: String, list: List<FollowUp>, now: Long): Set<String> =
    list.filter { it.waiting && it.conversationId == conversationId }.filterNot { f ->
        isStillInChat(f) || (!FollowUps.isSetIn(allMessages(conversationId), f.id) && mayStillBeStored(f, now))
    }.mapTo(HashSet()) { it.id }

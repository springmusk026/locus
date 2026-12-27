package dev.locus.core.data.tasks.random

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.service.notification.StatusBarNotification
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.ProposalState
import kotlinx.coroutines.flow.first

/** The rules that hold after every action (docs/TESTING.md, "Random actions"). Each says what is broken, or null. */
internal class RandomRules(private val phone: RandomPhone, private val model: RandomModel, private val context: Context) {
    /** The notifications seen last time, to know what was posted since. */
    private var seen = emptySet<Notification>()

    suspend fun broken(): String? {
        val feed = phone.inApp { needsYou.feed.first() }
        return chats() ?: approvals(feed) ?: results(feed) ?: schedules() ?: notifications() ?: escaped()
    }

    /** Clean-up takes only what it may, a delete only what the user chose, and what the user wrote or named is still there. */
    private suspend fun chats(): String? {
        val there = phone.chats()
        val lost = model.chats.keys - there
        val extra = there - model.chats.keys
        val renamed = model.chats.values.firstOrNull { it.title != null && it.id in there && phone.app.graph.conversations.get(it.id)?.title != it.title }
        return when {
            lost.isNotEmpty() -> "a chat is gone: ${lost.map(::describe)}"
            extra.isNotEmpty() -> "a chat is still there: ${extra.size}"
            renamed != null -> "a chat lost its name: ${describe(renamed.id)}"
            else -> null
        }
    }

    private fun describe(id: String): String = model.chats[id]?.let { c ->
        "number ${model.chats.keys.indexOf(id)}, mine ${c.mine}, draft ${c.drafted}, running ${id == model.running}, last ${model.tasks.values.any { it.last == id }}"
    } ?: "a deleted one"

    /** Every approval that waits is in Needs you once, nothing else is, and a locked chat's says nothing. */
    private fun approvals(feed: NeedsYouFeed): String? {
        val shown = feed.proposals.map { it.proposal.id to it.state }.sortedBy { it.first }
        val expected = model.proposals.values.map { it.id to state(it) }.sortedBy { it.first }
        val twice = feed.proposals.filter { it.state == ProposalState.WAITING }.groupBy { it.proposal.taskId to it.proposal.argumentsJson }.values.any { it.size > 1 }
        val redacted = feed.waiting.map { it.chatId to it.redacted } + feed.proposals.map { it.proposal.conversationId to it.redacted } + feed.results.map { it.chatId to it.redacted }
        return when {
            shown != expected -> "proposals in Needs you: ${shown.map { it.second }}, expected ${expected.map { it.second }}"
            twice -> "the same call waits twice"
            feed.waiting.map { it.chatId }.sorted() != model.cards.keys.sorted() -> "approvals in Needs you: ${feed.waiting.size}, expected ${model.cards.size}"
            redacted.any { (chat, hidden) -> hidden != model.chats[chat]?.locked } -> "Needs you hides the wrong chats"
            else -> null
        }
    }

    private fun state(p: ModelProposal) = when {
        p.failed -> ProposalState.FAILED
        p.expired(phone.now) -> ProposalState.EXPIRED
        else -> ProposalState.WAITING
    }

    /** Each unread result is in Needs you once, while its task and its chat exist. */
    private fun results(feed: NeedsYouFeed): String? {
        val expected = model.tasks.values.filter { it.unread && it.last in model.chats }.map { it.id to it.last }
        val shown = feed.results.map { it.taskId to it.chatId }
        return "results in Needs you: ${shown.size}, expected ${expected.size}".takeIf { shown.sortedBy { it.first } != expected.sortedBy { it.first } }
    }

    /** WorkManager has the enabled tasks and no other. */
    private fun schedules(): String? {
        val waiting = phone.app.graph.taskWork.scheduled.keys
        val enabled = model.tasks.values.filter { it.enabled }.mapTo(HashSet()) { it.id }
        return "scheduled: ${waiting.size} tasks, enabled: ${enabled.size}".takeIf { waiting != enabled }
    }

    /**
     * No notification holds a locked chat's words. One about a task's result goes as the chat is locked when it is the task's
     * latest run (app-lock.md, "Notifications"); any other result only counts when it was posted since the last action.
     */
    private fun notifications(): String? {
        val up = context.getSystemService(NotificationManager::class.java).activeNotifications
        val before = seen
        seen = up.mapTo(HashSet()) { it.notification }
        val latest = model.tasks.values.mapNotNullTo(HashSet()) { it.last }
        val locked = model.chats.values.filter { it.locked }
        val shown = up.firstOrNull { sbn ->
            val older = sbn.notification.channelId == RESULTS && sbn.notification in before
            val hidden = locked.filter { !older || it.id in latest }.flatMap { it.words }
            texts(sbn).any { text -> hidden.any { it in text } }
        }
        return shown?.let { "a notification on ${it.notification.channelId} shows a locked chat's text: ${texts(it)}" }
    }

    private fun texts(sbn: StatusBarNotification): List<String> = listOfNotNull(sbn.notification, sbn.notification.publicVersion).flatMap { n ->
        n.extras.keySet().mapNotNull { key ->
            @Suppress("DEPRECATION")
            when (val value = n.extras.get(key)) {
                is CharSequence -> value.toString()
                is Array<*> -> value.joinToString()
                else -> null
            }
        }
    }

    private fun escaped(): String? = phone.app.process.escaped.firstOrNull()?.let { "an error nobody caught: ${it.stackTraceToString().take(1_500)}" }

    private companion object {
        const val RESULTS = "task_results"
    }
}

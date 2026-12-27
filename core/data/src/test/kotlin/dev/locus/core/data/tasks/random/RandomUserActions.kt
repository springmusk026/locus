package dev.locus.core.data.tasks.random

import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.data.agent.ProposalApproval
import dev.locus.core.testing.ScriptedProvider

/** What the user does in Needs you, or to a result. */
internal class NeedsYouActions(private val phone: RandomPhone, private val model: RandomModel) {
    suspend fun take(action: Action): String? = when (action.what) {
        What.APPROVE -> action.of(model.proposals.values)?.let { approve(it) }
        What.DECLINE -> action.of(waiting())?.let { decline(it) }
        What.DISMISS -> action.of(model.proposals.values - waiting().toSet())?.let { dismiss(it) }
        What.ANSWER -> action.of(model.cards.keys)?.let { answer(it, action.how % 2 == 0) }
        What.READ -> action.of(model.chats.keys)?.let { read(it) }
        else -> readAll()
    }

    private fun waiting() = model.proposals.values.filter { it.waits(phone.now) }

    private suspend fun approve(p: ModelProposal): String? {
        val may = p in waiting()
        val result = phone.inApp { needsYou.approve(p.id) }
        when (result) {
            ProposalApproval.Ran -> {
                model.proposals.remove(p.id)
                model.files += listOfNotNull(p.path)
            }
            is ProposalApproval.Failed, is ProposalApproval.Blocked -> p.failed = true
            else -> Unit
        }
        val held = p.chat == model.running || p.chat in model.cards
        return when (result) {
            ProposalApproval.Busy -> "its chat isn't busy".takeIf { !held }
            ProposalApproval.Expired, ProposalApproval.Gone -> "it should have run".takeIf { may }
            else -> "it ran".takeIf { !may || held }
        }
    }

    private suspend fun decline(p: ModelProposal): String? {
        model.proposals.remove(p.id)
        return "it was no longer waiting".takeIf { !phone.inApp { needsYou.decline(p.id) } }
    }

    private suspend fun dismiss(p: ModelProposal): String? {
        if (p.expired(phone.now)) model.reached += Reached.EXPIRED_ONE_DISMISSED
        model.proposals.remove(p.id)
        phone.inApp { needsYou.dismiss(p.id) }
        return null
    }

    private suspend fun answer(chat: String, allow: Boolean): String? {
        val card = phone.app.graph.runner.states.value[chat]?.approvals?.singleOrNull() ?: return "no single card in its chat"
        phone.next = { Reply(ScriptedProvider.text("Done.")) }
        phone.inApp { needsYou.answer(card.key, if (allow) ApprovalAnswer.ALLOW else ApprovalAnswer.DENY) }
        model.cards.remove(chat)
        return null
    }

    private suspend fun read(chat: String): String? {
        phone.inApp { tasks.markSeenForChat(chat) }
        model.tasks.values.filter { it.last == chat }.forEach { it.unread = false }
        return null
    }

    private suspend fun readAll(): String? {
        phone.inApp { needsYou.markAllRead() }
        model.tasks.values.forEach { it.unread = false }
        return null
    }
}

/** What the user does to a chat, a task's run chats included. */
internal class ChatActions(private val phone: RandomPhone, private val model: RandomModel) {
    private var said = 0

    suspend fun take(action: Action): String? {
        if (action.what == What.NEW_CHAT) create() else action.of(model.chats.values)?.let { onChat(it, action) }
        return null
    }

    private suspend fun onChat(chat: ModelChat, action: Action) {
        when (action.what) {
            What.WRITE -> write(chat, ask = false)
            // One card at a time, and none in a chat that works.
            What.ASK -> if (chat.id != model.running && chat.id !in model.cards) write(chat, ask = true)
            What.DRAFT -> draft(chat, "Not sent yet".takeIf { action.how % 3 > 0 }.orEmpty())
            What.DELETE_CHAT -> delete(chat)
            else -> change(chat, action)
        }
    }

    private suspend fun create() {
        val id = phone.inApp { graph.conversations.create(ScriptedProvider.config.id).id }
        model.chats[id] = ModelChat(id, task = null)
        write(model.chats.getValue(id), ask = false)
    }

    /** The user sends a message; with [ask], the reply is a call that needs their approval, and nobody answers for a while. */
    private suspend fun write(chat: ModelChat, ask: Boolean) {
        val word = "word${++said}y"
        phone.after = "Wrote $word"
        val reply = if (ask) ScriptedProvider.toolCall("call-$word", "write_file", """{"path":"notes/$word.md","content":"x"}""") else ScriptedProvider.text("Answer $word")
        phone.next = { Reply(reply) }
        phone.inApp { graph.runner.send(chat.id, "Please do $word") }
        phone.settle()
        chat.words += word
        chat.mine = true
        if (chat.id == model.running) phone.going?.takenOver = true
        if (ask) model.cards[chat.id] = phone.now
        if (ask && chat.locked) model.reached += Reached.ASKED_IN_LOCKED_CHAT
    }

    private suspend fun draft(chat: ModelChat, text: String) {
        phone.inApp { drafts.set(chat.id, text) }
        chat.drafted = text.isNotEmpty()
    }

    /** As the chat list deletes: what works in the chat is stopped first. */
    private suspend fun delete(chat: ModelChat) {
        phone.inApp { deleter.delete(chat.id, external = false) }
        model.remove(chat.id)
    }

    private suspend fun change(chat: ModelChat, action: Action) {
        when (action.what) {
            What.RENAME -> "Mine ${++said}".let { title -> chat.title = title; phone.inApp { graph.conversations.rename(chat.id, title) } }
            What.PIN -> phone.inApp { graph.conversations.setPinned(chat.id, action.how % 2 == 0) }
            else -> lock(chat, action.what == What.LOCK)
        }
        // Taking a lock off doesn't make a chat the user's; it was from when it was locked.
        if (action.what != What.UNLOCK) chat.mine = true
    }

    private suspend fun lock(chat: ModelChat, locked: Boolean) {
        model.reached += when {
            !locked -> setOfNotNull(Reached.UNLOCKED.takeIf { chat.locked })
            else -> setOfNotNull(
                Reached.CHAT_WITH_CARD_LOCKED.takeIf { chat.id in model.cards },
                Reached.CHAT_WITH_RESULT_LOCKED.takeIf { model.tasks.values.any { it.last == chat.id && it.unread } },
                Reached.CHAT_WITH_PROPOSAL_LOCKED.takeIf { model.proposals.values.any { it.chat == chat.id && it.waits(phone.now) } },
            )
        }
        chat.locked = locked
        phone.inApp { setLocked(chat.id, locked) }
    }
}

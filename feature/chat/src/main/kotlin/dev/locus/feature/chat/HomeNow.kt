package dev.locus.feature.chat

import dev.locus.core.data.agent.WaitingKind
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.ResultItem

/*
 * What Home tells and where, worked out without drawing it (docs/design/needs-you.md, "On Home"): what needs the user, then
 * what works and what finished as tiles, then the chats. Each job stands in one place, the first of these that fits it.
 */

/** Home's chats that nothing above them tells already. */
internal data class HomeChats(
    val working: List<ConversationRow>,
    val pinned: List<ConversationRow>,
    val recent: List<ConversationRow>,
)

/** [rows] without the chats in [above], which wait for the user or finished there. Scheduled runs are told as results; All chats lists them. */
internal fun homeChats(rows: List<ConversationRow>, above: Set<String>): HomeChats {
    val rest = rows.filterNot { it.conversation.id in above }
    val (working, still) = rest.partition { it.running && !it.needsApproval }
    val (pinned, others) = still.partition { it.conversation.pinned }
    return HomeChats(working, pinned, others.filterNot { it.isScheduledRun })
}

/** The chats that wait by their own state, for the moment Needs you doesn't list them yet; oldest first, a locked chat without its title. */
internal fun homeWaiting(feed: NeedsYouFeed, waiting: List<WaitingEntry>, rows: List<ConversationRow>): List<WaitingEntry> {
    if (feed.waiting.isNotEmpty()) return emptyList()
    val known = waiting.map { it.chatId }.toSet()
    return waiting + rows.filter { it.needsApproval && it.conversation.id !in known }
        .map { row -> WaitingEntry(row.conversation.id, WaitingKind.APPROVAL, row.conversation.title.takeUnless { row.locked }) }
}

/** Whether chats use more than one model provider, so a row has to say which. */
internal fun namesProvider(rows: List<ConversationRow>): Boolean =
    rows.asSequence().filter { it.agent == null && it.imported == null }.map { it.providerName }.filter { it.isNotBlank() }.distinct().take(2).count() > 1

/** A tile under what needs the user: a chat at work, a task's new result, or the last result once all were read. */
internal sealed interface HomeTile {
    data class Working(val row: ConversationRow) : HomeTile
    data class Finished(val result: ResultItem) : HomeTile
    /** [chat] is the run's; null once it's deleted. */
    data class Latest(val result: TaskResult, val chat: ConversationRow?) : HomeTile
}

/** The tiles of [working] chats and unread [results], else the [latest] one read, unless its chat is a locked one: a tile would say what it found. */
internal fun homeTiles(working: List<ConversationRow>, results: List<ResultItem>, latest: TaskResult?, rows: List<ConversationRow>): List<HomeTile> {
    val chat = rows.firstOrNull { it.conversation.id == latest?.chatId }
    val read = latest?.takeIf { results.isEmpty() && chat?.redacted != true && working.none { row -> row.conversation.id == it.chatId } }
    return working.map(HomeTile::Working) + results.map(HomeTile::Finished) + listOfNotNull(read?.let { HomeTile.Latest(it, chat) })
}

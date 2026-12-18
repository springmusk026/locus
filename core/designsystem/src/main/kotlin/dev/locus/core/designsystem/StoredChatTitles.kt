package dev.locus.core.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalResources

/**
 * Titles Locus itself stores on a chat, in English: code matches on them (a chat still called "New chat"
 * gets a title from its first message; scheduled runs are found by their prefix), so they stay stored as
 * they are and are worded only when shown ([chatTitleText], docs/design/localization.md).
 */
object StoredChatTitles {
    /** A chat that has no title yet (core/data `ConversationRepository`). */
    const val NEW = "New chat"

    /** What Library and Learning call a chat with a blank title. */
    const val UNTITLED = "Untitled chat"

    /** A scheduled task's run: "Scheduled: <task> · <date>" (core/data `ScheduledRun`). */
    const val SCHEDULED = "Scheduled: "

    /** An event-triggered task's run: "Event: <task> · <date>". */
    const val EVENT = "Event: "
}

/** A chat's stored title as the screens show it: Locus's own sentinels in the app's language, any other title as it is. */
fun chatTitleText(title: String): UiText = when {
    title == StoredChatTitles.NEW -> UiText.Res(R.string.common_chat_title_new)
    title == StoredChatTitles.UNTITLED -> UiText.Res(R.string.common_chat_title_untitled)
    title.startsWith(StoredChatTitles.SCHEDULED) -> UiText.Res(R.string.common_chat_title_scheduled, title.removePrefix(StoredChatTitles.SCHEDULED))
    title.startsWith(StoredChatTitles.EVENT) -> UiText.Res(R.string.common_chat_title_event, title.removePrefix(StoredChatTitles.EVENT))
    else -> UiText.Plain(title)
}

/** [chatTitleText] in the composition's language. */
@Composable
@ReadOnlyComposable
fun shownChatTitle(title: String): String = chatTitleText(title).asString(LocalResources.current)

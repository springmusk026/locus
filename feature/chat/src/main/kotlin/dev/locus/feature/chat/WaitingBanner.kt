package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.agent.WaitingChat
import dev.locus.core.data.agent.WaitingChats
import dev.locus.core.data.agent.WaitingKind
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.StatusDot
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.fill
import dev.locus.core.model.AppLockStatus
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * A chat waiting for the user, as the banner may name it: [title] is null for a locked chat (counted,
 * never named, whether or not this session unlocked it: the banner is read at a glance, over another
 * chat) and while the lock's settings aren't read yet. Blank for a chat with no title yet.
 */
@Immutable
data class WaitingEntry(val chatId: String, val kind: WaitingKind, val title: String?)

/** The banner: how many chats wait, and the one that has waited longest, which a tap opens. */
@Immutable
data class WaitingBannerState(val count: Int, val oldest: WaitingEntry)

/** [chats] as the banner may show them under [lock], titles from [titles]. Pure. */
internal fun waitingEntries(chats: List<WaitingChat>, titles: Map<String, String>, lock: AppLockStatus?): List<WaitingEntry> =
    chats.map { c ->
        val hidden = lock == null || lock.isLockedChat(c.chatId)
        WaitingEntry(c.chatId, c.kind, if (hidden) null else titles[c.chatId].orEmpty())
    }

/** The banner for a screen that already shows [exclude] (the chat you're in); null when no other chat waits. [entries] are oldest first. Pure. */
internal fun waitingBanner(entries: List<WaitingEntry>, exclude: Set<String>): WaitingBannerState? {
    val others = entries.filterNot { it.chatId in exclude }
    return others.firstOrNull()?.let { WaitingBannerState(others.size, it) }
}

/** Chats waiting for the user, for the banner on home and in a chat (docs/design/approvals-waiting.md). */
@HiltViewModel
class WaitingChatsViewModel @Inject constructor(waiting: WaitingChats, conversations: ConversationRepository, appLock: AppLock) : ViewModel() {
    val entries: StateFlow<List<WaitingEntry>> = combine(
        waiting.chats,
        // Helpers' asks land in their parent chat, so the list of every chat with its helpers is enough.
        conversations.allWithHelpers.map { all -> all.associate { it.id to it.title } }.distinctUntilChanged(),
        appLock.status,
        ::waitingEntries,
    ).distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
}

/**
 * "2 chats are waiting for you": a compact amber row at the top of a chat and of other screens (on Home only while Needs you
 * doesn't list them yet), for chats other than the one on screen that wait on an approval, a question or a budget pause. A tap
 * opens the one that has waited longest; nothing is answered from here. A locked chat is counted but never named.
 */
@Composable
internal fun WaitingChatsBanner(state: WaitingBannerState, onOpen: (String) -> Unit, modifier: Modifier = Modifier) {
    JoinedPiece(0, 1, modifier, color = Tone.Caution.fill()) {
        ListRow(
            title = pluralStringResource(R.plurals.chat_waiting_title, state.count, state.count),
            subtitle = waitingDetail(state),
            titleMaxLines = 3,
            subtitleMaxLines = 4,
            onClick = { onOpen(state.oldest.chatId) },
            leading = { StatusDot(Tone.Caution) },
            trailing = { RowChevron() },
            strong = true,
        )
    }
}

/** "“Trip plan” · Needs your approval", or "Oldest: a locked chat · Has a question" when there are more. */
@Composable
private fun waitingDetail(state: WaitingBannerState): String {
    val oldest = state.oldest
    val title = oldest.title
    val one = state.count == 1
    val name = when {
        title == null -> stringResource(if (one) R.string.chat_waiting_locked else R.string.chat_waiting_oldest_locked)
        title.isBlank() -> stringResource(if (one) R.string.chat_waiting_untitled else R.string.chat_waiting_oldest_untitled)
        else -> stringResource(if (one) R.string.chat_waiting_named else R.string.chat_waiting_oldest, title)
    }
    val why = stringResource(
        when (oldest.kind) {
            WaitingKind.APPROVAL -> R.string.chat_waiting_kind_approval
            WaitingKind.QUESTION -> R.string.chat_waiting_kind_question
            WaitingKind.BUDGET -> R.string.chat_waiting_kind_budget
            WaitingKind.SIGN_IN -> R.string.chat_waiting_kind_sign_in
            WaitingKind.BROWSER -> R.string.chat_waiting_kind_browser
        },
    )
    return stringResource(R.string.chat_waiting_detail, name, why)
}

/** The banner sliding in and out as chats start and stop waiting; [modifier] spaces it when shown. */
@Composable
internal fun WaitingChatsSlot(state: WaitingBannerState?, onOpen: (String) -> Unit, modifier: Modifier = Modifier) {
    // The last state is kept while the banner animates out, so its text doesn't go blank on the way.
    val last = androidx.compose.runtime.remember { arrayOfNulls<WaitingBannerState>(1) }
    if (state != null) last[0] = state
    androidx.compose.animation.AnimatedVisibility(
        state != null,
        enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.expandVertically(),
        exit = androidx.compose.animation.fadeOut() + androidx.compose.animation.shrinkVertically(),
    ) {
        (state ?: last[0])?.let { WaitingChatsBanner(it, onOpen, modifier) }
    }
}

/**
 * What the waiting banner on screens away from the chats says (Settings, Library, Tasks…; docs/design/needs-you.md):
 * every waiting chat, none left out. Null: none waits.
 */
@Composable
fun appWaitingBannerState(viewModel: WaitingChatsViewModel = hiltViewModel()): WaitingBannerState? {
    val entries = viewModel.entries.collectAsStateWithLifecycle().value
    return androidx.compose.runtime.remember(entries) { waitingBanner(entries, exclude = emptySet()) }
}

/**
 * The waiting banner on screens away from the chats: with Locus on screen nothing is posted as a notification, so
 * this says a chat waits wherever the user is. A tap opens the chat that has waited longest. TalkBack announces it
 * when it comes or changes (a polite live region).
 */
@Composable
fun AppWaitingBanner(state: WaitingBannerState?, onOpen: (String) -> Unit, modifier: Modifier = Modifier) =
    WaitingChatsSlot(
        state, onOpen,
        modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite },
    )

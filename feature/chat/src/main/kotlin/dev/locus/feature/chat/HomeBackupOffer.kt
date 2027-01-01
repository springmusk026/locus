package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.ProposalState
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SetupCard
import dev.locus.core.designsystem.StoredChatTitles
import dev.locus.core.model.Conversation
import dev.locus.core.model.ImportedChats
import dev.locus.core.model.SetupItem

/** This many chats are worth a backup however new they are. */
internal const val BACKUP_CHATS = 20

/** Fewer are too, once the oldest is [BACKUP_AGE_MS] old, but not under this many. */
internal const val BACKUP_FEW_CHATS = 5
internal const val BACKUP_AGE_MS = 14 * 24 * 60 * 60 * 1000L

/**
 * Whether [chats] (the ones Home lists) are enough to lose that Home reminds the user to back up: [BACKUP_CHATS], or
 * [BACKUP_FEW_CHATS] over two weeks. Imported chats don't count (their export is a copy, and their dates are the
 * original ones), nor do scheduled runs' (a task makes those by itself). Only the list's own rows, no messages. Pure.
 */
internal fun worthBackingUp(chats: List<Conversation>, now: Long): Boolean {
    val own = chats.filterNot { ImportedChats.isImported(it.id) || it.title.startsWith(StoredChatTitles.SCHEDULED) }
    return own.size >= BACKUP_CHATS || (own.size >= BACKUP_FEW_CHATS && own.any { now - it.createdAt >= BACKUP_AGE_MS })
}

/** The one card Home suggests something with, under the projects. */
internal sealed interface HomeOffer {
    data object Backup : HomeOffer
    data class Setup(val item: SetupItem, val left: Int) : HomeOffer
}

/**
 * Which card Home's one place for suggestions holds. The backup reminder goes before Quick start's optional steps, since
 * lost chats can't be brought back; it gives way, and leaves the place empty, while something waits for the user
 * ([waiting]) or no model is connected, which Home's top already says. Unread results don't hold it back: a daily task
 * would for ever. Pure.
 */
internal fun homeOffer(state: ConversationsUiState.Ready, offerBackup: Boolean, waiting: Boolean): HomeOffer? = when {
    !offerBackup -> state.setup.firstOrNull()?.let { HomeOffer.Setup(it, state.setup.size) }
    state.hasProvider && !waiting -> HomeOffer.Backup
    else -> null
}

/** Whether Needs you holds something to decide, not only news to read. */
internal fun NeedsYouFeed.asksUser(): Boolean = waiting.isNotEmpty() || withoutModel.isNotEmpty() || proposals.any { it.state == ProposalState.WAITING }

/** "Back up your chats": opens Settings → Backup & restore; closed, it doesn't come back (docs/design/backup.md). */
@Composable
internal fun BackupOfferCard(actions: HomeActions, modifier: Modifier = Modifier) {
    SetupCard(
        title = stringResource(R.string.chat_home_backup_title),
        body = stringResource(R.string.chat_home_backup_body),
        icon = LocusIcons.Restore,
        action = stringResource(R.string.chat_home_backup_action),
        onAction = actions.onOpenBackup,
        onDismiss = actions.onDismissBackup,
        modifier = modifier,
    )
}

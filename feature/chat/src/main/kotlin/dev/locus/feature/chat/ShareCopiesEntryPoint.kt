package dev.locus.feature.chat

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.locus.core.data.export.ShareCopies
import dev.locus.core.data.export.ShareScrub
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.toastFeedback
import java.io.File

/** Reaches the app's [ShareCopies] from a screen, resolved only when something is shared (previews have no app graph). */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ShareCopiesEntryPoint {
    fun shareCopies(): ShareCopies
}

/**
 * The app's [ShareCopies]; without the app's graph (previews, screenshot tests) one over the same cache folder with
 * no vault, so a screen drawn there still works.
 */
internal fun shareCopies(context: Context): ShareCopies =
    runCatching { EntryPointAccessors.fromApplication(context.applicationContext, ShareCopiesEntryPoint::class.java).shareCopies() }
        .getOrElse { ShareCopies.withoutVault(context.cacheDir) }

/**
 * What every export and share is scrubbed with: the vault's values and the scrubber's patterns, as `[redacted]`. When
 * the vault can't be read ([ShareScrub.keysRead]), the patterns alone, and the share says so ([KeysNotReadNote]).
 */
internal suspend fun exportScrub(context: Context): ShareScrub = shareCopies(context).forSharing()

/** What a share sheet scrubs with, read once as it opens; null until it's here, and nothing is shared before. */
@Composable
internal fun rememberScrub(read: suspend (Context) -> ShareScrub): ShareScrub? {
    val context = LocalContext.current
    val latest by rememberUpdatedState(read)
    return produceState<ShareScrub?>(null, context) { value = latest(context) }.value
}

/** In a share sheet: the saved keys couldn't be read, so what's shared isn't checked for them. Nothing when they could. */
@Composable
internal fun KeysNotReadNote(scrub: ShareScrub?) {
    if (scrub?.keysRead == false) WrappingStatusLine(stringResource(R.string.chat_share_keys_unread), Tone.Caution, maxLines = Int.MAX_VALUE)
}

/** The same for a share with no sheet of its own, which goes straight to the system's chooser. */
internal fun tellKeysNotRead(context: Context) {
    val feedback = toastFeedback(context) // toast: the system's share sheet has just opened over Locus and would hide a snackbar
    feedback.show(context.getString(R.string.chat_share_keys_unread), Tone.Caution)
}

/**
 * The cache/exports folder, or [chatId]'s subfolder of it when the caller knows the chat (null: copies of no chat),
 * made if needed, with exports older than an hour cleared out of it. Off the main thread.
 */
internal fun exportsDir(context: Context, chatId: String? = null): File = shareCopies(context).dir(chatId)

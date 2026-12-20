package dev.locus.feature.chat

import android.content.Context
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.export.ShareCopies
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

/** What every export and share is scrubbed with: the vault's values and the scrubber's patterns, as `[redacted]`. */
internal suspend fun exportScrubber(context: Context): SecretScrubber = shareCopies(context).scrubber()

/**
 * The cache/exports folder, or [chatId]'s subfolder of it when the caller knows the chat (null: copies of no chat),
 * made if needed, with exports older than an hour cleared out of it. Off the main thread.
 */
internal fun exportsDir(context: Context, chatId: String? = null): File = shareCopies(context).dir(chatId)

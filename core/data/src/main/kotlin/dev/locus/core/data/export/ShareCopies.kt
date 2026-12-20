package dev.locus.core.data.export

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.lock.AppLock
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What Locus hands to other apps (#683): Share chat's Markdown and PDF, Save to workspace, a shared reply's text and
 * picture, Share full text, an artifact's picture. All of it is scrubbed with [scrubber], the vault's values and
 * every pattern [SecretScrubber] knows, its matches reading `[redacted]`. The copies wait in cache/exports (the
 * exports FileProvider's only folder) for the app that takes them, and go: each new copy clears those older than an
 * hour, and the whole folder is emptied when Locus starts, when it locks, and when a chat is deleted.
 */
@Singleton
class ShareCopies internal constructor(
    private val cacheDir: () -> File,
    private val vault: suspend () -> Collection<String>,
    private val clock: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject constructor(@ApplicationContext context: Context, secrets: dagger.Lazy<SecretStore>) :
        this({ context.cacheDir }, { secrets.get().valuesForScrubbing() }, System::currentTimeMillis)

    /** The scrubber for what is shared: the vault's values (none if it can't be read) and the patterns. Main-safe. */
    suspend fun scrubber(): SecretScrubber = withContext(io) {
        scrubberFor(runCatchingCancellable { vault() }.getOrDefault(emptyList()))
    }

    /** cache/exports, made if needed, with copies older than an hour cleared out of it. Reads the disk: off the main thread. */
    fun dir(): File {
        val dir = File(cacheDir(), DIR).apply { mkdirs() }
        val cutoff = clock() - MAX_AGE_MS
        dir.listFiles().orEmpty().filter { it.lastModified() < cutoff }.forEach { it.deleteRecursively() }
        return dir
    }

    /** A scrubbed copy of the text file [source] in cache/exports, under [name] (Share full text). */
    suspend fun copyScrubbed(source: File, name: String): File {
        val scrubber = scrubber()
        return withContext(io) { File(dir(), name).apply { writeText(scrubber.scrub(source.readText())) } }
    }

    /** Empties cache/exports: a chat was deleted, or Locus locked or started. */
    suspend fun clear() = withContext(io) { clearNow() }

    /** Empties cache/exports now, and again each time Locus locks. Call once, from Application.onCreate. */
    fun start(lock: AppLock, scope: CoroutineScope) {
        scope.launch { clear() }
        scope.launch { followLock(lock.status) }
    }

    /**
     * Clears cache/exports each time [status] goes from open to locked: only with Lock Locus on and enforceable,
     * since [AppLockStatus.appLocked] is false otherwise. Locked chats alone don't count.
     */
    internal suspend fun followLock(status: Flow<AppLockStatus?>) {
        status.filterNotNull().map { it.appLocked }.distinctUntilChanged().filter { it }.collect { clear() }
    }

    private fun clearNow() {
        File(cacheDir(), DIR).listFiles().orEmpty().forEach { it.deleteRecursively() }
    }

    companion object {
        /** What a shared copy says where a secret was. */
        const val REDACTED = "[redacted]"

        /** The folder under the app's cache; the exports FileProvider (feature/chat's res/xml/chat_exports.xml) serves it. */
        const val DIR = "exports"

        /** A copy older than this is cleared by the next one. */
        const val MAX_AGE_MS = 60 * 60 * 1000L

        /** The scrubber for shared text with [vault]'s values: every match reads [REDACTED]. */
        fun scrubberFor(vault: Collection<String>): SecretScrubber = SecretScrubber(vault, vaultLabel = REDACTED, patternLabel = REDACTED)

        /** For screens drawn without the app's graph (previews, screenshot tests): the same folder, patterns only. */
        fun withoutVault(cacheDir: File): ShareCopies = ShareCopies({ cacheDir }, { emptyList() }, System::currentTimeMillis)
    }
}

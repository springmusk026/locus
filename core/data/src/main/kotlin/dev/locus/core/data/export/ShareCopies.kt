package dev.locus.core.data.export

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.lock.AppLock
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.valuesOrThrow
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
 * What a share is scrubbed with. [keysRead]: the vault's values are in it; without them only the patterns run, and the
 * share says so ([ShareCopies.forSharing]).
 */
class ShareScrub(val scrubber: SecretScrubber, val keysRead: Boolean)

/** A scrubbed copy in cache/exports, and whether the saved keys could be read to look for them ([ShareScrub.keysRead]). */
class SharedCopy(val file: File, val keysRead: Boolean)

/**
 * What Locus hands to other apps (#683): Share chat's Markdown and PDF, Save to workspace, a shared reply's text and
 * picture, Share full text, an artifact's picture. All of it is scrubbed with [forSharing], the vault's values and
 * every pattern [SecretScrubber] knows, its matches reading `[redacted]`. The copies wait in cache/exports (the
 * exports FileProvider's only folder) for the app that takes them: a chat's in its own subfolder
 * (cache/exports/<chat id>/, see [dir]), the rest in the folder itself. They go like this (#713):
 * - each new copy, and Locus's start, clear the copies older than an hour ([MAX_AGE_MS]), subfolders included;
 * - deleting a chat clears that chat's subfolder ([forget]), except copies younger than [READ_GRACE_MS], which another
 *   app may be reading right now; a second pass takes those once they're past it (#747). Other chats' copies stay;
 * - the whole folder is emptied when Locus locks ([clear]).
 * Starting does not empty the folder: a copy that another app's read is restarting Locus for must survive.
 */
@Singleton
class ShareCopies internal constructor(
    private val cacheDir: () -> File,
    private val vault: suspend () -> Collection<String>,
    private val clock: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Where [forget]'s second pass waits; none for screens drawn without the app's graph ([withoutVault]). */
    private val later: CoroutineScope? = null,
) {
    /** Held while folders are made, swept or emptied, so a chat's folder isn't deleted between being made and written to. */
    private val folders = Any()

    @Inject constructor(@ApplicationContext context: Context, secrets: dagger.Lazy<SecretStore>, @ApplicationScope scope: CoroutineScope) :
        this({ context.cacheDir }, { secrets.get().valuesOrThrow() }, System::currentTimeMillis, later = scope)

    /**
     * The scrubber for what is shared: the vault's values and the patterns. When the vault can't be read the patterns
     * still run and [ShareScrub.keysRead] is false: the user can always get their own chats out, and is told. Main-safe.
     */
    suspend fun forSharing(): ShareScrub = withContext(io) {
        val values = runCatchingCancellable { vault() }.getOrNull()
        ShareScrub(scrubberFor(values.orEmpty()), keysRead = values != null)
    }

    /**
     * cache/exports, or [chatId]'s subfolder of it when given (its id with characters outside `[A-Za-z0-9_-]` made
     * `_`), made if needed, with copies older than an hour cleared out of the folder and its subfolders (and the
     * subfolders that leaves empty). Reads the disk: off the main thread.
     */
    fun dir(chatId: String? = null): File = synchronized(folders) {
        val root = File(cacheDir(), DIR).apply { mkdirs() }
        sweepOlderThan(root, clock() - MAX_AGE_MS)
        // Marked new, so a sweep before the copy is written doesn't take the folder as old and empty.
        if (chatId == null) root else File(root, chatFolderName(chatId)).apply { mkdirs(); setLastModified(clock()) }
    }

    /** A scrubbed copy of the text file [source] in cache/exports (in [chatId]'s folder if given), under [name] (Share full text). */
    suspend fun copyScrubbed(source: File, name: String, chatId: String? = null): SharedCopy {
        val scrub = forSharing()
        val copy = withContext(io) { File(dir(chatId), name).apply { writeText(scrub.scrubber.scrub(source.readText())) } }
        return SharedCopy(copy, scrub.keysRead)
    }

    /** Empties cache/exports, subfolders included: Locus locked. */
    suspend fun clear() = withContext(io) { synchronized(folders) { wipe(File(cacheDir(), DIR)) } }

    /**
     * Chats [chatIds] were deleted: clears their subfolders' copies, except those younger than [READ_GRACE_MS], which
     * another app may still be reading (a share target opens the link lazily). Those go in one more pass, once the
     * youngest of them is past [READ_GRACE_MS] ([FOLLOW_UP_MARGIN_MS] later, on [later]); a process stopped before
     * then leaves them to the next start ([dev.locus.core.data.repository.ChatDeleter.finishCutShort]) or the hour's sweep. Other chats' copies and the folder's own are untouched. Then the hour's
     * sweep. Returns whether none is left now.
     */
    suspend fun forget(chatIds: Collection<String>): Boolean {
        val youngest = forgetNow(chatIds) ?: return true
        val ids = chatIds.toList()
        // Measured on the same clock as the copies' ages, at most the whole grace (a copy dated ahead waits no longer).
        val wait = (youngest + READ_GRACE_MS - clock()).coerceIn(0L, READ_GRACE_MS) + FOLLOW_UP_MARGIN_MS
        // Once only: a copy still young then (its time ahead of the clock) is left to the hour's sweep or the lock.
        later?.launch { delay(wait); forgetNow(ids) }
        return false
    }

    /** [forget]'s pass: the time of the youngest copy it left in those chats' folders, or null when it left none. */
    private suspend fun forgetNow(chatIds: Collection<String>): Long? = withContext(io) {
        synchronized(folders) {
            val root = File(cacheDir(), DIR)
            val cutoff = clock() - READ_GRACE_MS
            var youngest: Long? = null
            for (id in chatIds.map(::chatFolderName).distinct()) {
                val folder = File(root, id)
                sweepOlderThan(folder, cutoff)
                // Only copies younger than the cutoff are left (the sweep deletes links): the ones waiting for the grace.
                folder.walkBottomUp().filter { it.isFile }.maxOfOrNull { it.lastModified() }?.let { t ->
                    youngest = maxOf(youngest ?: t, t)
                }
                // The chat is gone, so no new copy is coming: its folder goes once nothing is left in it.
                if (folder.list()?.isEmpty() == true) folder.delete()
            }
            sweepOlderThan(root, clock() - MAX_AGE_MS)
            youngest
        }
    }

    /** Clears the copies older than an hour, subfolders included. */
    suspend fun sweep() = withContext(io) { synchronized(folders) { sweepOlderThan(File(cacheDir(), DIR), clock() - MAX_AGE_MS) } }

    /**
     * Sweeps copies older than an hour now, and empties cache/exports each time Locus locks. Call once, from
     * Application.onCreate. The folder is not emptied now: a copy younger than an hour may be what another app is
     * reading, perhaps the very read that restarted Locus.
     */
    fun start(lock: AppLock, scope: CoroutineScope) {
        scope.launch { sweep() }
        scope.launch { followLock(lock.status) }
    }

    /**
     * Clears cache/exports each time [status] goes from open to locked: only with Lock Locus on and enforceable,
     * since [AppLockStatus.appLocked] is false otherwise. Locked chats alone don't count.
     */
    internal suspend fun followLock(status: Flow<AppLockStatus?>) {
        status.filterNotNull().map { it.appLocked }.distinctUntilChanged().filter { it }.collect { clear() }
    }

    companion object {
        /** What a shared copy says where a secret was. */
        const val REDACTED = "[redacted]"

        /** The folder under the app's cache; the exports FileProvider (feature/chat's res/xml/chat_exports.xml) serves it. */
        const val DIR = "exports"

        /** A copy older than this is cleared by the next new copy, by Locus's start and by a chat's deletion. */
        const val MAX_AGE_MS = 60 * 60 * 1000L

        /**
         * Deleting a chat leaves its copies younger than this: the app they were shared to may be reading one now (Drive,
         * Nearby and Bluetooth open the link when they get to it). Two minutes covers a transfer starting; [forget]'s
         * second pass clears them once they're older.
         */
        const val READ_GRACE_MS = 2 * 60 * 1000L

        /** How long after a young copy passes [READ_GRACE_MS] the second pass runs, so it isn't a moment too early. */
        internal const val FOLLOW_UP_MARGIN_MS = 5_000L

        /** The scrubber for shared text with [vault]'s values: every match reads [REDACTED]. */
        fun scrubberFor(vault: Collection<String>): SecretScrubber = SecretScrubber(vault, vaultLabel = REDACTED, patternLabel = REDACTED)

        /** For screens drawn without the app's graph (previews, screenshot tests): the same folder, patterns only. */
        fun withoutVault(cacheDir: File): ShareCopies = ShareCopies({ cacheDir }, { emptyList() }, System::currentTimeMillis)
    }
}

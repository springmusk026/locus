package dev.locus.core.data.restore

import android.content.Context
import java.io.File

/**
 * What the code that keeps files beside the database or the workspace shares with a restore (docs/design/backup.md,
 * "Applying a restore"): the names of the files a restore takes away with what they describe, and whether one can still
 * be rolled back. The restore itself is `PendingRestore`.
 */
object RestoreFiles {
    /** Under `filesDir`; where `RemoteExecution` keeps what it last synced of each linked project. */
    const val REMOTE_SYNC_DIR = "remote-sync"

    /** Under `noBackupFilesDir`; where the chat list's `StagedDeleteStore` keeps deletes still in their undo window. */
    const val STAGED_DELETES_FILE = "staged-deletes.json"

    /** Under `noBackupFilesDir`; where `RunChatsChecked` notes that the database's old run chats were checked. */
    const val RUN_CHATS_CHECKED_FILE = "run-chats-checked"

    /** The staging folder's markers of a swap that began, and of one with every staged part in place. */
    const val JOURNAL = "JOURNAL"
    const val COMMITTED = "COMMITTED"

    /** Under `noBackupFilesDir`: the staging folder. */
    private const val STAGING_DIR = "restore"

    /** The app's staging folder. May be called from `Application.attachBaseContext`. */
    fun stagingDir(context: Context) = File(context.noBackupFilesDir, STAGING_DIR)

    /** True while a swap in the app's staging folder left work for the next start: see [swapInProgress]. */
    fun swapInProgress(context: Context): Boolean = swapInProgress(stagingDir(context))

    /** True while a swap in the staging folder [root] can still be rolled back, or its old copies aren't deleted yet. */
    fun swapInProgress(root: File): Boolean = File(root, JOURNAL).exists() || File(root, COMMITTED).exists()
}

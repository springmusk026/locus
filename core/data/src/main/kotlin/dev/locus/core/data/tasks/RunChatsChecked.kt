package dev.locus.core.data.tasks

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.backup.PendingRestore
import java.io.File
import java.io.IOException
import javax.inject.Inject

/**
 * Remembers that the database's run chats linked by the upgrade to v25 were checked ([RunRetention]'s one-time release
 * of renamed ones, #856): an empty file in no-backup storage. It belongs to the database it was made beside, so a
 * restore that swaps the database takes it away too ([PendingRestore]): a backup from before v25 is upgraded and
 * checked anew. A null [file] remembers in this process only (tests).
 */
class RunChatsChecked(private val file: File?) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.noBackupFilesDir, PendingRestore.RUN_CHATS_CHECKED_FILE))

    @Volatile private var done = false

    fun done(): Boolean = done || file?.exists() == true

    /** When the file can't be written, the next start checks again, which is harmless. */
    fun markDone() {
        done = true
        try {
            file?.parentFile?.mkdirs()
            file?.createNewFile()
        } catch (_: IOException) {
        }
    }
}

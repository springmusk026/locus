package dev.locus.core.data.backup

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** [ManualBackupTarget] on a document the user picked with the system's save dialog. */
internal class SafBackupTarget(context: Context, private val uri: Uri) : ManualBackupTarget {
    private val resolver = context.contentResolver

    // The provider's size is only a hint: some report 0 for a file with content. A 0 or missing size is checked by reading.
    override fun held(): Held {
        val reported = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
        }.getOrNull()
        return classifyHeld(reported) { openIn().use { it.read() == -1 } }
    }

    override fun openIn(): InputStream = resolver.openInputStream(uri) ?: throw FileNotFoundException("Can't read the chosen file")

    // "wt" truncates a file being overwritten (leftover bytes would make the backup unreadable); some providers only
    // offer "w", which is fine only for a file that is empty or can't be read (then it can't be checked either).
    override fun openOut(requireTruncate: Boolean): OutputStream {
        val truncating = runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull()
        if (truncating != null) return truncating
        if (requireTruncate) throw IOException("This location can't replace a file's contents; the earlier backup was left as it was.")
        return resolver.openOutputStream(uri, "w") ?: throw FileNotFoundException("Can't write to the chosen file")
    }

    override fun delete() {
        DocumentsContract.deleteDocument(resolver, uri)
    }
}

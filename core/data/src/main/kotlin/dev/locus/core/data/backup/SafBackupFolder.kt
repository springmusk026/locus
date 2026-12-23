package dev.locus.core.data.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * The folder the user picked with the system's folder picker (a SAF tree), read and written through
 * [DocumentsContract]. A missing persisted grant, or the provider refusing or no longer knowing the
 * tree, is [FolderLostException].
 */
internal class SafBackupFolder(private val context: Context, private val tree: Uri) : BackupFolder {
    private val resolver get() = context.contentResolver

    override fun names(): List<String> = children().map { it.second }

    override fun create(name: String): NewBackupFile {
        checkAccess()
        val parent = lost { DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)) }
        val doc = lost { DocumentsContract.createDocument(resolver, parent, MIME, name) } ?: throw IOException("The folder didn't make the backup file")
        return object : NewBackupFile {
            override fun output(): OutputStream = lost { resolver.openOutputStream(doc, "w") } ?: throw IOException("Can't write the backup file")

            override fun discard() {
                if (!DocumentsContract.deleteDocument(resolver, doc)) throw IOException("The folder didn't delete the unfinished backup")
            }
        }
    }

    override fun open(name: String): InputStream {
        val doc = document(name) ?: throw IOException("The backup file isn't in the folder")
        return lost { resolver.openInputStream(doc) } ?: throw IOException("Can't read the backup file")
    }

    override fun delete(name: String) {
        val doc = document(name) ?: return
        // A provider may say false instead of throwing: the name then stays recorded and is tried again.
        if (!lost { DocumentsContract.deleteDocument(resolver, doc) }) throw IOException("The folder didn't delete $name")
    }

    override fun size(name: String): Long? = document(name)?.let { doc ->
        resolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }
    }

    /** The file called [name], or null. Several of that name: one may be another phone's, so none is touched. */
    private fun document(name: String): Uri? {
        val ids = children().filter { it.second == name }.map { it.first }
        if (ids.size > 1) throw IOException("The folder has several files called $name")
        return ids.firstOrNull()?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it) }
    }

    /** The folder's files (folders inside it left out), as document ID and name. */
    private fun children(): List<Pair<String, String>> {
        checkAccess()
        val uri = lost { DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)) }
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        val cursor = lost { resolver.query(uri, columns, null, null, null) } ?: throw FolderLostException("The backup folder can't be listed")
        return cursor.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val name = c.getString(1)
                    if (id != null && name != null && c.getString(2) != DocumentsContract.Document.MIME_TYPE_DIR) add(id to name)
                }
            }
        }
    }

    private fun checkAccess() {
        val held = resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }
        if (!held) throw FolderLostException("Locus no longer has access to the backup folder")
    }

    private inline fun <T> lost(block: () -> T): T = try {
        block()
    } catch (e: SecurityException) {
        throw FolderLostException("Locus no longer has access to the backup folder", e)
    } catch (e: FileNotFoundException) {
        throw FolderLostException("The backup folder is gone", e)
    } catch (e: IllegalArgumentException) {
        // Providers throw this for a document they no longer know.
        throw FolderLostException("The backup folder is gone", e)
    }

    companion object {
        const val MIME = "application/octet-stream"
        const val GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        /** Keeps Locus's access to [tree] across restarts; false if the picker's grant can't be kept. */
        fun takeAccess(context: Context, tree: Uri): Boolean =
            runCatching { context.contentResolver.takePersistableUriPermission(tree, GRANT) }.isSuccess

        fun releaseAccess(context: Context, tree: Uri) {
            runCatching { context.contentResolver.releasePersistableUriPermission(tree, GRANT) }
        }

        /** The folder's name as the provider shows it, or null. */
        fun displayName(context: Context, tree: Uri): String? = runCatching {
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            context.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }
}

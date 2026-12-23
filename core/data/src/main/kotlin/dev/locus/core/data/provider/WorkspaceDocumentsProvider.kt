package dev.locus.core.data.provider

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.lock.AppLock
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileNotFoundException

/**
 * Shows the agent's workspace in the system Files app and in other apps' file pickers, so the user
 * can open, add and edit the same files the agent works on. Document IDs are workspace-relative
 * paths; deletes go to the workspace trash like the agent's own deletes. The rules for what another
 * app may name, create, rename and write are in [WorkspaceDocuments].
 *
 * Lock Locus covers it (docs/design/app-lock.md, "The workspace in other apps"; #541): while Locus would
 * ask for the unlock, every caller gets no root and can't list, open or change anything, except Locus
 * itself and an app holding a grant for that very document (Open with, Share, one file picked earlier),
 * which is how Locus's own Open with still works with "Lock after: Now". A grant on the whole workspace
 * (a folder picked with "use this folder") doesn't count: it would open everything.
 */
class WorkspaceDocumentsProvider : DocumentsProvider() {

    private lateinit var workspace: Workspace
    private lateinit var documents: WorkspaceDocuments

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        workspace = Workspace(File(ctx.filesDir, "workspace"), File(ctx.filesDir, "workspace-trash"))
        documents = WorkspaceDocuments(workspace)
        return true
    }

    /**
     * Locked, and the caller is neither Locus nor an app with a grant on [documentId]'s own URI
     * ([WorkspaceLockGate]). A tree grant is on another URI, so it doesn't count; the system's document
     * UI holds no grant either.
     */
    private fun refused(documentId: String?): Boolean {
        val ctx = context ?: return true
        val own = android.os.Binder.getCallingPid() == android.os.Process.myPid()
        // The system's document UI holds the provider's own permission; whatever it holds besides, it's browsing.
        val browsing = ctx.checkCallingPermission(android.Manifest.permission.MANAGE_DOCUMENTS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val granted = documentId != null && ctx.checkCallingUriPermission(
            android.provider.DocumentsContract.buildDocumentUri(authority(), documentId),
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return WorkspaceLockGate.refuses(own = own, browsing = browsing, granted = granted) {
            val lock = EntryPointAccessors.fromApplication(ctx.applicationContext, LockEntryPoint::class.java).appLock()
            // The settings are read once per process, in a moment; until then it counts as locked.
            runBlocking { withTimeoutOrNull(WorkspaceLockGate.LOAD_MS) { lock.lockedNow() } } ?: true
        }
    }

    private fun checkOpen(documentId: String?) {
        if (refused(documentId)) throw FileNotFoundException(WorkspaceLockGate.MESSAGE)
    }

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: ROOT_COLUMNS).apply {
        if (refused(null)) return@apply
        newRow().apply {
            add(Root.COLUMN_ROOT_ID, ROOT_ID)
            add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC)
            add(Root.COLUMN_TITLE, "Locus workspace")
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY)
            add(Root.COLUMN_ICON, context!!.applicationInfo.icon)
            add(Root.COLUMN_AVAILABLE_BYTES, workspace.root.freeSpace)
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        checkOpen(documentId)
        return MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply { addFile(this, documentId, fileFor(documentId)) }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        checkOpen(parentDocumentId)
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        fileFor(parentDocumentId).listFiles().orEmpty().forEach { addFile(cursor, idFor(it), it) }
        cursor.setNotificationUri(context!!.contentResolver, android.provider.DocumentsContract.buildChildDocumentsUri(authority(), parentDocumentId))
        return cursor
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        checkOpen(documentId)
        return ParcelFileDescriptor.open(documents.beforeOpen(documentId, mode), ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        checkOpen(parentDocumentId)
        val target = documents.create(parentDocumentId, mimeType == Document.MIME_TYPE_DIR, displayName)
        notifyChildren(parentDocumentId)
        return idFor(target)
    }

    override fun deleteDocument(documentId: String) {
        checkOpen(documentId)
        notifyChildren(idFor(documents.delete(documentId)))
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        checkOpen(documentId)
        val target = documents.rename(documentId, displayName)
        notifyChildren(idFor(target.parentFile ?: workspace.root))
        return idFor(target)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        !refused(documentId) && documents.isChild(parentDocumentId, documentId)

    override fun getDocumentType(documentId: String): String {
        // getType needs no permission at all, so while locked it mustn't say what's there.
        checkOpen(documentId)
        return mimeType(fileFor(documentId))
    }

    private fun fileFor(documentId: String): File = documents.fileFor(documentId)

    private fun idFor(file: File): String = documents.idFor(file)

    private fun addFile(cursor: MatrixCursor, id: String, file: File) {
        var flags = Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        flags = if (file.isDirectory) flags or Document.FLAG_DIR_SUPPORTS_CREATE else flags or Document.FLAG_SUPPORTS_WRITE
        // Shown and readable, without offering what WorkspaceDocuments refuses.
        if (documents.protects(file)) flags = 0
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, id)
            add(Document.COLUMN_DISPLAY_NAME, if (id == ROOT_DOC) "Locus workspace" else file.name)
            add(Document.COLUMN_SIZE, if (file.isFile) file.length() else null)
            add(Document.COLUMN_MIME_TYPE, mimeType(file))
            add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            add(Document.COLUMN_FLAGS, if (id == ROOT_DOC) Document.FLAG_DIR_SUPPORTS_CREATE else flags)
        }
    }

    private fun mimeType(file: File): String = if (file.isDirectory) {
        Document.MIME_TYPE_DIR
    } else {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
    }

    private fun authority() = "${context!!.packageName}.workspace"

    private fun notifyChildren(parentId: String) {
        context?.contentResolver?.notifyChange(android.provider.DocumentsContract.buildChildDocumentsUri(authority(), parentId), null)
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface LockEntryPoint {
        fun appLock(): AppLock
    }

    companion object {
        /**
         * Tells the system's document UI to look again whenever the lock or Locus's place on screen
         * changes, so a Files window left open on the workspace loses it as Locus locks. Call once from
         * Application.onCreate.
         */
        fun followLock(context: android.content.Context, lock: AppLock, scope: kotlinx.coroutines.CoroutineScope) {
            val roots = android.provider.DocumentsContract.buildRootsUri("${context.packageName}.workspace")
            val children = android.provider.DocumentsContract.buildChildDocumentsUri("${context.packageName}.workspace", ROOT_DOC)
            scope.launch {
                lock.status.collect {
                    runCatching {
                        context.contentResolver.notifyChange(roots, null)
                        context.contentResolver.notifyChange(children, null)
                    }
                }
            }
        }

        private const val ROOT_ID = "workspace"
        private const val ROOT_DOC = WorkspaceDocuments.ROOT_DOC
        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES,
        )
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )
    }
}

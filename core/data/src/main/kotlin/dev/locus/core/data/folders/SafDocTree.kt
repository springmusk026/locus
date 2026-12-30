package dev.locus.core.data.folders

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import dev.locus.core.agent.tools.DocEntry
import dev.locus.core.agent.tools.DocTree
import dev.locus.core.agent.tools.DocTreeException
import dev.locus.core.agent.tools.DocTreeException.Problem
import dev.locus.core.agent.tools.StopSignal
import java.io.FileNotFoundException
import java.io.InputStream

/**
 * A connected folder's tree through the Storage Access Framework (docs/design/connected-folders.md).
 * Every document is found by listing its parent's children with one `DocumentsContract` query per
 * folder (not `DocumentFile`, which asks the provider again for each child's name and type), starting
 * from the granted tree's own document, so nothing outside the grant can be reached. Document ids
 * found on the way are kept for [ID_TTL_MS] and dropped on every change.
 */
class SafDocTree(
    private val resolver: ContentResolver,
    private val treeUri: Uri,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Waits so many milliseconds; false when the call was stopped meanwhile. */
    private val pause: (Long) -> Boolean = StopSignal::pause,
) : DocTree {
    private class Child(val id: String, val entry: DocEntry, val mime: String?)

    /** One listing of a folder; [missing] says why it may not have everything, or is null when it does. */
    private class Page(val children: List<Child>, val missing: DocTreeException?)

    /** A document found by its path, at [at]. */
    private class Known(val at: Long, val id: String, val isDirectory: Boolean)

    /** The provider answered while it is still loading: asking again a little later can give the rest. */
    private class StillLoading : DocTreeException(Problem.FAILED, "the storage app is still loading this folder; try again in a moment")

    private val rootId: String by lazy {
        try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (e: IllegalArgumentException) {
            throw DocTreeException(Problem.GONE, "the saved folder address isn't a folder tree")
        }
    }

    /** Documents by path, from the listings of the last [ID_TTL_MS]. */
    private val ids = HashMap<String, Known>()

    /** When a folder was still loading after [LOADING_WAIT_MS]: for a while then, no other one is waited for. */
    @Volatile private var gaveUpAt: Long? = null

    private fun docUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)

    override fun root(): DocEntry = top { guard { query(docUri(rootId))?.entry ?: throw DocTreeException(Problem.GONE, "the folder is gone") } }

    override fun list(path: List<String>): List<DocEntry> = entries(path, all = false)

    override fun listAll(path: List<String>): List<DocEntry> {
        var waited = if (gaveUpAt?.let { clock() - it in 0 until LOADING_AGAIN_MS } == true) LOADING_WAIT_MS else 0
        while (true) {
            try {
                return entries(path, all = true)
            } catch (e: StillLoading) {
                // Outside the lock, so that others can list meanwhile.
                if (waited >= LOADING_WAIT_MS || !pause(LOADING_STEP_MS)) throw e
                waited += LOADING_STEP_MS
                if (waited >= LOADING_WAIT_MS) gaveUpAt = clock()
            }
        }
    }

    private fun entries(path: List<String>, all: Boolean): List<DocEntry> {
        if (path.isEmpty()) return top { guard { read(path, all) } }
        return guard { read(path, all) }
    }

    private fun read(path: List<String>, all: Boolean): List<DocEntry> {
        val page = children(path, idOf(path, directory = true))
        if (all && page.missing != null) throw page.missing
        return page.children.map { it.entry }
    }

    override fun forget(path: List<String>): Unit = synchronized(this) {
        val key = path.joinToString("/")
        if (key.isEmpty()) ids.clear() else ids.keys.removeAll { it == key || it.startsWith("$key/") }
    }

    /** Document ids are only comparable within one provider; it answers for a document only when that is in the granted tree. */
    override fun mayHold(other: DocTree): Boolean {
        return try {
            holdsTop(other) == true
        } catch (_: DocTreeException) {
            // No such folder any more: the move or copy itself says so.
            false
        } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: RuntimeException) {
            // It didn't answer the question: treated as if one were in the other.
            true
        }
    }

    override fun holds(other: DocTree): Boolean? = runCatching { holdsTop(other) }.getOrNull()

    /** Whether [other]'s top is in this tree; null when the storage app gives no answer. Failures other than its refusal are thrown. */
    private fun holdsTop(other: DocTree): Boolean? {
        if (other !is SafDocTree || other.treeUri.authority != treeUri.authority) return false
        return try {
            val found = other.rootId == rootId || resolver.query(docUri(other.rootId), PROJECTION, null, null, null)?.use { it.moveToFirst() } == true
            // It refuses a document outside the tree; nothing, or an empty listing, says neither.
            if (found) true else null
        } catch (_: SecurityException) {
            false
        }
    }

    /** At the tree's top, "not found" means the granted folder itself is gone. */
    private inline fun <T> top(block: () -> T): T = try {
        block()
    } catch (e: DocTreeException) {
        throw if (e.problem == Problem.NOT_FOUND) DocTreeException(Problem.GONE, e.message.orEmpty()) else e
    }

    override fun open(path: List<String>): InputStream = guard {
        resolver.openInputStream(docUri(idOf(path))) ?: throw DocTreeException(Problem.FAILED, "the storage app returned nothing")
    }

    override fun write(path: List<String>, content: InputStream): Unit = guard {
        val uri = docUri(idOf(path))
        // "wt" truncates; some providers only know "w" (which, for a few, doesn't truncate: the file is
        // rewritten from the start and the old tail is cut by writing the whole length).
        val truncating = try {
            resolver.openOutputStream(uri, "wt")
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: FileNotFoundException) {
            if (e.message?.contains("mode", ignoreCase = true) == true) null else throw e
        }
        val out = truncating ?: resolver.openOutputStream(uri, "w")
            ?: throw DocTreeException(Problem.FAILED, "the storage app wouldn't open the file for writing")
        out.use { content.copyTo(it) }
    }

    override fun createFile(parent: List<String>, name: String): String = guard {
        val ext = name.substringAfterLast('.', "").lowercase()
        // A MIME type that matches the extension, or octet-stream: providers add an extension for a type that doesn't match.
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        create(parent, name, mime)
    }

    override fun createDirectory(parent: List<String>, name: String): String = guard { create(parent, name, Document.MIME_TYPE_DIR) }

    private fun create(parent: List<String>, name: String, mime: String): String {
        val parentId = idOf(parent, directory = true)
        val uri = DocumentsContract.createDocument(resolver, docUri(parentId), mime, name)
            ?: throw DocTreeException(Problem.REJECTED, "it couldn't create '$name' (the storage may be full or read-only)")
        ids.clear()
        return query(uri)?.entry?.name ?: name
    }

    override fun delete(path: List<String>) = guard {
        if (path.isEmpty()) throw DocTreeException(Problem.REJECTED, "the connected folder itself can't be deleted")
        val ok = DocumentsContract.deleteDocument(resolver, docUri(idOf(path)))
        ids.clear()
        if (!ok) throw DocTreeException(Problem.REJECTED, "it didn't delete it")
    }

    override fun rename(path: List<String>, newName: String): String = guard {
        if (path.isEmpty()) throw DocTreeException(Problem.REJECTED, "the connected folder itself can't be renamed")
        val old = docUri(idOf(path))
        // The provider may give the document a new id (ExternalStorageProvider's ids are paths); null means it kept it.
        val renamed = DocumentsContract.renameDocument(resolver, old, newName) ?: old
        ids.clear()
        query(renamed)?.entry?.name ?: newName
    }

    override fun uriOf(path: List<String>): String = guard { docUri(idOf(path)).toString() }

    // ---- Lookups

    /** The document id at [path], walking from the tree's top by name. */
    private fun idOf(path: List<String>, directory: Boolean = false): String {
        var id = rootId
        val now = clock()
        for (i in path.indices) {
            val key = path.subList(0, i + 1).joinToString("/")
            val found = ids[key]?.takeIf { now - it.at in 0 until ID_TTL_MS } ?: find(path.subList(0, i), id, path[i])
            if (i < path.lastIndex && !found.isDirectory) throw DocTreeException(Problem.NOT_FOUND, "'$key' is a file, not a folder")
            id = found.id
        }
        if (directory && path.isNotEmpty() && query(docUri(id))?.entry?.isDirectory == false) {
            throw DocTreeException(Problem.NOT_FOUND, "'${path.joinToString("/")}' is a file, not a folder")
        }
        return id
    }

    /** [name] in the folder at [parent], [parentId]; it is only said to be missing when the listing has everything. */
    private fun find(parent: List<String>, parentId: String, name: String): Known {
        val page = children(parent, parentId)
        val child = page.children.firstOrNull { it.entry.name == name }
            ?: throw page.missing ?: DocTreeException(Problem.NOT_FOUND, "'${(parent + name).joinToString("/")}' isn't there")
        return Known(clock(), child.id, child.entry.isDirectory)
    }

    /** The items of the folder at [path], [parentId]; their ids are kept, so that finding each of them doesn't list it again. */
    private fun children(path: List<String>, parentId: String): Page {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val cursor = resolver.query(uri, PROJECTION, null, null, null)
            ?: throw DocTreeException(Problem.GONE, "the storage app returned no listing")
        return cursor.use { c ->
            val found = buildList { while (c.moveToNext()) read(c)?.let(::add) }
            remember(path, found)
            Page(found, missing(c, found.size))
        }
    }

    private fun remember(path: List<String>, found: List<Child>) {
        if (ids.size + found.size > MAX_IDS) ids.clear()
        if (found.size > MAX_IDS) return
        val now = clock()
        val folder = path.joinToString("") { "$it/" }
        // Two of one name can't be told apart: neither is kept.
        found.groupBy { it.entry.name }.forEach { (name, same) ->
            if (same.size == 1) ids[folder + name] = Known(now, same[0].id, same[0].entry.isDirectory) else ids.remove(folder + name)
        }
    }

    /** Why [c], of which [found] items could be read, may not have all of its folder's items; null when it does. */
    private fun missing(c: Cursor, found: Int): DocTreeException? = when {
        c.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true -> StillLoading()
        c.extras?.getString(DocumentsContract.EXTRA_ERROR) != null ->
            DocTreeException(Problem.FAILED, "the storage app couldn't list all of this folder (${c.extras.getString(DocumentsContract.EXTRA_ERROR)})")
        found < c.count -> DocTreeException(Problem.FAILED, "the storage app lists an item there without a name")
        else -> null
    }

    private fun query(uri: Uri): Child? =
        resolver.query(uri, PROJECTION, null, null, null)?.use { c -> if (c.moveToFirst()) read(c) else null }

    private fun read(c: Cursor): Child? {
        val id = c.getString(0) ?: return null
        val name = c.getString(1) ?: return null
        val mime = c.getString(2)
        val flags = if (c.isNull(5)) 0 else c.getInt(5)
        val dir = mime == Document.MIME_TYPE_DIR
        return Child(
            id,
            DocEntry(
                name = name,
                isDirectory = dir,
                size = if (c.isNull(3)) 0 else c.getLong(3),
                modified = if (c.isNull(4)) 0 else c.getLong(4),
                canWrite = flags and Document.FLAG_SUPPORTS_WRITE != 0,
                canDelete = flags and Document.FLAG_SUPPORTS_DELETE != 0,
                canRename = flags and Document.FLAG_SUPPORTS_RENAME != 0,
                canCreate = flags and Document.FLAG_DIR_SUPPORTS_CREATE != 0,
            ),
            mime,
        )
    }

    /** Turns what providers throw into [DocTreeException]s the file layer can explain. */
    private inline fun <T> guard(block: () -> T): T = try {
        synchronized(this) { block() }
    } catch (e: DocTreeException) {
        throw e
    } catch (e: SecurityException) {
        throw DocTreeException(Problem.PERMISSION_LOST, e.message.orEmpty())
    } catch (e: FileNotFoundException) {
        throw DocTreeException(Problem.NOT_FOUND, e.message.orEmpty())
    } catch (e: UnsupportedOperationException) {
        throw DocTreeException(Problem.UNSUPPORTED, e.message.orEmpty())
    } catch (e: IllegalStateException) {
        throw DocTreeException(Problem.REJECTED, e.message.orEmpty())
    } catch (e: IllegalArgumentException) {
        throw DocTreeException(Problem.GONE, e.message.orEmpty())
    } catch (e: java.io.IOException) {
        throw DocTreeException(Problem.FAILED, e.message.orEmpty())
    }

    private companion object {
        const val ID_TTL_MS = 3_000L
        const val MAX_IDS = 10_000

        /** How long a folder that is still loading is asked for again before it is refused. */
        const val LOADING_WAIT_MS = 4_000L
        const val LOADING_STEP_MS = 250L
        const val LOADING_AGAIN_MS = 30_000L
        val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
        )
    }
}

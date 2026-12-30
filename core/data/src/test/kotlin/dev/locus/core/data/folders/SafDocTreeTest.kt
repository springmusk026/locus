package dev.locus.core.data.folders

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.ConnectedFolderSource
import dev.locus.core.agent.tools.DocTree
import dev.locus.core.agent.tools.DocTreeException
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.ConnectedFolder
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** [SafDocTree] against a small storage app of its own, whose document ids are paths. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class SafDocTreeTest {
    private val disk: File = Files.createTempDirectory("saf").toFile().canonicalFile
    private val provider = Robolectric.buildContentProvider(Front::class.java).create(AUTHORITY).get().storage.also { it.disk = disk }

    private var now = 1_000_000L
    private var pauses = 0
    private var onPause: () -> Boolean = { true }

    private fun tree(id: String) = SafDocTree(
        RuntimeEnvironment.getApplication().contentResolver, DocumentsContract.buildTreeDocumentUri(AUTHORITY, id), { now },
        pause = { pauses++; onPause() },
    )

    private val docs = tree("docs")

    init {
        File(disk, "docs/sub").mkdirs()
        File(disk, "docs2").mkdirs()
        File(disk, "docs/a.md").writeText("a")
    }

    @After
    fun cleanup() {
        disk.deleteRecursively()
    }

    @Test
    fun `a file is streamed to the storage app and read back`() {
        val large = ByteArray(300_000) { (it % 251).toByte() }
        assertEquals("film.bin", docs.createFile(listOf("sub"), "film.bin"))
        docs.write(listOf("sub", "film.bin"), large.inputStream())
        assertContentEquals(large, File(disk, "docs/sub/film.bin").readBytes())
        assertContentEquals(large, docs.open(listOf("sub", "film.bin")).use { it.readBytes() })
        assertEquals(300_000, docs.list(listOf("sub")).single().size)

        docs.write(listOf("sub", "film.bin"), "short".byteInputStream())
        assertEquals("short", File(disk, "docs/sub/film.bin").readText())
    }

    @Test
    fun `an error of what is written isn't given as the storage app's`() {
        val source = object : InputStream() {
            override fun read(): Int = throw ToolException("Couldn't read 'b.md'.")
        }
        assertEquals("Couldn't read 'b.md'.", assertFailsWith<ToolException> { docs.write(listOf("a.md"), source) }.message)
    }

    @Test
    fun `a listing that isn't whole is shown, and refused where all of it counts`() {
        fun refused(why: String) {
            assertEquals(setOf("a.md", "sub"), docs.list(emptyList()).map { it.name }.toSet())
            val error = assertFailsWith<DocTreeException> { docs.listAll(emptyList()) }
            assertTrue(why in error.message.orEmpty(), error.message)
            // Nor is something said to be missing because of it.
            assertEquals(DocTreeException.Problem.FAILED, assertFailsWith<DocTreeException> { docs.open(listOf("b.md")) }.problem)
        }
        assertEquals(2, docs.listAll(emptyList()).size)
        assertEquals(DocTreeException.Problem.NOT_FOUND, assertFailsWith<DocTreeException> { docs.open(listOf("b.md")) }.problem)
        provider.says = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
        refused("still loading")
        provider.says = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "no network") }
        refused("no network")
        provider.says = Bundle.EMPTY
        for (row in listOf(arrayOf<Any?>("docs/x", null), arrayOf<Any?>(null, "x"))) {
            provider.unreadable = row
            refused("without a name")
        }
    }

    @Test
    fun `a folder that is still loading is asked for again, for a few seconds and until a stop`() {
        val loading = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
        provider.says = loading
        onPause = {
            if (pauses == 3) provider.says = Bundle.EMPTY
            true
        }
        assertEquals(2 to 3, docs.listAll(emptyList()).size to pauses)

        provider.says = loading
        pauses = 0
        onPause = { false }
        assertFailsWith<DocTreeException> { docs.listAll(emptyList()) }
        assertEquals(1, pauses)

        pauses = 0
        onPause = { true }
        assertFailsWith<DocTreeException> { docs.listAll(emptyList()) }
        assertEquals(16, pauses)
        // Not again right away, for the next folder of the same storage app.
        assertFailsWith<DocTreeException> { docs.listAll(listOf("sub")) }
        assertEquals(16, pauses)
        now += 60_000
        assertFailsWith<DocTreeException> { docs.listAll(emptyList()) }
        assertEquals(32, pauses)
    }

    @Test
    fun `a folder of many files is deleted with a few listings`() {
        repeat(200) { File(disk, "docs/sub/$it.md").writeText("$it") }
        val folder = ConnectedFolder("v1", "vault", "content://tree/docs")
        val source = object : ConnectedFolderSource {
            override fun folders() = listOf(folder)
            override fun tree(folder: ConnectedFolder): DocTree = docs
        }
        val ws = Workspace(File(disk, "workspace"), File(disk, "trash"), clock = { now }, connectedFolders = source)
        val c = ws.connected!!
        val entry = c.trash(c.target("folders/vault/sub")!!, TrashEntry.Reason.DELETED)
        assertEquals(200, ws.trashPayload(entry.id)!!.list()!!.size)
        assertFalse(File(disk, "docs/sub").exists())
        assertTrue(provider.listings < 20, "${provider.listings} listings")
    }

    @Test
    fun `a file is found anew after its folder is forgotten, and one of two of a name isn't kept`() {
        docs.list(emptyList())
        val before = provider.listings
        docs.open(listOf("a.md")).close()
        assertEquals(before, provider.listings)
        docs.forget(emptyList())
        docs.open(listOf("a.md")).close()
        assertEquals(before + 1, provider.listings)
        provider.unreadable = arrayOf("docs/a.md", "a.md")
        docs.list(emptyList())
        docs.open(listOf("a.md")).close()
        assertEquals(before + 3, provider.listings)
    }

    @Test
    fun `a folder inside another connected one is told from its neighbours`() {
        assertTrue(docs.mayHold(tree("docs/sub")) && docs.mayHold(tree("docs")))
        assertFalse(tree("docs/sub").mayHold(docs))
        assertFalse(docs.mayHold(tree("docs2")) || tree("docs2").mayHold(docs))
        provider.answers = false
        assertTrue(docs.mayHold(tree("docs2")), "a storage app that can't say")
        assertEquals(null, docs.holds(tree("docs2")))
        provider.answers = true
        assertEquals(listOf(true, false), listOf("docs/sub", "docs2").map { docs.holds(tree(it)) })
        // Nothing at all is no answer either.
        provider.empty = true
        assertEquals(null, docs.holds(tree("docs/sub")))
    }

    /** Hands calls on to [storage]: Robolectric's resolver queries in an older form, which the platform's DocumentsProvider refuses. */
    class Front : ContentProvider() {
        val storage = Storage()

        override fun onCreate(): Boolean {
            storage.attachInfo(
                context,
                ProviderInfo().apply {
                    authority = AUTHORITY
                    exported = true
                    grantUriPermissions = true
                    readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
                    writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
                },
            )
            return true
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? =
            storage.query(uri, projection, null as Bundle?, null)

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = storage.call(method, arg, extras)
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = storage.openFile(uri, mode)
        override fun getType(uri: Uri): String? = storage.getType(uri)
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    class Storage : DocumentsProvider() {
        lateinit var disk: File
        var says: Bundle = Bundle.EMPTY

        var listings = 0

        /** The id and name of a row added to each listing. */
        var unreadable: Array<Any?>? = null
        var answers = true

        /** Whether a question about one document gets a listing with nothing in it. */
        var empty = false

        override fun onCreate() = true

        override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(COLUMNS)
        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = MatrixCursor(COLUMNS).apply { if (!empty) add(documentId) }

        override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
            MatrixCursor(COLUMNS).apply {
                listings++
                File(disk, parentDocumentId).list().orEmpty().forEach { add("$parentDocumentId/$it") }
                unreadable?.let { addRow(arrayOf(*it, "text/plain", 1L, 1L, 0)) }
                extras = says
            }

        private fun MatrixCursor.add(id: String) {
            val file = File(disk, id)
            if (!file.exists()) throw java.io.FileNotFoundException(id)
            val flags = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_DIR_SUPPORTS_CREATE
            addRow(arrayOf<Any?>(id, file.name, if (file.isDirectory) Document.MIME_TYPE_DIR else "text/plain", file.length(), file.lastModified(), flags))
        }

        override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
            require(answers) { "can't tell" }
            return documentId.startsWith("$parentDocumentId/")
        }

        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
            File(disk, "$parentDocumentId/$displayName").createNewFile()
            return "$parentDocumentId/$displayName"
        }

        override fun deleteDocument(documentId: String) {
            File(disk, documentId).deleteRecursively()
        }

        override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
            ParcelFileDescriptor.open(File(disk, documentId), ParcelFileDescriptor.parseMode(mode))
    }

    private companion object {
        const val AUTHORITY = "dev.locus.test.documents"
        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )
    }
}

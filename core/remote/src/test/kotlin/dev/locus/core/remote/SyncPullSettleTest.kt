package dev.locus.core.data.remote

import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A sync back cut off around applying a pull (#808): the next settle tells "not applied" from "applied and touched
 * since" by the phone's stamps recorded in the intent, and a conflict is told only once its copy is in the trash.
 */
class SyncPullSettleTest {
    @get:Rule val tmp = TemporaryFolder()

    private val workspace by lazy { tmp.newFolder("workspace") }
    private val project by lazy { File(workspace, "app").apply { mkdirs() } }
    private val machine = MemorySftp().apply { dirs += listOf("/home", "/home/u", ROOT) }
    private val store by lazy { SyncStore(File(tmp.root, "state/p.json")) }
    private val told = mutableListOf<String>()

    private fun sync(journal: SyncJournal) =
        RemoteSync(SftpFs(machine), project, ROOT, SyncRules(null), emptyList(), tmp.newFolder(), workspace, journal) { told += it }

    private fun phone(path: String) = File(project, path)

    /** b.txt agreed as "B1" on both sides, then changed on both: the machine's "B machine" is pulled over the phone's "B phone". */
    private fun conflict(): SyncState {
        phone("b.txt").writeText("B1")
        val state = runBlocking { store.save(sync(store.journal(store.load())).up(store.load()).first) }
        phone("b.txt").writeText("B phone")
        machine.put("$ROOT/b.txt", "B machine")
        return state
    }

    /** A down whose [apply] runs [inApply] and then dies; the store as it is on disk afterwards. */
    private fun cutInApply(state: SyncState, inApply: (File, File?) -> Unit): SyncState {
        runCatching {
            runBlocking {
                sync(store.journal(state)).down(state) { _, target, downloaded, _ ->
                    inApply(target, downloaded)
                    throw ProcessDeath()
                }
            }
        }
        return store.load()
    }

    @Test
    fun `cut after the backup but before the write is not applied, and no conflict is claimed`() {
        val loaded = cutInApply(conflict()) { _, _ -> }
        assertEquals(emptyList(), told, "the phone's copy wasn't replaced, so nothing is claimed to be in the trash")
        val settled = runBlocking { sync(store.journal(loaded)).settle(loaded) }
        assertEquals(emptyList(), told)
        assertEquals(RemoteSync.sha256("B1".byteInputStream()), settled.files.getValue("b.txt").hash, "still known as agreed")
    }

    @Test
    fun `cut after the write, the next settle agrees it and tells the conflict`() {
        val loaded = cutInApply(conflict()) { target, downloaded -> downloaded!!.copyTo(target, overwrite = true) }
        assertEquals(emptyList(), told)
        val settled = runBlocking { sync(store.journal(loaded)).settle(loaded) }
        assertEquals(listOf("b.txt"), told)
        assertEquals(RemoteSync.sha256("B machine".byteInputStream()), settled.files.getValue("b.txt").hash)
    }

    @Test
    fun `applied and then put back to the old content is forgotten, so the next sync keeps both and names it`() {
        val loaded = cutInApply(conflict()) { target, downloaded -> downloaded!!.copyTo(target, overwrite = true) }
        phone("b.txt").writeText("B phone")
        phone("b.txt").setLastModified(System.currentTimeMillis() + 5_000)
        val settled = runBlocking { sync(store.journal(loaded)).settle(loaded) }
        assertTrue("b.txt" !in settled.files, "the known entry goes")
        assertEquals(listOf("b.txt"), told, "the conflict's copy did go to the trash")

        val saved = store.save(settled)
        val (afterUp, up) = runBlocking { sync(store.journal(saved)).up(saved) }
        assertEquals(listOf("b.txt"), up.keptOnMachine)
        assertEquals("B machine", machine.text("$ROOT/b.txt"))
        val replaced = mutableListOf<String>()
        val (_, down) = runBlocking {
            sync(store.journal(afterUp)).down(afterUp) { _, target, downloaded, _ -> replaced += target.readText(); downloaded!!.copyTo(target, overwrite = true) }
        }
        assertEquals(listOf("b.txt"), down.conflicts)
        assertEquals(listOf("B phone"), replaced, "the phone's version is handed over for the trash")
    }

    @Test
    fun `an edit made while the machine's version is being put in place is named as a conflict`() {
        phone("b.txt").writeText("B1")
        val state = runBlocking { store.save(sync(store.journal(store.load())).up(store.load()).first) }
        machine.put("$ROOT/b.txt", "B machine")
        // The phone's copy was compared as unchanged; the edit lands right after.
        var edited = false
        val editing = object : SyncJournal by store.journal(state) {
            override fun intents(batch: Map<String, SyncState.Pending>, durable: Boolean) {
                if (!edited) phone("b.txt").writeText("B edited meanwhile")
                edited = true
            }
        }
        val replaced = mutableListOf<String>()
        val (_, report) = runBlocking {
            sync(editing).down(state) { _, target, downloaded, _ -> replaced += target.readText(); downloaded!!.copyTo(target, overwrite = true) }
        }
        assertTrue(edited)
        assertEquals(listOf("B edited meanwhile"), replaced)
        assertEquals(listOf("b.txt"), report.conflicts)
        assertEquals(listOf("b.txt"), told)
    }

    /** An `apply` as the app's: a copy for the trash, a last look, then the change. The edit lands during the copy. */
    private fun editedDuringTheCopy(state: SyncState, trash: MutableList<String>, edit: () -> Unit): SyncReport {
        var pending: (() -> Unit)? = edit
        val sync = sync(store.journal(state))
        val (after, report) = runBlocking {
            sync.down(state) { _, target, downloaded, _ ->
                val copy = target.readText()
                pending?.invoke()
                pending = null
                sync.compared.check(target)
                trash += copy
                if (downloaded == null) target.delete() else downloaded.copyTo(target, overwrite = true)
            }
        }
        store.save(after)
        return report
    }

    private fun agreedB(): SyncState {
        phone("b.txt").writeText("B1")
        return runBlocking { store.save(sync(store.journal(store.load())).up(store.load()).first) }
    }

    @Test
    fun `an edit made while the phone's copy goes to the trash is kept there and named`() {
        val state = agreedB()
        machine.put("$ROOT/b.txt", "B machine")
        val trash = mutableListOf<String>()
        val report = editedDuringTheCopy(state, trash) { phone("b.txt").writeText("B edited meanwhile") }
        assertEquals(listOf("B edited meanwhile"), trash)
        assertEquals("B machine", phone("b.txt").readText())
        assertEquals(listOf("b.txt"), report.conflicts)
        assertEquals(listOf("b.txt"), told)
    }

    @Test
    fun `a file edited as the sync back deletes it stays, is named, and goes to the machine again`() {
        val state = agreedB()
        machine.files.remove("$ROOT/b.txt")
        val trash = mutableListOf<String>()
        val report = editedDuringTheCopy(state, trash) { phone("b.txt").writeText("B edited meanwhile") }
        assertEquals(emptyList(), trash)
        assertEquals("B edited meanwhile", phone("b.txt").readText())
        assertEquals(listOf("b.txt"), report.deletedThere)
        runBlocking { sync(store.journal(store.load())).up(store.load()) }
        assertEquals("B edited meanwhile", machine.text("$ROOT/b.txt"))
    }

    @Test
    fun `an edit made right after the machine's version was written is sent at the next sync`() {
        val state = agreedB()
        machine.put("$ROOT/b.txt", "B machine")
        val (after, _) = runBlocking {
            sync(store.journal(state)).down(state) { _, target, downloaded, _ ->
                downloaded!!.copyTo(target, overwrite = true)
                target.writeText("B edited after")
            }
        }
        val saved = store.save(after)
        val (_, up) = runBlocking { sync(store.journal(saved)).up(saved) }
        assertEquals(1, up.uploaded)
        assertEquals("B edited after", machine.text("$ROOT/b.txt"))
    }

    private companion object {
        const val ROOT = "/home/u/app"
    }
}

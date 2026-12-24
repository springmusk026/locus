package dev.locus.core.data.remote

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A sync cut off at every operation (each SFTP request, and each change applied on the phone), by a dropped
 * connection, a cancel or process death, then retried (#808). The real [RemoteSync], [SftpFs] and [SyncStore] against
 * an in-memory machine ([MemorySftp]). "Process death" drops every object and reloads the store from disk as it was at
 * that moment, every other time with a torn last journal line.
 */
class InterruptedSyncTest {
    @get:Rule val tmp = TemporaryFolder()

    private var worlds = 0

    /** Thousands of syncs here: the folder syncs, which only matter for power loss (SyncDurabilityTest), are left out. */
    private val realDirSync = AtomicFiles.dirSync

    @Before
    fun noFolderSync() {
        AtomicFiles.dirSync = {}
    }

    @After
    fun folderSync() {
        AtomicFiles.dirSync = realDirSync
    }

    /**
     * One phone and one machine, synced once: by default a.txt, b.txt, d.txt, g.txt and old.txt on both. [base] gives
     * other files, and [ignoreCase] a machine whose disk ignores case.
     */
    private inner class World(base: Map<String, String> = BASE, ignoreCase: Boolean = false) {
        val dir: File = tmp.newFolder("w${worlds++}")
        val workspace = File(dir, "workspace").apply { mkdirs() }
        val project = File(workspace, "app").apply { mkdirs() }
        val tmpParent = File(dir, "cache")
        val stateFile = File(dir, "state/p.json")
        val machine = MemorySftp().apply {
            dirs += listOf("/home", "/home/u", ROOT)
            this.ignoreCase = ignoreCase
        }

        /** What the phone had at a path when a pulled change replaced or deleted it: the workspace trash. */
        val trash = mutableListOf<String>()
        var commandRan = false
        var ignore: String? = null
        var command: (MemorySftp) -> Unit = {}
        private var clock = 1_000_000L

        fun write(path: String, text: String) = File(project, path).apply { parentFile.mkdirs(); writeText(text); setLastModified(clock++ * 1000) }

        fun delete(path: String) = File(project, path).delete()

        /** Renames on the phone, through another name: one that differs only in case works on a folder ignoring case too. */
        fun rename(from: String, to: String) = check(File(project, from).renameTo(File(project, "$to~")) && File(project, "$to~").renameTo(File(project, to)))

        fun phone() = project.walkTopDown().filter { it.isFile }.associate { it.relativeTo(project).path to it.readText() }

        val apply = { _: String, target: File, downloaded: File?, _: PulledChange.Kind ->
            machine.phoneOp {
                if (target.isFile) trash += target.readText()
                if (downloaded == null) target.delete() else { target.parentFile.mkdirs(); downloaded.copyTo(target, overwrite = true) }
                Unit
            }
        }

        suspend fun run(): Pair<SyncReport, SyncReport> {
            val store = SyncStore(stateFile)
            val fs = SftpFs(machine)
            val state = store.load()
            val (afterUp, up) = sync(fs, store.journal(state)).up(state)
            val saved = store.save(afterUp)
            if (!commandRan) {
                command(machine)
                commandRan = true
            }
            val (afterDown, down) = sync(fs, store.journal(saved)).down(saved, apply)
            store.save(afterDown)
            return up to down
        }

        fun sync(fs: RemoteFs, journal: SyncJournal) = RemoteSync(fs, project, ROOT, SyncRules(ignore), emptyList(), tmpParent, workspace, journal)

        /** A run cut off by [trap]; the store on disk is what it was when the process died, torn every other time. */
        fun interrupted(trap: MemorySftp.Trap) = runBlocking {
            val files = listOf(stateFile, SyncStore(stateFile).journalFile)
            var disk: List<ByteArray?>? = null
            machine.ops = 0
            machine.trap = trap
            machine.onDeath = { disk = files.map { if (it.isFile) it.readBytes() else null } }
            supervisorScope {
                val job = async { run() }
                machine.job = job
                val e = runCatching { job.await() }.exceptionOrNull()
                if (e != null && !e.isInterruption()) throw AssertionError("unexpected failure at $trap", e)
            }
            disk?.let { saved ->
                files.zip(saved).forEach { (f, bytes) -> if (bytes == null) f.delete() else f.writeBytes(bytes) }
                if (trap.at % 2 == 1 && files[1].isFile) files[1].appendText("{\"op\":\"agreed\",\"pa")
            }
            machine.reconnect()
        }

        fun retry() = runBlocking { run() }

        /** A retry that starts with a sync back alone (as linux_service_log does), then a whole run. Returns the files named as conflicts. */
        fun retryDownFirst() = runBlocking {
            val store = SyncStore(stateFile)
            val state = store.load()
            val (after, down) = sync(SftpFs(machine), store.journal(state)).down(state, apply)
            store.save(after)
            val (up, back) = run()
            down.conflicts + up.changedOnBoth + back.conflicts
        }

        init {
            for ((p, t) in base) write(p, t)
            runBlocking { run() }
            commandRan = false
        }
    }

    private class Scenario(
        val name: String,
        val change: World.() -> Unit,
        val edit: World.() -> Unit,
        /** The files on both sides at the end, with and without the edit. */
        val withEdit: Map<String, String>,
        val withoutEdit: Map<String, String>,
        val command: (MemorySftp) -> Unit = {},
        /** The files both sides start with, and whether the machine's disk ignores case. */
        val base: Map<String, String> = BASE,
        val ignoreCase: Boolean = false,
    ) {
        fun world(make: (Map<String, String>, Boolean) -> World) = make(base, ignoreCase)
    }

    private val upload = Scenario(
        "upload",
        change = { write("a.txt", "A2 phone"); write("n1.txt", "N1"); write("n2/x.txt", "N2") },
        edit = { write("a.txt", "EDIT a, longer"); write("n1.txt", "EDIT n1") },
        withEdit = BASE + mapOf("a.txt" to "EDIT a, longer", "n1.txt" to "EDIT n1", "n2/x.txt" to "N2"),
        withoutEdit = BASE + mapOf("a.txt" to "A2 phone", "n1.txt" to "N1", "n2/x.txt" to "N2"),
    )

    private val scenarios = listOf(
        upload,
        Scenario(
            "phone delete",
            change = { delete("g.txt") },
            edit = { write("g.txt", "EDIT g, put back") },
            withEdit = BASE + ("g.txt" to "EDIT g, put back"),
            withoutEdit = BASE - "g.txt",
        ),
        Scenario(
            "rename",
            change = { delete("old.txt"); write("renamed.txt", "O1") },
            edit = { write("renamed.txt", "EDIT renamed") },
            withEdit = BASE - "old.txt" + ("renamed.txt" to "EDIT renamed"),
            withoutEdit = BASE - "old.txt" + ("renamed.txt" to "O1"),
        ),
        Scenario(
            "case rename",
            change = { rename("Foo.kt", "foo.kt") },
            edit = { write("foo.kt", "EDIT foo, longer") },
            withEdit = mapOf("foo.kt" to "EDIT foo, longer"),
            withoutEdit = mapOf("foo.kt" to "F1"),
            base = mapOf("Foo.kt" to "F1"),
            ignoreCase = true,
        ),
        Scenario(
            "folder case rename",
            change = { rename("Src", "src") },
            edit = { write("src/a.kt", "EDIT a, longer") },
            withEdit = mapOf("src/a.kt" to "EDIT a, longer", "src/b.kt" to "B1"),
            withoutEdit = mapOf("src/a.kt" to "A1", "src/b.kt" to "B1"),
            base = mapOf("Src/a.kt" to "A1", "Src/b.kt" to "B1"),
            ignoreCase = true,
        ),
        Scenario(
            "file to folder",
            change = { delete("conf"); write("conf/app.yml", "Y1") },
            edit = { write("conf/app.yml", "EDIT y, longer") },
            withEdit = mapOf("conf/app.yml" to "EDIT y, longer"),
            withoutEdit = mapOf("conf/app.yml" to "Y1"),
            base = mapOf("conf" to "C1"),
        ),
        Scenario(
            "folder to file",
            change = { delete("lib/x.kt"); delete("lib/y.kt"); delete("lib"); write("lib", "L1") },
            edit = { write("lib", "EDIT lib, longer") },
            withEdit = mapOf("lib" to "EDIT lib, longer"),
            withoutEdit = mapOf("lib" to "L1"),
            base = mapOf("lib/x.kt" to "X1", "lib/y.kt" to "Y1"),
        ),
        Scenario(
            "file to folder in another case",
            change = { delete("Conf"); write("conf/app.yml", "Y1"); write("conf/b.yml", "Z1") },
            edit = { write("conf/app.yml", "EDIT y, longer") },
            withEdit = mapOf("conf/app.yml" to "EDIT y, longer", "conf/b.yml" to "Z1"),
            withoutEdit = mapOf("conf/app.yml" to "Y1", "conf/b.yml" to "Z1"),
            base = mapOf("Conf" to "C1"),
            ignoreCase = true,
        ),
        Scenario(
            "folder to file in another case",
            change = { delete("Lib/x.kt"); delete("Lib/y.kt"); delete("Lib"); write("lib", "L1") },
            edit = { write("lib", "EDIT lib, longer") },
            withEdit = mapOf("lib" to "EDIT lib, longer"),
            withoutEdit = mapOf("lib" to "L1"),
            base = mapOf("Lib/x.kt" to "X1", "Lib/y.kt" to "Y1"),
            ignoreCase = true,
        ),
        Scenario(
            "kinds changed on the machine",
            change = { write("a.txt", "A2") },
            edit = { write("a.txt", "EDIT a") },
            withEdit = mapOf("a.txt" to "EDIT a", "conf/app.yml" to "Y machine", "lib" to "L machine"),
            withoutEdit = mapOf("a.txt" to "A2", "conf/app.yml" to "Y machine", "lib" to "L machine"),
            command = { m ->
                m.files.remove("$ROOT/conf")
                m.put("$ROOT/conf/app.yml", "Y machine")
                m.files.remove("$ROOT/lib/x.kt")
                m.dirs.remove("$ROOT/lib")
                m.put("$ROOT/lib", "L machine")
            },
            base = mapOf("a.txt" to "A1", "conf" to "C1", "lib/x.kt" to "X1"),
        ),
        Scenario(
            "down",
            change = { write("a.txt", "A2") },
            edit = { write("a.txt", "EDIT a") },
            withEdit = BASE - "d.txt" + mapOf("a.txt" to "EDIT a", "b.txt" to "B machine", "c.txt" to "C machine"),
            withoutEdit = BASE - "d.txt" + mapOf("a.txt" to "A2", "b.txt" to "B machine", "c.txt" to "C machine"),
            command = downCommand,
        ),
    )

    /** How many operations a run of [s] takes uncut, so the loops reach every one. */
    private fun opsOf(s: Scenario): Int {
        val w = s.world(::World)
        w.command = s.command
        s.change(w)
        w.machine.ops = 0
        w.retry()
        return w.machine.ops.also { assertTrue(it >= 4, "${s.name}: $it operations") }
    }

    private fun everyTrap(s: Scenario, check: (MemorySftp.Trap) -> Unit) {
        val ops = opsOf(s)
        for (at in 0 until ops) for (whenever in MemorySftp.When.entries) for (mode in MemorySftp.Mode.entries) check(MemorySftp.Trap(at, whenever, mode))
    }

    private fun World.assertBoth(expected: Map<String, String>, what: String) {
        assertEquals(expected, phone(), "phone after $what")
        assertEquals(expected, machine.tree(ROOT), "machine after $what")
    }

    @Test
    fun `every interruption of every kind of sync, then a phone edit, ends with the edit on both sides and nothing in the trash`() {
        for (s in scenarios) {
            for (edited in listOf(true, false)) {
                everyTrap(s) { trap ->
                    val what = "${s.name}, edited $edited, $trap"
                    val w = s.world(::World)
                    w.command = s.command
                    s.change(w)
                    w.interrupted(trap)
                    if (edited) s.edit(w)
                    val (up, down) = w.retry()
                    w.assertBoth(if (edited) s.withEdit else s.withoutEdit, what)
                    assertTrue(w.trash.none { "EDIT" in it }, "$what: an edit went to the trash: ${w.trash}")
                    assertEquals(emptyList(), up.changedOnBoth + up.keptOnMachine + down.conflicts, what)
                    assertEquals(emptyList(), up.deletedHere + up.deletedThere + down.deletedThere, what)
                    assertEquals(emptyList(), down.leftovers, "$what: nothing is left aside")
                }
            }
        }
    }

    /** A delete on the machine moves the file aside first: an edit made right before that goes back, wherever the sync is cut off. */
    @Test
    fun `a file edited on the machine as its delete begins is never lost, wherever the sync is cut off`() {
        val s = scenarios.first { it.name == "phone delete" }
        everyTrap(s) { trap ->
            val w = World()
            s.change(w)
            var edited = false
            w.machine.hooks["rename:$ROOT/g.txt"] = {
                w.machine.put("$ROOT/g.txt", "MACHINE g")
                edited = true
            }
            w.interrupted(trap)
            w.retry()
            if (edited) w.assertBoth(BASE + ("g.txt" to "MACHINE g"), "$trap") else w.assertBoth(BASE - "g.txt", "$trap")
        }
    }

    @Test
    fun `a retry that starts with a sync back ends the same`() {
        for (s in scenarios) {
            everyTrap(s) { trap ->
                val w = s.world(::World)
                w.command = s.command
                s.change(w)
                w.interrupted(trap)
                s.edit(w)
                w.retryDownFirst()
                w.assertBoth(s.withEdit, "${s.name}, $trap")
                assertTrue(w.trash.none { "EDIT" in it }, "${s.name}, $trap: ${w.trash}")
            }
        }
    }

    /**
     * The sync back is cut off, then the user puts b.txt back to its old content or deletes it. If the cut-off sync had
     * brought the machine's b.txt, that is a change made on top of it: it goes to the machine, or, where the cut hides
     * whether the pull was made, the machine's version stays and the phone's is in the trash and named. Never anything
     * else, and never two sides that differ.
     */
    @Test
    fun `a pulled file put back or deleted after an interrupted sync back is never silently replaced`() {
        val down = scenarios.last()
        for (revert in listOf(true, false)) for (downFirst in listOf(false, true)) {
            everyTrap(down) { trap ->
                val what = "revert $revert, down first $downFirst, $trap"
                val w = World()
                w.command = down.command
                down.change(w)
                w.interrupted(trap)
                val pulled = w.phone()["b.txt"] == "B machine"
                val trashed = w.trash.size
                if (revert) w.write("b.txt", "B1") else w.delete("b.txt")
                val named = if (downFirst) w.retryDownFirst() else w.retry().let { (up, back) -> up.changedOnBoth + back.conflicts }
                val b = w.phone()["b.txt"]
                assertEquals(b, w.machine.tree(ROOT)["b.txt"], "$what: both sides agree")
                assertEquals(down.withoutEdit - "b.txt", w.phone() - "b.txt", what)
                assertEquals(down.withoutEdit - "b.txt", w.machine.tree(ROOT) - "b.txt", what)
                val sent = b == (if (revert) "B1" else null)
                if (!sent) assertEquals("B machine", b, what)
                if (pulled && revert && !sent) {
                    assertTrue("B1" in w.trash.drop(trashed), "$what: ${w.trash}")
                    assertTrue("b.txt" in named, "$what: named $named")
                }
            }
        }
    }

    @Test
    fun `a rename in case put back after an interruption ends under the old name on both sides`() {
        val s = scenarios.first { it.name == "folder case rename" }
        everyTrap(s) { trap ->
            val w = s.world(::World)
            s.change(w)
            w.interrupted(trap)
            w.rename("src", "Src")
            w.retry()
            w.assertBoth(mapOf("Src/a.kt" to "A1", "Src/b.kt" to "B1"), "$trap")
            assertEquals(emptyList(), w.trash, "$trap")
        }
    }

    /** #870: the machine has `Src/`, empty or not, that neither the state nor the phone knows. */
    @Test
    fun `a new file in a folder the machine spells otherwise is never uploaded or moved, wherever a sync is cut off`() {
        for (filled in listOf(true, false)) for (downFirst in listOf(true, false)) {
            val change: World.() -> Unit = {
                machine.dirs += "$ROOT/Src"
                if (filled) machine.put("$ROOT/Src/sub/own.kt", "the machine's")
                write("src/new.kt", "N1")
                write("src/sub/deep.kt", "D1")
                write("docs/ok.md", "OK")
            }
            val s = Scenario("alias", change, {}, emptyMap(), emptyMap(), base = mapOf("a.txt" to "A1"), ignoreCase = true)
            everyTrap(s) { trap ->
                val what = "filled $filled, down first $downFirst, $trap"
                val w = s.world(::World)
                assumeTrue("this folder ignores case", SyncWorld.caseSensitive(w.dir))
                s.change(w)
                w.interrupted(trap)
                w.write("src/new.kt", "EDIT new, longer")
                if (downFirst) w.retryDownFirst()
                val (up, down) = w.retry()
                assertEquals(setOf("src/new.kt", "src/sub/deep.kt"), up.blocked.toSet(), what)
                val own = if (filled) mapOf("Src/sub/own.kt" to "the machine's") else emptyMap()
                val synced = mapOf("a.txt" to "A1", "docs/ok.md" to "OK") + own
                assertEquals(synced, w.machine.tree(ROOT), what)
                assertEquals(synced + mapOf("src/new.kt" to "EDIT new, longer", "src/sub/deep.kt" to "D1"), w.phone(), what)
                assertEquals(emptyList(), w.trash + down.conflicts, what)
            }
        }
    }

    @Test
    fun `a folder ignored after an interruption is never deleted on either side`() {
        for (downFirst in listOf(false, true)) {
            everyTrap(upload) { trap ->
                val what = "down first $downFirst, $trap"
                val w = World()
                upload.change(w)
                w.interrupted(trap)
                val onMachine = w.machine.text("$ROOT/n2/x.txt")
                w.ignore = "n2/"
                if (downFirst) w.retryDownFirst() else w.retry()
                assertEquals(upload.withoutEdit, w.phone(), "$what: the phone keeps the ignored file")
                assertEquals(onMachine, w.machine.text("$ROOT/n2/x.txt"), "$what: the machine keeps it, or still hasn't got it")
                assertEquals(upload.withoutEdit - "n2/x.txt", w.machine.tree(ROOT) - "n2/x.txt", what)
                assertEquals(emptyList(), w.trash, what)
            }
        }
    }

    @Test
    fun `two interruptions in a row with different edits end with the last edit`() {
        everyTrap(upload) { trap ->
            val w = World()
            upload.change(w)
            w.interrupted(trap)
            w.write("a.txt", "EDIT 1 a")
            w.write("n1.txt", "EDIT 1 n1")
            w.interrupted(trap)
            w.write("a.txt", "EDIT 2 a, longer")
            w.write("n1.txt", "EDIT 2")
            w.retry()
            w.assertBoth(upload.withoutEdit + mapOf("a.txt" to "EDIT 2 a, longer", "n1.txt" to "EDIT 2"), "$trap")
            assertTrue(w.trash.none { "EDIT" in it }, "$trap: ${w.trash}")
        }
    }

    @Test
    fun `a file put back to the agreed content after an interruption ends as that on both sides`() {
        everyTrap(upload) { trap ->
            val w = World()
            upload.change(w)
            w.interrupted(trap)
            w.write("a.txt", "A1")
            w.retry()
            w.assertBoth(upload.withoutEdit + ("a.txt" to "A1"), "$trap")
        }
    }

    @Test
    fun `a file changed on the machine after an interruption is never overwritten or deleted, and an edit on the phone is kept too`() {
        for (edited in listOf(true, false)) {
            everyTrap(upload) { trap ->
                val what = "edited $edited, $trap"
                val w = World()
                upload.change(w)
                w.interrupted(trap)
                w.machine.put("$ROOT/a.txt", "MACHINE a")
                w.machine.put("$ROOT/n1.txt", "MACHINE n1")
                if (edited) upload.edit(w)
                val (up, down) = w.retry()
                w.assertBoth(upload.withoutEdit + mapOf("a.txt" to "MACHINE a", "n1.txt" to "MACHINE n1"), what)
                val phoneVersions = if (edited) listOf("EDIT a, longer", "EDIT n1") else listOf("A2 phone", "N1")
                assertTrue(w.trash.containsAll(phoneVersions), "$what: the phone's versions are kept: ${w.trash}")
                if (edited) {
                    val named = (up.changedOnBoth + up.keptOnMachine + down.conflicts).toSet()
                    assertTrue(named.containsAll(listOf("a.txt", "n1.txt")) && down.conflicts.containsAll(listOf("a.txt", "n1.txt")), "$what: $up $down")
                }
            }
        }
    }

    @Test
    fun `a state dropped by a restore after an interruption never overwrites the machine's files`() {
        everyTrap(upload) { trap ->
            if (trap.mode != MemorySftp.Mode.FAIL) return@everyTrap
            val w = World()
            upload.change(w)
            w.interrupted(trap)
            w.stateFile.delete()
            SyncStore(w.stateFile).journalFile.delete()
            upload.edit(w)
            val before = w.machine.tree(ROOT)
            val phoneBefore = w.phone()
            val (up, down) = w.retry()
            for ((path, text) in before) assertEquals(text, w.machine.tree(ROOT)[path], "$trap: $path on the machine")
            // What the machine had comes to the phone; the phone's own copies are in the trash, and each is named.
            assertEquals(before.filterKeys { it in w.phone() }, w.phone().filterKeys { it in before }, "$trap")
            assertEquals(0, up.removedRemote, "$trap")
            for ((path, text) in phoneBefore) {
                if (before[path] == null || before[path] == text) continue
                assertTrue(path in down.conflicts, "$trap: $path is named: ${down.conflicts}")
                assertTrue(text in w.trash, "$trap: the phone's $path is in the trash: ${w.trash}")
            }
        }
    }

    @Test
    fun `a file edited between hashing and upload goes up as a snapshot, and the next sync uploads the newer content`() {
        val w = World()
        w.write("a.txt", "A2 phone")
        w.machine.hooks["open:$ROOT/.locus-part-a.txt"] = { File(w.project, "a.txt").writeText("edited during the upload") }
        w.retry()
        w.assertBoth(BASE + ("a.txt" to "edited during the upload"), "the snapshot")
        val state = SyncStore(w.stateFile).load()
        assertEquals(RemoteSync.sha256(File(w.project, "a.txt")), state.files.getValue("a.txt").hash)
        assertEquals(RemoteSync.REHASH, state.files.getValue("a.txt").mtime)
        w.write("a.txt", "edited again")
        w.retry()
        w.assertBoth(BASE + ("a.txt" to "edited again"), "the next sync")
    }

    @Test
    fun `a secret written into a file during its upload never leaves the phone`() {
        val secret = "sk-live-0123456789abcdef"
        val w = World()
        w.write("a.txt", "A2 phone")
        w.machine.hooks["open:$ROOT/.locus-part-a.txt"] = { File(w.project, "a.txt").writeText("key = $secret") }
        val store = SyncStore(w.stateFile)
        val state = store.load()
        val (_, up) = runBlocking {
            RemoteSync(SftpFs(w.machine), w.project, ROOT, SyncRules(null), listOf(secret), w.tmpParent, w.workspace, store.journal(state)).up(state)
        }
        assertEquals("A1", w.machine.text("$ROOT/a.txt"))
        assertTrue(w.machine.files.values.none { secret in String(it.bytes) })
        assertEquals(1, up.skippedSecrets)
    }

    @Test
    fun `a machine file that appears or changes between the check and the rename stays, and the phone's is handed over for the trash`() {
        val w = World()
        w.write("new.txt", "phone new")
        w.write("a.txt", "A2 phone")
        // Right before the part file is renamed into place: someone makes new.txt, and changes a.txt.
        w.machine.hooks["rename:$ROOT/.locus-part-new.txt"] = { w.machine.put("$ROOT/new.txt", "machine new") }
        w.machine.hooks["rename:$ROOT/a.txt"] = { w.machine.put("$ROOT/a.txt", "MACHINE a") }
        val (up, down) = w.retry()
        assertEquals(listOf("new.txt"), up.keptOnMachine)
        assertEquals(listOf("a.txt"), up.changedOnBoth)
        assertEquals(setOf("a.txt", "new.txt"), down.conflicts.toSet())
        w.assertBoth(BASE + mapOf("a.txt" to "MACHINE a", "new.txt" to "machine new"), "the race")
        assertTrue(w.trash.containsAll(listOf("A2 phone", "phone new")), "${w.trash}")
    }

    @Test
    fun `a journal that can't be written stops the sync before the change it describes`() {
        val w = World()
        upload.change(w)
        val store = SyncStore(w.stateFile)
        val state = store.load()
        val failing = object : SyncJournal by store.journal(state) {
            override fun intents(batch: Map<String, SyncState.Pending>, durable: Boolean) = throw java.io.IOException("disk full")
        }
        val before = w.machine.tree(ROOT)
        runCatching { runBlocking { w.sync(SftpFs(w.machine), failing).up(state) } }.onSuccess { fail("the sync went on") }
        assertEquals(before, w.machine.tree(ROOT))
        assertTrue(w.machine.dirs.none { it.endsWith("/n2") }, "not even a folder was made")
        w.retry()
        w.assertBoth(upload.withoutEdit, "the next sync")
    }

    /**
     * #830: a backup left on the machine by an older failure, the machine's a.txt deleted since, and a newer a.txt on
     * the phone whose upload (expecting nothing there) is cut off. The old backup must never become a.txt: the phone's
     * newer content ends on both sides, nothing goes to the trash, and the old copy is kept aside.
     */
    @Test
    fun `an old backup never takes the place of a newer file`() {
        val w = World()
        w.machine.put("$ROOT/.locus-old-a.txt", "A0, an old copy")
        w.machine.files.remove("$ROOT/a.txt")
        w.write("a.txt", "A3 on the phone, newer")
        w.machine.hooks["open:$ROOT/.locus-part-a.txt"] = { throw java.io.IOException("connection lost") }
        runCatching { w.retry() }.onSuccess { fail("the upload went through") }
        val (up, down) = w.retry()
        w.assertBoth(BASE + ("a.txt" to "A3 on the phone, newer"), "the retry")
        assertEquals(emptyList(), w.trash)
        assertEquals(emptyList(), up.changedOnBoth + up.keptOnMachine + down.conflicts)
        assertEquals("A0, an old copy", w.machine.text("$ROOT/.locus-old-1-a.txt"), "kept aside, never deleted")
    }

    @Test
    fun `an upload cut off between its two renames still has the old file put back`() {
        val w = World()
        w.write("a.txt", "A2 phone")
        // Right after the old a.txt is moved aside, before the part takes its place: the process dies.
        w.machine.hooks["rename:$ROOT/a.txt"] = { w.machine.trap = MemorySftp.Trap(w.machine.ops, MemorySftp.When.BEFORE, MemorySftp.Mode.DEATH) }
        w.interrupted(MemorySftp.Trap(-1, MemorySftp.When.BEFORE, MemorySftp.Mode.DEATH))
        assertEquals(null, w.machine.text("$ROOT/a.txt"))
        assertEquals("A1", w.machine.text("$ROOT/.locus-old-a.txt"))
        val store = SyncStore(w.stateFile)
        val settled = runBlocking { w.sync(SftpFs(w.machine), store.journal(store.load())).settle(store.load()) }
        assertEquals("A1", w.machine.text("$ROOT/a.txt"), "the old file is back")
        assertEquals(RemoteSync.sha256("A1".byteInputStream()), settled.files.getValue("a.txt").hash)
        w.retry()
        w.assertBoth(BASE + ("a.txt" to "A2 phone"), "the retry")
        assertEquals(emptyList(), w.trash)
    }

    private companion object {
        const val ROOT = "/home/u/app"
        val downCommand: (MemorySftp) -> Unit = { m -> m.put("$ROOT/c.txt", "C machine"); m.put("$ROOT/b.txt", "B machine"); m.files.remove("$ROOT/d.txt") }
        val BASE = mapOf("a.txt" to "A1", "b.txt" to "B1", "d.txt" to "D1", "g.txt" to "G1", "old.txt" to "O1")
    }
}

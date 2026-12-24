package dev.locus.core.data.remote

import dev.locus.core.data.remote.SyncWorld.Companion.ROOT
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Edits on the machine that SFTP's stamps don't show (#822): the same size, in the second Locus or a command wrote the
 * file. The machine's clock is its own ([MemorySftp.clock] starts at 1,000 seconds after 1970) and can stand still.
 */
class SyncSameSecondTest {
    @get:Rule val tmp = TemporaryFolder()

    private val realDirSync = AtomicFiles.dirSync

    @Before
    fun noFolderSync() {
        AtomicFiles.dirSync = {}
    }

    @After
    fun folderSync() {
        AtomicFiles.dirSync = realDirSync
    }

    private fun world(base: Map<String, String> = mapOf("a.txt" to "A1", "b.txt" to "B1")) = SyncWorld(tmp.newFolder(), base)

    private fun MemorySftp.edit(path: String, text: String) = put("$ROOT/$path", text)

    @Test
    fun `a command's edit in the second of the upload comes back`() {
        val w = world()
        w.write("a.txt", "A2")
        w.machine.frozen = true
        w.write("new.txt", "N1")
        w.run { it.edit("a.txt", "A3"); it.edit("new.txt", "N2") }
        assertEquals(mapOf("a.txt" to "A3", "b.txt" to "B1", "new.txt" to "N2"), w.phone())
        assertEquals(w.phone(), w.remote())
        assertEquals(emptyList(), w.conflicts)
    }

    @Test
    fun `an edit after the sync, in the second of its upload, is never overwritten by a later phone edit`() {
        for (step in listOf(1, 2)) {
            val w = world()
            w.machine.step = step
            w.write("a.txt", "A2")
            w.machine.frozen = true
            w.run()
            w.machine.edit("a.txt", "A3")
            w.machine.frozen = false
            w.machine.clock += 100
            w.write("a.txt", "A4")
            val run = w.run()
            assertEquals(listOf("a.txt"), run.up.changedOnBoth, "steps of $step s")
            assertEquals("A3", w.remote()["a.txt"])
            assertEquals("A3", w.phone()["a.txt"])
            assertEquals(listOf("a.txt"), w.conflicts)
            assertTrue("A4" in w.trash)
        }
    }

    @Test
    fun `nor deleted when the phone's file is, and that is named`() {
        val w = world()
        w.write("a.txt", "A2")
        w.machine.frozen = true
        w.run()
        w.machine.edit("a.txt", "A3")
        w.delete("a.txt")
        val run = w.run()
        assertEquals(listOf("a.txt"), run.up.deletedHere)
        assertEquals("A3", w.remote()["a.txt"])
        assertEquals("A3", w.phone()["a.txt"])
    }

    @Test
    fun `a folder with such an edit isn't cleared for a phone file of its name`() {
        val w = world(mapOf("lib/x.kt" to "X1", "lib/y.kt" to "Y1"))
        w.write("lib/x.kt", "X2")
        w.machine.frozen = true
        w.run()
        w.machine.edit("lib/x.kt", "X3")
        w.delete("lib")
        w.write("lib", "a file")
        val run = w.run()
        assertEquals(listOf("lib"), run.up.blocked)
        assertEquals(mapOf("lib/x.kt" to "X3", "lib/y.kt" to "Y1"), w.remote())
    }

    @Test
    fun `an edit in the second a pulled file was written comes with the next sync`() {
        val w = world()
        w.run { it.frozen = true; it.edit("b.txt", "B2") }
        assertEquals("B2", w.phone()["b.txt"])
        w.machine.edit("b.txt", "B3")
        w.run()
        assertEquals("B3", w.phone()["b.txt"])
    }

    /** The requests of one run with nothing changed: the listing, and what is compared. */
    private fun SyncWorld.idle(): Int {
        val before = machine.ops
        run()
        return machine.ops - before
    }

    @Test
    fun `a sync reads no file again after a link, a few after a large change, and none once they are sure`() {
        val names = (1..300).map { "f%03d.txt".format(it) }
        val w = world(names.associateWith { "text $it" })
        assertEquals(1, w.idle(), "after a link only the folder is listed")

        val pulled = world()
        pulled.run { m -> names.forEach { m.edit(it, "text $it") } }
        assertEquals(1, pulled.idle(), "nor are files read again that the machine wrote before the sync back")

        for (n in names.take(150)) w.write(n, "TEXT $n")
        w.run()
        val runs = generateSequence { w.idle() }.take(4).toList()
        assertTrue(runs[0] <= SyncRecheck.MAX_FILES * 5 + 10, "at most ${SyncRecheck.MAX_FILES} files are read: $runs")
        assertEquals(1, runs.last(), "$runs")
    }

    @Test
    fun `old copies left on the machine are named until they are gone`() {
        val w = world(mapOf("Foo.kt" to "F1", "a.txt" to "A1"))
        w.machine.edit(".locus-old-case-Foo.kt", "F0")
        w.machine.edit(".locus-old-1-a.txt", "an edit")
        for (i in 1..2) assertEquals(setOf(".locus-old-case-Foo.kt", ".locus-old-1-a.txt"), w.run().down.leftovers.toSet())
        w.machine.files.remove("$ROOT/.locus-old-case-Foo.kt")
        assertEquals(listOf(".locus-old-1-a.txt"), w.down().leftovers)
        assertEquals(setOf("Foo.kt", "a.txt"), w.phone().keys)
    }

    /** The machine's a.txt is edited just before an upload replaces it, with the time it had, and the upload is cut off right there. */
    @Test
    fun `an edit put aside by an upload that was cut off is named`() {
        val w = world()
        w.machine.frozen = true
        w.write("a.txt", "A2")
        w.run()
        w.write("a.txt", "A4")
        w.machine.hooks["rename:$ROOT/a.txt"] = {
            w.machine.edit("a.txt", "A3")
            w.machine.trap = MemorySftp.Trap(w.machine.ops, MemorySftp.When.BEFORE, MemorySftp.Mode.FAIL)
        }
        runCatching { w.run() }
        w.machine.reconnect()
        val run = w.run()
        assertEquals("A3", w.machine.text("$ROOT/.locus-old-1-a.txt"))
        assertEquals(listOf(".locus-old-1-a.txt"), run.down.leftovers)
        assertEquals("A4", w.phone()["a.txt"])
    }

    @Test
    fun `a file changed on one side and deleted on the other is kept and named`() {
        val w = world(mapOf("a.txt" to "A1", "b.txt" to "B1", "c.txt" to "C1"))
        w.delete("a.txt")
        w.machine.edit("a.txt", "A on the machine")
        w.write("b.txt", "B on the phone")
        w.machine.files.remove("$ROOT/b.txt")
        w.write("c.txt", "C on the phone")
        val run = w.run { it.files.remove("$ROOT/c.txt") }
        assertEquals(listOf("a.txt"), run.up.deletedHere)
        assertEquals(listOf("b.txt"), run.up.deletedThere)
        // c.txt went up and was then deleted by the command: nothing was changed on the phone since.
        assertEquals(emptyList(), run.down.deletedThere)
        assertEquals(mapOf("a.txt" to "A on the machine", "b.txt" to "B on the phone"), w.phone())
        assertEquals(w.phone(), w.remote())
    }

    /**
     * Random edits and deletes on both sides, all of one size, on a clock that often stands still and keeps coarse steps,
     * some syncs cut off. Whatever was written on either side since the last whole sync is still somewhere after the next.
     */
    @Test
    fun `random edits in the same second are never lost`() {
        for (seed in 1..SEEDS) {
            val r = Random(seed)
            val w = world(NAMES.associateWith { "0000" })
            w.machine.step = 1 + r.nextInt(2)
            var n = 0
            for (round in 1..ROUNDS) {
                val written = mutableMapOf<Pair<Boolean, String>, String>()
                val change = { onPhone: Boolean ->
                    val name = NAMES.random(r)
                    val text = "%04d".format(++n)
                    w.machine.frozen = r.nextInt(4) > 0
                    val delete = r.nextInt(5) == 0
                    when {
                        delete && onPhone -> w.delete(name)
                        delete -> w.machine.files.remove("$ROOT/$name")
                        onPhone -> w.write(name, text)
                        else -> w.machine.edit(name, text)
                    }
                    if (delete) written.remove(onPhone to name) else written[onPhone to name] = text
                }
                repeat(r.nextInt(4)) { change(r.nextBoolean()) }
                if (r.nextInt(3) == 0) {
                    w.machine.trap = MemorySftp.Trap(w.machine.ops + r.nextInt(40), MemorySftp.When.entries.random(r), MemorySftp.Mode.FAIL)
                    runCatching { w.run() }.onFailure { if (!it.isInterruption()) throw AssertionError("seed $seed", it) }
                    w.machine.reconnect()
                    if (r.nextBoolean()) change(false)
                }
                // A command of this run edits too, right after the upload.
                val run = w.run { if (r.nextBoolean()) change(false) }
                val kept = w.phone().values + w.machine.files.values.map { String(it.bytes) } + w.trash
                val state = "seed $seed, round $round: $written\nphone=${w.phone()}\nmachine=${w.remote()}\ntrash=${w.trash}\n$run"
                for ((where, text) in written) assertTrue(text in kept, "lost $text ($where): $state")
                // One the command deleted while the phone's had changed goes there again at the next sync.
                if (w.phone() != w.remote()) w.run()
                assertEquals(w.phone(), w.remote(), state)
            }
        }
    }

    private companion object {
        val NAMES = listOf("a.txt", "b.txt", "c.txt")
        const val SEEDS = 150
        const val ROUNDS = 6
    }
}

package dev.locus.core.data.remote

import dev.locus.core.data.remote.SyncWorld.Companion.ROOT
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Random phones and machines whose names differ in case, normalization and kind (#870), on machines that ignore case and
 * that don't, some syncs cut off at a random request. Whatever happens, no content is lost, and a file only the phone
 * changed stays where it is and is on the machine under exactly its name, or is named.
 */
class SyncCaseRandomTest {
    @get:Rule val tmp = TemporaryFolder()

    private val realDirSync = AtomicFiles.dirSync

    @Before
    fun setUp() {
        assumeTrue("this folder ignores case", SyncWorld.caseSensitive(tmp.root))
        AtomicFiles.dirSync = {}
    }

    @After
    fun tearDown() {
        AtomicFiles.dirSync = realDirSync
    }

    private var texts = 0

    private fun Random.path(): String = (0..nextInt(DEPTH)).joinToString("/") { NAMES.random(this) }

    /** Something at [path] on the machine, unless a file is on the way or a folder is there. */
    private fun MemorySftp.seed(path: String, folder: Boolean) {
        val at = real("$ROOT/$path")
        val above = RemoteNames.prefixes(path).dropLast(1).map { real("$ROOT/$it") }
        if (at in dirs || at in files || above.any { it in files }) return
        if (folder) dirs += above + at else put(at, "machine ${texts++}")
    }

    /** One change on the phone; the contents it removed. */
    private fun SyncWorld.change(r: Random): List<String> {
        val path = r.path()
        val file = File(project, path)
        val blocked = RemoteNames.prefixes(path).dropLast(1).any { File(project, it).isFile }
        val removed = file.walkTopDown().filter { it.isFile }.map { it.readText() }.toList()
        when {
            blocked -> return emptyList()
            r.nextInt(CHANGES) == 0 -> delete(path)
            else -> {
                if (file.isDirectory) delete(path)
                write(path, "phone ${texts++}")
            }
        }
        return removed
    }

    /** Everything the machine holds, what the sync put aside included. */
    private fun SyncWorld.onMachine() = machine.files.values.map { it.bytes.toString(Charsets.UTF_8) }

    private fun SyncWorld.everything() = phone().values + onMachine() + trash

    private fun check(seed: Int, ignoreCase: Boolean, cut: Boolean) {
        val r = Random(seed)
        val w = SyncWorld(tmp.newFolder(), (0..r.nextInt(FILES)).associate { "k$it/${NAMES.random(r)}" to "base ${texts++}" }, ignoreCase)
        repeat(r.nextInt(FILES)) { w.machine.seed(r.path(), folder = r.nextBoolean()) }
        val machines = w.onMachine().filter { it.startsWith("machine") }
        val removed = mutableSetOf<String>()
        for (round in 1..ROUNDS) {
            val what = "seed $seed, ignores case $ignoreCase, cut $cut, round $round"
            val before = w.phone()
            repeat(1 + r.nextInt(FILES)) { removed += w.change(r) }
            val phone = w.phone()
            w.conflicts.clear()
            if (cut) {
                w.machine.trap = MemorySftp.Trap(w.machine.ops + r.nextInt(CUT), MemorySftp.When.entries.random(r), MemorySftp.Mode.FAIL)
                runCatching { w.run() }.onFailure { if (!it.isInterruption()) throw AssertionError(what, it) }
                w.machine.reconnect()
            }
            val report = w.run()
            val told = report.blocked + report.up.keptOnMachine + report.up.changedOnBoth + w.conflicts
            val state = "$what\nbefore=$before\nphone=$phone\nafter=${w.phone()}\nmachine=${w.remote()}\ntrash=${w.trash}\n$report"
            for (text in phone.values) assertTrue(text in w.everything(), "lost '$text': $state")
            // The phone's own files stay: one that differs from what is on the machine under its name is named.
            for ((path, text) in phone) {
                if (path in told) continue
                assertEquals(text, w.phone()[path], "$path moved without a word: $state")
                assertEquals(text, w.remote()[path], "$path isn't there, without a word: $state")
            }
            assertTrue(w.remote().values.containsAll(machines - removed), "the machine's own files stay: $state")
        }
    }

    @Test
    fun `random names in random cases are never lost, moved or left out without a word`() {
        for (seed in 1..SEEDS) for (ignoreCase in listOf(true, false)) for (cut in listOf(false, true)) check(seed, ignoreCase, cut)
    }

    private companion object {
        val NAMES = listOf("src", "Src", "SRC", "lib", "Lib", "caf\u00e9", "cafe\u0301", "x.kt", "X.kt")
        const val DEPTH = 3
        const val FILES = 6
        const val CHANGES = 4
        const val ROUNDS = 4
        const val CUT = 60
        const val SEEDS = 100
    }
}

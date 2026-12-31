package dev.locus.core.data.remote

import dev.locus.core.data.remote.SyncWorld.Companion.ROOT
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A file that becomes a folder, or a folder that becomes a file, on the phone (sync up) or on the machine (sync back)
 * (#831). Clean, the old one goes and the new one takes its place; with an edit or an unknown file on the other side,
 * nothing is replaced or deleted, the file is named as blocked, and later syncs go on doing so until it is resolved.
 * In each, an unrelated edit still reaches the machine.
 */
class SyncKindChangeTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun world(base: Map<String, String>) = SyncWorld(tmp.newFolder(), base + ("a.txt" to "A1"))

    private fun SyncWorld.assertBoth(expected: Map<String, String>, what: String) {
        assertEquals(expected, phone(), "phone, $what")
        assertEquals(expected, remote(), "machine, $what")
    }

    /** Two more syncs: each goes through, changes nothing, and names [blocked] again. */
    private fun SyncWorld.twoMore(phone: Map<String, String>, machine: Map<String, String>, blocked: Boolean) {
        for (i in 1..2) {
            val r = run()
            assertEquals(phone, phone(), "phone, sync $i after")
            assertEquals(machine, remote(), "machine, sync $i after")
            assertEquals(blocked, r.blocked.isNotEmpty(), "sync $i after: ${r.blocked}")
            assertEquals(0, r.up.uploaded + r.up.removedRemote, "sync $i after")
        }
    }

    // A. A file that became a folder on the phone.

    @Test
    fun `a file that became a folder on the phone replaces the machine's file`() {
        val w = world(mapOf("conf" to "C1"))
        w.delete("conf")
        w.write("conf/app.yml", "Y1")
        w.write("a.txt", "A2")
        val r = w.run()
        assertEquals(emptyList(), r.blocked)
        val all = mapOf("conf/app.yml" to "Y1", "a.txt" to "A2")
        w.assertBoth(all, "the sync")
        assertEquals(emptyList(), w.trash)
        w.twoMore(all, all, blocked = false)
    }

    @Test
    fun `a file that became a folder on the phone but changed on the machine stays, and the folder's files are blocked`() {
        val w = world(mapOf("conf" to "C1"))
        w.machine.put("$ROOT/conf", "C changed on the machine")
        w.delete("conf")
        w.write("conf/app.yml", "Y1")
        w.write("a.txt", "A2")
        val r = w.run()
        assertEquals(listOf("conf/app.yml"), r.up.blocked)
        assertEquals(listOf("conf"), r.down.blocked)
        val phone = mapOf("conf/app.yml" to "Y1", "a.txt" to "A2")
        val machine = mapOf("conf" to "C changed on the machine", "a.txt" to "A2")
        assertEquals(phone, w.phone())
        assertEquals(machine, w.remote())
        w.twoMore(phone, machine, blocked = true)
        // Resolved on the phone: the folder goes, and the machine's file comes.
        w.delete("conf")
        w.run()
        w.assertBoth(machine, "resolved")
        assertEquals(emptyList(), w.trash)
    }

    // B. A folder that became a file on the phone.

    @Test
    fun `a folder that became a file on the phone replaces the machine's folder`() {
        val w = world(mapOf("lib/x.kt" to "X1", "lib/sub/y.kt" to "Y1"))
        w.delete("lib")
        w.write("lib", "L1")
        w.write("a.txt", "A2")
        val r = w.run()
        assertEquals(emptyList(), r.blocked)
        val all = mapOf("lib" to "L1", "a.txt" to "A2")
        w.assertBoth(all, "the sync")
        assertTrue(w.machine.dirs.none { it.startsWith("$ROOT/lib") }, "the folders went: ${w.machine.dirs}")
        w.twoMore(all, all, blocked = false)
    }

    @Test
    fun `a folder that became a file on the phone but has a file Locus didn't know on the machine stays, and the file is blocked`() {
        val w = world(mapOf("lib/x.kt" to "X1"))
        w.machine.put("$ROOT/lib/extra.txt", "the machine's own")
        w.delete("lib")
        w.write("lib", "L1")
        w.write("a.txt", "A2")
        val r = w.run()
        assertEquals(listOf("lib"), r.up.blocked)
        assertEquals(listOf("lib/extra.txt"), r.down.blocked)
        val phone = mapOf("lib" to "L1", "a.txt" to "A2")
        val machine = mapOf("lib/x.kt" to "X1", "lib/extra.txt" to "the machine's own", "a.txt" to "A2")
        assertEquals(phone, w.phone())
        assertEquals(machine, w.remote())
        w.twoMore(phone, machine, blocked = true)
        // Resolved on the machine: the folder goes, and the phone's file goes up.
        w.machine.files.keys.removeAll { it.startsWith("$ROOT/lib/") }
        w.machine.dirs.remove("$ROOT/lib")
        val after = w.run()
        assertEquals(emptyList(), after.blocked)
        w.assertBoth(phone, "resolved")
    }

    @Test
    fun `a machine folder that can't be removed blocks the file and nothing else`() {
        val w = world(mapOf("lib/x.kt" to "X1"))
        w.delete("lib")
        w.write("lib", "L1")
        w.write("a.txt", "A2")
        w.machine.refused += "$ROOT/lib"
        repeat(2) { assertEquals(listOf("lib"), w.run().up.blocked) }
        assertEquals("A2", w.remote()["a.txt"])
        w.machine.refused.clear()
        assertEquals(emptyList(), w.run().blocked)
        w.assertBoth(mapOf("lib" to "L1", "a.txt" to "A2"), "once it can")
    }

    // C. A file that became a folder on the machine.

    private val fileToFolder: (MemorySftp) -> Unit = { m ->
        m.files.remove("$ROOT/config")
        m.put("$ROOT/config/app.yml", "Y machine")
    }

    @Test
    fun `a file the command turned into a folder replaces the phone's file`() {
        val w = world(mapOf("config" to "C1"))
        w.write("a.txt", "A2")
        val r = w.run(fileToFolder)
        assertEquals(emptyList(), r.blocked)
        val all = mapOf("config/app.yml" to "Y machine", "a.txt" to "A2")
        w.assertBoth(all, "the sync")
        assertEquals(listOf("C1"), w.trash)
        w.twoMore(all, all, blocked = false)
    }

    @Test
    fun `a file the command turned into a folder while the phone's was edited stays, and the machine's files are blocked`() {
        val w = world(mapOf("config" to "C1"))
        w.write("a.txt", "A2")
        val r = w.run { m ->
            fileToFolder(m)
            w.write("config", "EDIT on the phone")
        }
        assertEquals(listOf("config/app.yml"), r.down.blocked)
        val phone = mapOf("config" to "EDIT on the phone", "a.txt" to "A2")
        val machine = mapOf("config/app.yml" to "Y machine", "a.txt" to "A2")
        assertEquals(phone, w.phone())
        assertEquals(machine, w.remote())
        assertEquals(emptyList(), w.trash)
        w.twoMore(phone, machine, blocked = true)
        w.delete("config")
        w.run()
        w.assertBoth(machine, "resolved")
    }

    // D. A folder that became a file on the machine.

    private val folderToFile: (MemorySftp) -> Unit = { m ->
        m.files.keys.removeAll { it.startsWith("$ROOT/conf/") }
        m.dirs.removeAll { it.startsWith("$ROOT/conf") }
        m.put("$ROOT/conf", "C machine")
    }

    @Test
    fun `a folder the command turned into a file replaces the phone's folder`() {
        val w = world(mapOf("conf/a.kt" to "CA", "conf/sub/b.kt" to "CB"))
        w.write("a.txt", "A2")
        val r = w.run(folderToFile)
        assertEquals(emptyList(), r.blocked)
        val all = mapOf("conf" to "C machine", "a.txt" to "A2")
        w.assertBoth(all, "the sync")
        assertEquals(setOf("CA", "CB"), w.trash.toSet())
        w.twoMore(all, all, blocked = false)
    }

    @Test
    fun `a folder the command turned into a file while the phone added a file to it stays, and the machine's file is blocked`() {
        val w = world(mapOf("conf/a.kt" to "CA"))
        w.write("a.txt", "A2")
        val r = w.run { m ->
            folderToFile(m)
            w.write("conf/new.kt", "NEW on the phone")
        }
        assertEquals(listOf("conf"), r.down.blocked)
        val phone = mapOf("conf/a.kt" to "CA", "conf/new.kt" to "NEW on the phone", "a.txt" to "A2")
        val machine = mapOf("conf" to "C machine", "a.txt" to "A2")
        assertEquals(phone, w.phone())
        assertEquals(machine, w.remote())
        assertEquals(emptyList(), w.trash)
        w.twoMore(phone, machine, blocked = true)
        // Resolved on the machine: its file goes, and the phone's folder goes up.
        w.machine.files.remove("$ROOT/conf")
        val after = w.run()
        assertEquals(emptyList(), after.blocked)
        w.assertBoth(phone, "resolved")
    }
}

package dev.locus.core.data.remote

import dev.locus.core.data.remote.SyncWorld.Companion.ROOT
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Names that differ only in case (#832), against a machine whose disk ignores case ([MemorySftp.ignoreCase]) and one
 * whose disk doesn't. Tests that need two phone files differing only in case run only where the phone's folder tells
 * them apart (Linux, as on the build machines; not a Mac's default disk).
 */
class SyncCaseTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun world(base: Map<String, String>, ignoreCase: Boolean = true) = SyncWorld(tmp.newFolder(), base, ignoreCase)

    private fun needsTwoSpellings() = assumeTrue("this folder ignores case", SyncWorld.caseSensitive(tmp.root))

    private fun SyncWorld.assertBoth(expected: Map<String, String>, what: String) {
        assertEquals(expected, phone(), "phone, $what")
        assertEquals(expected, remote(), "machine, $what")
    }

    /** Renames on the machine as a command there would, keeping the file's stamps. */
    private fun MemorySftp.move(from: String, to: String) {
        val moved = dirs.filter { it == "$ROOT/$from" || it.startsWith("$ROOT/$from/") }
        dirs.removeAll(moved.toSet())
        dirs += moved.map { "$ROOT/$to" + it.removePrefix("$ROOT/$from") }
        for (p in files.keys.filter { it == "$ROOT/$from" || it.startsWith("$ROOT/$from/") }) {
            files["$ROOT/$to" + p.removePrefix("$ROOT/$from")] = files.remove(p)!!
        }
    }

    @Test
    fun `a file renamed in case only on the phone is renamed so on the machine, before the command`() {
        val w = world(mapOf("Foo.kt" to "F1", "a.txt" to "A1"))
        w.rename("Foo.kt", "foo.kt")
        var seen: Map<String, String>? = null
        val r = w.run { seen = it.tree(ROOT) }
        assertEquals(mapOf("foo.kt" to "F1", "a.txt" to "A1"), seen, "the command finds foo.kt, spelled so")
        w.assertBoth(mapOf("foo.kt" to "F1", "a.txt" to "A1"), "the rename")
        assertEquals(emptyList(), w.trash)
        assertEquals(emptyList(), r.blocked)
        assertEquals(setOf("foo.kt", "a.txt"), w.known())
        val again = w.run()
        w.assertBoth(mapOf("foo.kt" to "F1", "a.txt" to "A1"), "the next sync")
        assertEquals(0, again.up.uploaded + again.up.removedRemote + again.down.pulled.size)
    }

    @Test
    fun `a case rename the machine refuses blocks that file only, and goes through once it can`() {
        val w = world(mapOf("Foo.kt" to "F1", "a.txt" to "A1"))
        w.rename("Foo.kt", "foo.kt")
        w.write("a.txt", "A2")
        w.machine.refused += "$ROOT/foo.kt"
        repeat(2) {
            assertEquals(listOf("foo.kt"), w.run().up.blocked)
            assertEquals(mapOf("Foo.kt" to "F1", "a.txt" to "A2"), w.remote(), "still there under its old name")
            assertEquals(mapOf("foo.kt" to "F1", "a.txt" to "A2"), w.phone())
        }
        w.machine.refused.clear()
        assertEquals(emptyList(), w.run().blocked)
        w.assertBoth(mapOf("foo.kt" to "F1", "a.txt" to "A2"), "once it can")
        assertEquals(emptyList(), w.trash)
    }

    @Test
    fun `a file renamed in case under a linked folder is renamed there too, never deleted`() {
        val w = world(mapOf("lib/Foo.kt" to "F1"))
        w.machine.links += "$ROOT/lib"
        w.rename("lib/Foo.kt", "lib/foo.kt")
        val r = w.run()
        w.assertBoth(mapOf("lib/foo.kt" to "F1"), "the rename")
        assertEquals(emptyList(), r.blocked + r.up.keptOnMachine)
    }

    @Test
    fun `a file renamed in case and edited on the phone reaches the machine under the new name`() {
        val w = world(mapOf("Foo.kt" to "F1"))
        w.rename("Foo.kt", "foo.kt")
        w.write("foo.kt", "F2 edited on the phone")
        var seen: Map<String, String>? = null
        w.run { seen = it.tree(ROOT) }
        assertEquals(mapOf("foo.kt" to "F2 edited on the phone"), seen)
        w.assertBoth(mapOf("foo.kt" to "F2 edited on the phone"), "the edit")
        assertEquals(emptyList(), w.trash)
    }

    @Test
    fun `a file renamed in case on the phone and changed on the machine keeps the machine's change`() {
        val w = world(mapOf("Foo.kt" to "F1"))
        w.machine.put("$ROOT/Foo.kt", "F changed on the machine")
        w.rename("Foo.kt", "foo.kt")
        var seen: Map<String, String>? = null
        val r = w.run { seen = it.tree(ROOT) }
        assertEquals(mapOf("foo.kt" to "F changed on the machine"), seen)
        w.assertBoth(mapOf("foo.kt" to "F changed on the machine"), "the sync")
        assertEquals(emptyList(), r.up.changedOnBoth + r.down.conflicts)
        assertEquals(listOf("F1"), w.trash, "only the phone's unchanged copy")
    }

    @Test
    fun `a folder renamed in case is renamed on the machine with a file Locus didn't know in it`() {
        val w = world(mapOf("Src/a.kt" to "A1"))
        w.machine.put("$ROOT/Src/extra.txt", "the machine's own")
        w.rename("Src", "src")
        var seen: Map<String, String>? = null
        w.run { seen = it.tree(ROOT) }
        assertEquals(mapOf("src/a.kt" to "A1", "src/extra.txt" to "the machine's own"), seen)
        w.assertBoth(mapOf("src/a.kt" to "A1", "src/extra.txt" to "the machine's own"), "the folder rename")
        assertEquals(emptyList(), w.trash)
    }

    @Test
    fun `a known file and a new one differing only in case leave the new one blocked, then one of them is deleted`() {
        needsTwoSpellings()
        val w = world(mapOf("Foo.kt" to "F1"))
        w.write("foo.kt", "the other file")
        for (i in 1..2) {
            val r = w.run()
            assertEquals(listOf("foo.kt"), r.up.blocked, "sync $i")
            assertEquals(mapOf("Foo.kt" to "F1"), w.remote(), "sync $i: contents never mixed")
            assertEquals(mapOf("Foo.kt" to "F1", "foo.kt" to "the other file"), w.phone(), "sync $i")
            assertEquals(emptyList(), w.trash)
        }
        w.delete("Foo.kt")
        val r = w.run()
        assertEquals(emptyList(), r.blocked)
        w.assertBoth(mapOf("foo.kt" to "the other file"), "Foo.kt deleted on the phone")
        assertEquals(emptyList(), w.trash)
    }

    @Test
    fun `two new files differing only in case are never uploaded together, and one is blocked`() {
        needsTwoSpellings()
        val w = world(mapOf("b.txt" to "B1"))
        w.write("A.txt", "upper, a longer text")
        w.write("a.txt", "lower")
        val r = w.run()
        assertEquals(listOf("a.txt"), r.up.blocked)
        assertEquals(mapOf("A.txt" to "upper, a longer text", "b.txt" to "B1"), w.remote(), "contents never mixed")
        assertEquals(mapOf("A.txt" to "upper, a longer text", "a.txt" to "lower", "b.txt" to "B1"), w.phone())
        w.delete("a.txt")
        val after = w.run()
        assertEquals(emptyList(), after.blocked)
        w.assertBoth(mapOf("A.txt" to "upper, a longer text", "b.txt" to "B1"), "a.txt deleted")
        assertEquals(emptyList(), w.trash)
    }

    @Test
    fun `a new file in a folder the machine spells otherwise is blocked`() {
        needsTwoSpellings()
        val w = world(mapOf("Src/a.kt" to "A1"))
        w.write("src/b.kt", "B new")
        val r = w.run()
        assertEquals(listOf("src/b.kt"), r.up.blocked)
        assertEquals(mapOf("Src/a.kt" to "A1"), w.remote())
        assertEquals(mapOf("Src/a.kt" to "A1", "src/b.kt" to "B new"), w.phone())
    }

    @Test
    fun `on a machine that tells case apart, names differing only in case all sync as usual`() {
        needsTwoSpellings()
        val w = world(mapOf("Foo.kt" to "F1", "Src/a.kt" to "A1"), ignoreCase = false)
        w.write("foo.kt", "the other file")
        w.write("Foo.kt", "F2")
        w.write("A.txt", "upper")
        w.write("a.txt", "lower")
        w.write("src/b.kt", "B new")
        val r = w.run()
        assertEquals(emptyList(), r.blocked)
        val all = mapOf("Foo.kt" to "F2", "foo.kt" to "the other file", "A.txt" to "upper", "a.txt" to "lower", "Src/a.kt" to "A1", "src/b.kt" to "B new")
        w.assertBoth(all, "the sync")
        w.delete("Foo.kt")
        w.run()
        w.assertBoth(all - "Foo.kt", "Foo.kt deleted")
        assertEquals(emptyList(), w.trash)
    }

    @Test
    fun `a file and a folder the command renames in case come back under the new names`() {
        needsTwoSpellings()
        val w = world(mapOf("Foo.kt" to "F1", "Src/a.kt" to "A1"))
        val r = w.run {
            it.move("Foo.kt", "foo.kt")
            it.move("Src", "src")
        }
        assertEquals(mapOf("foo.kt" to "F1", "src/a.kt" to "A1"), w.phone())
        assertEquals(mapOf("foo.kt" to "F1", "src/a.kt" to "A1"), w.remote())
        assertEquals(setOf("foo.kt", "src/a.kt"), w.known())
        assertEquals(emptyList(), r.blocked + r.down.conflicts)
        val again = w.run()
        assertEquals(0, again.up.uploaded + again.up.removedRemote + again.down.pulled.size)
        assertEquals(mapOf("foo.kt" to "F1", "src/a.kt" to "A1"), w.remote())
    }

    @Test
    fun `a file the command renames in case while the phone's copy is edited keeps the edit, never deleted`() {
        needsTwoSpellings()
        val w = world(mapOf("Foo.kt" to "F1"))
        w.run {
            it.move("Foo.kt", "foo.kt")
            w.write("Foo.kt", "EDIT made during the command")
        }
        assertEquals(mapOf("Foo.kt" to "EDIT made during the command", "foo.kt" to "F1"), w.phone())
        assertTrue(w.trash.none { "EDIT" in it }, "${w.trash}")
        for (i in 1..2) {
            val r = w.run()
            assertEquals(listOf("Foo.kt"), r.up.blocked, "sync $i")
            assertEquals(mapOf("foo.kt" to "F1"), w.remote(), "sync $i")
            assertEquals(mapOf("Foo.kt" to "EDIT made during the command", "foo.kt" to "F1"), w.phone(), "sync $i")
        }
    }

    @Test
    fun `a case rename cut off between its two renames is finished by a sync back that comes first`() {
        val w = world(mapOf("Foo.kt" to "F1", "a.txt" to "A1"))
        w.rename("Foo.kt", "foo.kt")
        w.machine.hooks["rename:$ROOT/${SftpFs.CASE_PREFIX}Foo.kt"] = { throw ProcessDeath() }
        assertFailsWith<ProcessDeath> { w.run() }
        assertEquals(mapOf("a.txt" to "A1"), w.remote(), "only the aside name is left")
        val down = w.down()
        assertEquals(emptyList(), down.pulled)
        assertEquals(mapOf("foo.kt" to "F1", "a.txt" to "A1"), w.remote())
        w.run()
        w.assertBoth(mapOf("foo.kt" to "F1", "a.txt" to "A1"), "the retry")
        assertEquals(setOf("foo.kt", "a.txt"), w.known())
        assertEquals(emptyList(), w.trash)
    }
}

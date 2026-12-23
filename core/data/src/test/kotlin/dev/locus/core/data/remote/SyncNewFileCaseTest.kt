package dev.locus.core.data.remote

import dev.locus.core.data.remote.SyncWorld.Companion.ROOT
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/**
 * New phone files where only the machine has a name of theirs in another case (#870), so nothing on the phone hints at
 * it; and a file that became a folder, or the other way round, under a name in another case (#867). Runs only where
 * the phone's folder tells case apart, as the app's own storage does (Linux; not a Mac's default disk).
 */
class SyncNewFileCaseTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before
    fun tellsCaseApart() = assumeTrue("this folder ignores case", SyncWorld.caseSensitive(tmp.root))

    private fun world(vararg base: Pair<String, String>, ignoreCase: Boolean = true) =
        SyncWorld(tmp.newFolder(), mapOf(*base) + ("a.txt" to "A1"), ignoreCase)

    private fun MemorySftp.folder(path: String) {
        dirs += RemoteNames.prefixes(path).map { "$ROOT/$it" }
    }

    private fun SyncWorld.assertBoth(expected: Map<String, String>, what: String) {
        assertEquals(expected, phone(), "phone, $what")
        assertEquals(expected, remote(), "machine, $what")
    }

    /** Three syncs, each naming exactly [blocked], with the phone's files in place and the machine as it was. */
    private fun SyncWorld.staysBlocked(vararg blocked: String, pulled: Map<String, String> = emptyMap()) {
        val phone = phone() + pulled
        val machine = remote()
        for (i in 1..3) {
            val r = run()
            assertEquals(blocked.toSet(), r.up.blocked.toSet(), "sync $i")
            assertEquals(phone, phone(), "phone, sync $i")
            assertEquals(machine, remote(), "machine, sync $i")
            assertEquals(emptyList(), trash + r.up.keptOnMachine + r.up.changedOnBoth + r.down.conflicts, "sync $i")
        }
    }

    /** The requests one up makes. */
    private fun SyncWorld.upRequests(): Int {
        val before = machine.ops
        var after = 0
        run { after = it.ops }
        return after - before
    }

    @Test
    fun `a new file isn't uploaded into the machine's empty folder of another case, until either side is renamed`() {
        for (onPhone in listOf(true, false)) {
            val w = world()
            w.machine.folder("Src")
            w.write("src/new.kt", "N1")
            w.staysBlocked("src/new.kt")
            if (onPhone) {
                w.rename("src", "Src")
            } else {
                w.machine.dirs.remove("$ROOT/Src")
                w.machine.folder("src")
            }
            assertEquals(emptyList(), w.run().blocked)
            w.assertBoth(mapOf("a.txt" to "A1", (if (onPhone) "Src/new.kt" else "src/new.kt") to "N1"), "resolved, on the phone $onPhone")
            assertEquals(emptyList(), w.trash)
        }
    }

    @Test
    fun `a new file isn't uploaded into the machine's filled folder of another case`() {
        val w = world()
        w.machine.put("$ROOT/Src/other.kt", "the machine's")
        w.write("src/new.kt", "N1")
        w.staysBlocked("src/new.kt", pulled = mapOf("Src/other.kt" to "the machine's"))
    }

    @Test
    fun `nested folders are looked at down to the one spelled otherwise, and the rest goes up`() {
        val w = world("app/a.kt" to "K1")
        w.machine.folder("app/Src/Main")
        w.machine.folder("lib/Sub")
        w.machine.folder("ok/deep")
        val stuck = arrayOf("app/src/main/x.kt", "app/src/y.kt", "lib/sub/z.kt")
        val fine = listOf("app/docs/one/two.md", "app/new.kt", "lib/n.kt", "ok/deep/er/f.kt", "ok/deep/g.kt")
        for (p in stuck.toList() + fine) w.write(p, "of $p")
        val r = w.run()
        assertEquals(stuck.toSet(), r.up.blocked.toSet())
        assertEquals(fine.associateWith { "of $it" } + mapOf("a.txt" to "A1", "app/a.kt" to "K1"), w.remote())
        w.staysBlocked(*stuck)
    }

    @Test
    fun `more new files than are looked up one by one are blocked and uploaded the same way`() {
        val w = world()
        w.machine.folder("Empty")
        w.machine.put("$ROOT/Src/other.kt", "the machine's")
        // A name the rules leave out of a listing is seen all the same.
        w.machine.folder("build")
        val n = RemoteSync.STAT_ONE_BY_ONE
        val stuck = (1..n).map { "src/f$it.kt" } + "empty/x.kt" + "Build/y.kt"
        val fine = (1..n).map { "new/sub/f$it.kt" }
        for (p in stuck + fine) w.write(p, "of $p")
        val r = w.run()
        assertEquals(stuck.toSet(), r.up.blocked.toSet())
        assertEquals(fine.associateWith { "of $it" } + mapOf("a.txt" to "A1", "Src/other.kt" to "the machine's"), w.remote())
        w.staysBlocked(*stuck.toTypedArray())
    }

    @Test
    fun `a folder spelled in another Unicode normalization is another spelling too`() {
        val nfc = "caf\u00e9"
        val nfd = "cafe\u0301"
        for ((there, here) in listOf(nfc to nfd, nfd to nfc)) for (filled in listOf(true, false)) {
            val w = world()
            w.machine.folder(there)
            if (filled) w.machine.put("$ROOT/$there/own.txt", "O1")
            w.write("$here/new.txt", "N1")
            w.staysBlocked("$here/new.txt", pulled = if (filled) mapOf("$there/own.txt" to "O1") else emptyMap())
            // A machine that tells the two apart takes both.
            val apart = world(ignoreCase = false)
            apart.machine.folder(there)
            apart.write("$here/new.txt", "N1")
            assertEquals(emptyList(), apart.run().blocked)
            apart.assertBoth(mapOf("a.txt" to "A1", "$here/new.txt" to "N1"), "told apart")
        }
    }

    @Test
    fun `a new file whose own name the machine has in another case is blocked, and both stay`() {
        val w = world("dir/k.kt" to "K1")
        w.machine.put("$ROOT/Foo.kt", "the machine's Foo")
        w.machine.put("$ROOT/dir/Bar.kt", "the machine's Bar")
        w.write("foo.kt", "the phone's foo")
        w.write("dir/bar.kt", "the phone's bar")
        w.staysBlocked("foo.kt", "dir/bar.kt", pulled = mapOf("Foo.kt" to "the machine's Foo", "dir/Bar.kt" to "the machine's Bar"))
    }

    @Test
    fun `on a machine that tells case apart every new file goes up`() {
        val w = world(ignoreCase = false)
        w.machine.folder("Src")
        w.machine.put("$ROOT/Lib/other.kt", "the machine's")
        w.machine.put("$ROOT/Foo.kt", "the machine's Foo")
        w.write("src/new.kt", "N1")
        w.write("lib/new.kt", "N2")
        w.write("foo.kt", "the phone's foo")
        assertEquals(emptyList(), w.run().blocked)
        val all = mapOf(
            "a.txt" to "A1", "src/new.kt" to "N1", "lib/new.kt" to "N2", "foo.kt" to "the phone's foo",
            "Lib/other.kt" to "the machine's", "Foo.kt" to "the machine's Foo",
        )
        w.assertBoth(all, "the sync")
        assertEquals(emptyList(), w.trash)
    }

    @Test
    fun `a known file that is gone from the phone doesn't vouch for its folder's spelling`() {
        val w = world("src/a.kt" to "S1")
        w.machine.files["$ROOT/Src/a.kt"] = w.machine.files.remove("$ROOT/src/a.kt")!!
        w.machine.dirs.remove("$ROOT/src")
        w.machine.folder("Src")
        w.delete("src/a.kt")
        w.write("src/b.kt", "B new")
        val r = w.run()
        assertEquals(listOf("src/b.kt"), r.up.blocked)
        assertEquals("B new", w.phone()["src/b.kt"])
        assertEquals(emptyList(), w.trash)
        w.staysBlocked("src/b.kt")
    }

    /** The folder was renamed there, so the phone's follows, the new file with it. */
    @Test
    fun `a new file in a synced folder the machine renamed in case moves along with the folder`() {
        val w = world("src/a.kt" to "S1")
        w.machine.files["$ROOT/Src/a.kt"] = w.machine.files.remove("$ROOT/src/a.kt")!!
        w.machine.dirs.remove("$ROOT/src")
        w.machine.folder("Src")
        w.write("src/b.kt", "B new")
        val r = w.run()
        assertEquals(emptyList(), r.blocked)
        w.assertBoth(mapOf("a.txt" to "A1", "Src/a.kt" to "S1", "Src/b.kt" to "B new"), "the sync")
        assertEquals(setOf("Src/a.kt", "Src/b.kt", "src/a.kt", "src/b.kt"), r.down.pulled.map { it.path }.toSet(), "both moves are told")
    }

    /** As a sync of an older version left it, or one whose folder appeared between the check and the upload. */
    @Test
    fun `an upload that had landed in a folder of another case when the sync was cut off isn't agreed`() {
        val w = world()
        w.write("src/new.kt", "N1")
        val local = java.io.File(w.project, "src/new.kt")
        val store = SyncStore(w.stateFile)
        val intent = SyncState.Pending(SyncState.Pending.Kind.UPLOAD, RemoteSync.sha256(local), local.length(), local.lastModified(), existed = false)
        store.journal(store.load()).intents(mapOf("src/new.kt" to intent), durable = true)
        w.machine.put("$ROOT/Src/new.kt", "N1")
        w.staysBlocked("src/new.kt", pulled = mapOf("Src/new.kt" to "N1"))
    }

    // #867: another kind and another case at once.

    @Test
    fun `a file that became a folder of another case goes through in one sync`() {
        for (ignoreCase in listOf(true, false)) {
            val w = world("Config" to "C1", "Dir/Config" to "C2", ignoreCase = ignoreCase)
            w.delete("Config")
            w.write("config/app.yml", "Y1")
            w.write("config/sub/b.yml", "Y2")
            w.delete("Dir/Config")
            w.write("Dir/config/c.yml", "Y3")
            var seen: Map<String, String>? = null
            val r = w.run { seen = it.tree(ROOT) }
            val all = mapOf("a.txt" to "A1", "config/app.yml" to "Y1", "config/sub/b.yml" to "Y2", "Dir/config/c.yml" to "Y3")
            assertEquals(emptyList(), r.blocked, "ignores case $ignoreCase")
            assertEquals(all, seen, "the command finds them")
            w.assertBoth(all, "ignores case $ignoreCase")
            assertEquals(emptyList(), w.trash)
        }
    }

    @Test
    fun `a file that became a folder of another case but changed on the machine stays, and the folder's files are blocked`() {
        val w = world("Config" to "C1")
        w.machine.put("$ROOT/Config", "changed on the machine")
        w.delete("Config")
        w.write("config/app.yml", "Y1")
        w.staysBlocked("config/app.yml", pulled = mapOf("Config" to "changed on the machine"))
    }

    @Test
    fun `a folder that became a file of another case goes through in one sync`() {
        for (ignoreCase in listOf(true, false)) {
            val w = world("Lib/x.kt" to "X1", "Lib/sub/y.kt" to "Y1", ignoreCase = ignoreCase)
            w.delete("Lib")
            w.write("lib", "L1")
            var seen: Map<String, String>? = null
            val r = w.run { seen = it.tree(ROOT) }
            assertEquals(emptyList(), r.blocked)
            assertEquals(mapOf("a.txt" to "A1", "lib" to "L1"), seen)
            w.assertBoth(mapOf("a.txt" to "A1", "lib" to "L1"), "ignores case $ignoreCase")
            assertEquals(emptyList(), w.trash)
        }
    }

    @Test
    fun `a folder that became a file of another case but holds a file Locus didn't know stays whole`() {
        val w = world("Lib/x.kt" to "X1")
        w.machine.put("$ROOT/Lib/extra.txt", "the machine's own")
        w.delete("Lib")
        w.write("lib", "L1")
        val machine = w.remote()
        for (i in 1..3) {
            val r = w.run()
            assertEquals(listOf("lib"), r.up.blocked, "sync $i")
            assertEquals(machine, w.remote(), "sync $i")
            assertEquals("L1", w.phone()["lib"], "sync $i")
            assertEquals(emptyList(), w.trash, "sync $i")
        }
    }

    @Test
    fun `a new file takes the place of the machine's empty folder of another case, as of one of its own name`() {
        for (there in listOf("Lib", "lib")) {
            val w = world()
            w.machine.folder("$there/sub")
            w.write("lib", "L1")
            assertEquals(emptyList(), w.run().blocked)
            w.assertBoth(mapOf("a.txt" to "A1", "lib" to "L1"), "over $there/")
        }
    }

    /** Every SFTP request of one up, the uploads themselves included. */
    @Test
    fun `the requests a look at the machine costs`() {
        val counts = mutableMapOf<String, Int>()
        fun count(what: String, base: Map<String, String> = emptyMap(), folder: String? = null, write: List<String>) {
            val w = SyncWorld(tmp.newFolder(), base + ("a.txt" to "A1"), ignoreCase = true)
            folder?.let { w.machine.folder(it) }
            for (p in write) w.write(p, "of $p")
            counts[what] = w.upRequests()
        }
        count("nothing changed", write = emptyList())
        count("a known file changed", write = listOf("a.txt"))
        count("a new file at the top", write = listOf("n.kt"))
        count("a new file in a known folder", mapOf("src/a.kt" to "S1"), write = listOf("src/n.kt"))
        count("a new file in a new folder", write = listOf("src/n.kt"))
        count("ten new files in a new folder", write = (1..10).map { "src/n$it.kt" })
        count("ten new files in a new folder in a new folder", write = (1..10).map { "src/main/n$it.kt" })
        count("a new file in a folder the machine has, not known", folder = "src", write = listOf("src/n.kt"))
        count("a new file two folders down that the machine has, not known", folder = "src/main", write = listOf("src/main/n.kt"))
        count("a hundred new files in ten new folders", write = (0 until 100).map { "d${it % 10}/n$it.kt" })
        assertEquals(EXPECTED, counts)
    }

    private companion object {
        /** Before #870: the same but 73, 75, 8, 8 and 731 for the last five. */
        val EXPECTED = mapOf(
            "nothing changed" to 0,
            "a known file changed" to 13,
            "a new file at the top" to 8,
            "a new file in a known folder" to 8,
            "a new file in a new folder" to 10,
            "ten new files in a new folder" to 64,
            "ten new files in a new folder in a new folder" to 66,
            "a new file in a folder the machine has, not known" to 10,
            "a new file two folders down that the machine has, not known" to 12,
            "a hundred new files in ten new folders" to 641,
        )
    }
}

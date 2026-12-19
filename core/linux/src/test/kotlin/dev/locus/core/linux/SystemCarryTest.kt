package dev.locus.core.linux

import dev.locus.core.linux.SystemCarry.Journal
import dev.locus.core.linux.SystemCarry.Step
import dev.locus.core.model.FileTrees
import org.junit.After
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Updates that keep the user's home (docs/design/linux-setup.md, "Updates keep your home"), on fake
 * system trees: home kept, the world diff, the /etc backup, links in home, a link escape, and an
 * update stopped at every point.
 */
class SystemCarryTest {
    private val tmp: File = Files.createTempDirectory("carry").toFile().canonicalFile
    private val base = File(tmp, "linux").apply { mkdirs() }

    /** Locus's own data next to Linux, which no link in Linux may make an update touch. */
    private val appData = File(tmp, "databases").apply { mkdirs(); File(this, "locus.db").writeText("chats") }

    @After
    fun cleanup() {
        FileTrees.delete(tmp)
    }

    private fun put(root: File, path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun link(at: File, target: String) {
        at.parentFile.mkdirs()
        Files.createSymbolicLink(at.toPath(), File(target).toPath())
    }

    /** An old 3.24 system the user worked in. */
    private fun oldSystem(): File = File(base, SystemCarry.CURRENT).apply {
        put(this, "etc/alpine-release", "3.24.3\n")
        put(this, "etc/apk/world", "alpine-baselayout\nalpine-keys\napk-tools\nbusybox\nmusl-utils\ngit\npython3>=3.12\nhtop@edge\n.build-deps\n!vim\n")
        put(this, "etc/profile.d/mine.sh", "export EDITOR=nano\n")
        put(this, "usr/bin/git", "old git")
        put(this, "usr/local/bin/tool", "my tool")
        put(this, "opt/app/run", "my app")
        put(this, "root/.bashrc", "alias ll='ls -l'\n")
        put(this, "root/project/main.py", "print('hi')\n")
        put(this, "root/.locus-agents/claude-acp/claude", "agent binary")
        put(this, "home/ana/notes.txt", "notes")
    }

    /** A freshly unpacked 3.25 image, staged beside it. */
    private fun stagedSystem(): File = File(base, SystemCarry.STAGED).apply {
        put(this, "etc/alpine-release", "3.25.0\n")
        put(this, "etc/apk/world", "alpine-baselayout\nalpine-keys\napk-tools\nbusybox\nmusl-utils\n")
        put(this, "usr/bin/busybox", "new busybox")
        File(this, "root").mkdirs()
        File(this, "home").mkdirs()
    }

    private val journal = Journal(stamp = "2026-12-17-1200", from = "3.24.3", to = "3.25.0", step = Step.SWAPPING, packages = listOf("git"))

    private val current get() = File(base, SystemCarry.CURRENT)

    @Test
    fun `the world diff is what the user added, without pins, tags, conflicts or virtual packages`() {
        val world = File(oldSystem(), "etc/apk/world").readText()
        assertEquals(listOf("git", "python3", "htop"), ApkWorld.added(world, LinuxInventory.BASE_SYSTEM))
        assertEquals(
            listOf("cmd:rg", "so:libz.so.1", "nodejs", "R-dev"),
            ApkWorld.added("cmd:rg so:libz.so.1 nodejs=22.1-r0 nodejs\nbad;name \$(x) -rf R-dev", emptySet()),
        )
        assertTrue(ApkWorld.added("", LinuxInventory.BASE_SYSTEM).isEmpty())
    }

    @Test
    fun `world is read only as a plain file in plain folders`() {
        val root = oldSystem()
        assertNotNull(CarryFiles.readWorld(root))
        File(root, "etc/apk/world").delete()
        link(File(root, "etc/apk/world"), File(appData, "locus.db").path)
        assertNull(CarryFiles.readWorld(root))
        FileTrees.delete(File(root, "etc"))
        link(File(root, "etc"), appData.path)
        assertNull(CarryFiles.readWorld(root))
    }

    @Test
    fun `a swap keeps home, backs up etc and the user's programs, and leaves only the new system`() {
        oldSystem()
        stagedSystem()
        val done = SystemCarry.swap(base, journal)

        assertEquals("3.25.0\n", File(current, "etc/alpine-release").readText())
        assertEquals("alias ll='ls -l'\n", File(current, "root/.bashrc").readText())
        assertEquals("print('hi')\n", File(current, "root/project/main.py").readText())
        assertEquals("notes", File(current, "home/ana/notes.txt").readText())
        // Old settings aren't copied over the new ones; they're in the backup, in the kept home.
        assertFalse(File(current, "etc/profile.d/mine.sh").exists())
        assertFalse(File(current, "usr/local/bin/tool").exists())
        val backup = File(current, "root/locus-backup/${journal.stamp}")
        assertEquals("export EDITOR=nano\n", File(backup, "etc/profile.d/mine.sh").readText())
        assertEquals("my tool", File(backup, "usr-local/bin/tool").readText())
        assertEquals("my app", File(backup, "opt/app/run").readText())
        assertEquals("/root/locus-backup/${journal.stamp}", done.backup)
        assertEquals(listOf("etc", "usr/local", "opt"), done.backedUp)
        assertEquals(Step.REINSTALLING, done.step)
        // The old system's own programs go to the trash, emptied off the caller's thread; nothing else is left beside the new one.
        assertFalse(File(base, SystemCarry.OLD).exists())
        assertFalse(File(base, SystemCarry.STAGED).exists())
        assertEquals(1, base.list()!!.count { it.startsWith(SystemCarry.TRASH) })
        SystemCarry.emptyTrash(base)
        assertEquals(listOf(SystemCarry.CURRENT), base.list()!!.toList())
        assertEquals("chats", File(appData, "locus.db").readText())
    }

    @Test
    fun `links and hard links in home move as they are, never followed`() {
        val old = oldSystem()
        link(File(old, "root/escape"), appData.path)
        link(File(old, "root/dbfile"), File(appData, "locus.db").path)
        link(File(old, "root/rel"), "project/main.py")
        Files.createLink(File(old, "root/project/hard.py").toPath(), File(old, "root/project/main.py").toPath())
        stagedSystem()
        SystemCarry.swap(base, journal)

        assertTrue(Files.isSymbolicLink(File(current, "root/escape").toPath()))
        assertEquals(appData.path, Files.readSymbolicLink(File(current, "root/escape").toPath()).toString())
        assertEquals("project/main.py", Files.readSymbolicLink(File(current, "root/rel").toPath()).toString())
        // Still one file with two names.
        assertEquals(
            Files.getAttribute(File(current, "root/project/main.py").toPath(), "unix:ino"),
            Files.getAttribute(File(current, "root/project/hard.py").toPath(), "unix:ino"),
        )
        assertEquals("chats", File(appData, "locus.db").readText())
        assertEquals(listOf("locus.db"), appData.list()!!.toList())
    }

    @Test
    fun `a backed-up folder under a link is left alone, so nothing outside Linux moves`() {
        val old = oldSystem()
        // The user (or a program) replaced /usr and /var with links to the phone's own folders.
        FileTrees.delete(File(old, "usr"))
        link(File(old, "usr"), tmp.path)
        File(appData, "local").mkdirs()
        link(File(old, "var"), appData.path)
        File(appData, "lib").mkdirs()
        stagedSystem()
        val done = SystemCarry.swap(base, journal)

        assertTrue(File(appData, "lib").isDirectory)
        assertTrue(File(appData, "local").isDirectory)
        assertEquals("chats", File(appData, "locus.db").readText())
        assertEquals(listOf("etc", "opt"), done.backedUp)
    }

    @Test
    fun `a home that is a link moves as a link, and the backup goes to the top instead`() {
        val old = oldSystem()
        FileTrees.delete(File(old, "root"))
        link(File(old, "root"), "/workspace")
        stagedSystem()
        val done = SystemCarry.swap(base, journal)

        assertTrue(Files.isSymbolicLink(File(current, "root").toPath()))
        assertEquals("/locus-backup/${journal.stamp}", done.backup)
        assertTrue(File(current, "locus-backup/${journal.stamp}/etc/profile.d/mine.sh").exists())
        // Nothing was made through the link.
        assertFalse(File("/workspace/locus-backup").exists())
    }

    @Test
    fun `an earlier backup in home survives the next update`() {
        val old = oldSystem()
        put(old, "root/locus-backup/2026-01-01-0000/etc/hosts", "old hosts")
        stagedSystem()
        SystemCarry.swap(base, journal)
        assertEquals("old hosts", File(current, "root/locus-backup/2026-01-01-0000/etc/hosts").readText())
    }

    /** The swap stopped after [steps] of its moves; running it again finishes it with nothing lost. */
    private fun interruptedAt(steps: Int) {
        val old = oldSystem()
        val staged = stagedSystem()
        val aside = File(base, SystemCarry.OLD)
        if (steps >= 1) Files.move(old.toPath(), aside.toPath())
        if (steps >= 2) Files.move(staged.toPath(), File(base, SystemCarry.CURRENT).toPath())
        if (steps >= 3) {
            FileTrees.delete(File(current, "root"))
            Files.move(File(aside, "root").toPath(), File(current, "root").toPath())
        }
        if (steps >= 4) {
            File(current, "root/locus-backup/${journal.stamp}").mkdirs()
            Files.move(File(aside, "etc").toPath(), File(current, "root/locus-backup/${journal.stamp}/etc").toPath())
        }
        Journal.write(base, journal)
        var finished: Journal? = null
        val recovered = SystemCarry.recover(base) { finished = it }

        assertEquals(Step.REINSTALLING, recovered?.step, "after $steps steps")
        assertEquals(recovered, finished)
        assertEquals(Step.REINSTALLING, Journal.read(base)?.step)
        assertEquals("3.25.0\n", File(current, "etc/alpine-release").readText())
        assertEquals("print('hi')\n", File(current, "root/project/main.py").readText())
        assertEquals("notes", File(current, "home/ana/notes.txt").readText())
        assertEquals("export EDITOR=nano\n", File(current, "root/locus-backup/${journal.stamp}/etc/profile.d/mine.sh").readText())
        assertFalse(aside.exists())
        assertFalse(staged.exists())
        SystemCarry.emptyTrash(base)
        assertEquals(listOf(SystemCarry.CURRENT, SystemCarry.JOURNAL), base.list()!!.sorted())
    }

    @Test
    fun `an update stopped anywhere in the swap finishes on the next start`() {
        (0..4).forEach { steps ->
            FileTrees.delete(base)
            base.mkdirs()
            interruptedAt(steps)
        }
    }

    @Test
    fun `an update stopped while downloading leaves the old system as it was`() {
        oldSystem()
        val staged = stagedSystem()
        Journal.write(base, journal.copy(step = Step.PLANNED))
        assertNull(SystemCarry.recover(base))
        assertFalse(staged.exists())
        assertNull(Journal.read(base))
        assertEquals("3.24.3\n", File(current, "etc/alpine-release").readText())
        assertEquals("export EDITOR=nano\n", File(current, "etc/profile.d/mine.sh").readText())
    }

    @Test
    fun `a staged system without a journal is dropped, and a lost new system puts the old one back`() {
        oldSystem()
        val staged = stagedSystem()
        assertNull(SystemCarry.recover(base))
        assertFalse(staged.exists())
        assertTrue(File(current, "root/.bashrc").exists())

        Files.move(current.toPath(), File(base, SystemCarry.OLD).toPath())
        Journal.write(base, journal)
        assertNull(SystemCarry.recover(base))
        assertTrue(File(current, "root/.bashrc").exists())
        assertNull(Journal.read(base))
    }

    @Test
    fun `a reinstalling journal is kept until the packages are back, and survives a round trip`() {
        val j = journal.copy(step = Step.REINSTALLING, agents = listOf("claude-acp"), done = listOf("git"), failed = mapOf("htop" to "no such package"), backup = "/root/locus-backup/x", backedUp = listOf("etc"))
        Journal.write(base, j)
        assertEquals(j, SystemCarry.recover(base))
        assertEquals(j, Journal.parse(j.toJson()))
        assertEquals(emptyList(), j.pendingPackages)
        assertEquals(listOf("claude-acp"), j.pendingAgents)
        assertNull(Journal.parse("{not json"))
        File(base, SystemCarry.JOURNAL).writeText("{\"stamp\":\"x\"}")
        assertNull(Journal.read(base))
    }

    @Test
    fun `a dismissed update's journal is kept apart from the live one, and recovery leaves it alone`() {
        val j = journal.copy(step = Step.DONE, done = listOf("git"), failed = mapOf("htop" to "missing"))
        assertNull(Journal.readKept(base))
        Journal.writeKept(base, j)
        assertNull(Journal.read(base), "kept isn't the live journal")
        assertNull(SystemCarry.recover(base))
        assertEquals(j, Journal.readKept(base))
        Journal.writeKept(base, null)
        assertNull(Journal.readKept(base))
    }

    @Test
    fun `a system set aside next to a current one is refused rather than overwritten`() {
        oldSystem()
        stagedSystem()
        File(base, SystemCarry.OLD).mkdirs()
        assertFailsWith<IOException> { SystemCarry.swap(base, journal) }
        assertTrue(File(current, "root/.bashrc").exists())
    }

    @Test
    fun `an old system whose delete failed is cleared before the next update, so it can't block it`() {
        oldSystem()
        put(File(base, SystemCarry.OLD), "usr/bin/stuck", "x")
        stagedSystem()
        Journal.write(base, journal.copy(step = Step.DONE))
        // On start (and before an update): the leftover goes to the trash, the staged copy goes, the journal stays.
        assertEquals(Step.DONE, SystemCarry.recover(base)?.step)
        assertFalse(File(base, SystemCarry.OLD).exists())
        assertFalse(File(base, SystemCarry.STAGED).exists())
        assertTrue(File(current, "root/.bashrc").exists())
        stagedSystem()
        SystemCarry.swap(base, journal)
        assertEquals("print('hi')\n", File(current, "root/project/main.py").readText())
    }

    @Test
    fun `links planted in a backup folder of the same name can't redirect the backup`() {
        val old = oldSystem()
        // A program made the folder ahead of time, with links where the backup's folders go.
        link(File(old, "root/locus-backup/${journal.stamp}/usr-local"), appData.path)
        link(File(old, "root/locus-backup/${journal.stamp}/etc"), appData.path)
        stagedSystem()
        // The move onto a link fails instead of following it: nothing reaches Locus's data, and the update stops for a retry.
        assertFailsWith<IOException> { SystemCarry.swap(base, journal) }
        assertEquals(listOf("locus.db"), appData.list()!!.toList())
        assertTrue(File(current, "root/project/main.py").exists())
        // A new stamp can't be guessed ahead of time.
        assertTrue(Journal.newStamp() != Journal.newStamp())
    }

    @Test
    fun `a system with something in its home is never one to unpack over`() {
        val root = File(base, "sys").apply { mkdirs(); File(this, "root").mkdirs(); File(this, "home").mkdirs() }
        assertFalse(CarryFiles.hasUserData(root))
        put(root, "root/.ash_history", "ls")
        assertTrue(CarryFiles.hasUserData(root))
        File(root, "root/.ash_history").delete()
        File(root, "home").delete()
        link(File(root, "home"), "/workspace")
        assertTrue(CarryFiles.hasUserData(root))
    }

    @Test
    fun `releases sort by number, not as text`() {
        assertEquals("3.24.3", listOf("3.9.0", "3.24.3", "3.10.1").maxWithOrNull(SystemFiles.VERSION_ORDER))
    }
}

package dev.locus.core.linux

import dev.locus.core.linux.SystemCarry.Journal
import dev.locus.core.linux.SystemCarry.Step
import dev.locus.core.model.FileTrees
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An update or reinstall driven end to end (docs/design/linux-setup.md, "Updates keep your home"), with
 * the download, the unpack and what runs in Linux faked: the home survives a failure or a cancel before
 * the swap (old system kept) and after it started (finished, never rolled back), and a system found with
 * a home but no marker is carried into the new image rather than unpacked over.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SystemReplaceTest {
    private val tmp: File = Files.createTempDirectory("replace").toFile().canonicalFile
    private val base = File(tmp, "linux").apply { mkdirs() }
    private val current get() = File(base, SystemCarry.CURRENT)
    private val staged get() = File(base, SystemCarry.STAGED)
    private val archive get() = File(base, "rootfs.tar.gz")

    /** What [SystemReplace] set the status to when an update didn't finish. */
    private val restored = LinuxStatus.Failed("initial status")
    private val status = MutableStateFlow<LinuxStatus>(LinuxStatus.Ready)
    private val calls = mutableListOf<String>()

    private var fetchFails: Throwable? = null
    private var unpackFails: Throwable? = null
    private var unpackSuspends = false
    private var configureFailures = 0
    private var onConfigure: () -> Unit = {}

    private val replacer = SystemReplace(
        base = base,
        files = SystemFiles(base),
        status = status,
        stopAll = {
            // Nothing new may start in the old system once the update is under way.
            assertTrue(status.value is LinuxStatus.Installing)
            calls += "stopAll"
        },
        fetch = { into ->
            calls += "fetch"
            into.writeText("archive")
            fetchFails?.let { throw it }
        },
        unpack = { _, into ->
            calls += "unpack"
            put(into, "etc/alpine-release", "3.25.0\n")
            put(into, "etc/apk/world", "alpine-baselayout\nalpine-keys\napk-tools\nbusybox\nmusl-utils\n")
            unpackFails?.let { throw it }
            if (unpackSuspends) awaitCancellation()
            put(into, "usr/bin/busybox", "new busybox")
            File(into, "root").mkdirs()
            File(into, "home").mkdirs()
        },
        configure = {
            calls += "configure"
            onConfigure()
            if (configureFailures > 0) {
                configureFailures--
                throw IOException("configure failed")
            }
        },
        initialStatus = { restored },
    )

    private val plan = Journal(stamp = "2026-12-17-1200-abc123", from = "3.24.3", to = "3.25.0", step = Step.PLANNED, packages = listOf("git"))

    @After
    fun cleanup() {
        FileTrees.delete(tmp)
    }

    private fun put(root: File, path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    /** An installed 3.24 system the user worked in, with its marker. */
    private fun oldSystem(marked: Boolean = true) {
        put(current, "etc/alpine-release", "3.24.3\n")
        put(current, "etc/apk/world", "alpine-baselayout\nalpine-keys\napk-tools\nbusybox\nmusl-utils\ngit\n")
        put(current, "etc/profile.d/mine.sh", "export EDITOR=nano\n")
        put(current, "root/project/main.py", "print('hi')\n")
        put(current, "home/ana/notes.txt", "notes")
        if (marked) File(base, SystemFiles.MARKER_PREFIX + "3.24.3").writeText("3.24.3")
    }

    private fun markers() = SystemFiles(base).markers().map { it.name }.sorted()

    private fun assertOldSystemUntouched() {
        assertEquals("3.24.3\n", File(current, "etc/alpine-release").readText())
        assertEquals("export EDITOR=nano\n", File(current, "etc/profile.d/mine.sh").readText())
        assertEquals("print('hi')\n", File(current, "root/project/main.py").readText())
        assertEquals("notes", File(current, "home/ana/notes.txt").readText())
        assertEquals(listOf(SystemFiles.MARKER_PREFIX + "3.24.3"), markers())
        // The half-made new system, the download and the journal are gone: the next update starts clean.
        assertFalse(FileTrees.exists(staged))
        assertFalse(archive.exists())
        assertNull(Journal.read(base))
        assertFalse(FileTrees.exists(File(base, SystemCarry.OLD)))
        assertEquals(restored, status.value)
        assertFalse("configure" in calls)
    }

    private fun assertHomeInNewSystem() {
        assertEquals("3.25.0\n", File(current, "etc/alpine-release").readText())
        assertEquals("print('hi')\n", File(current, "root/project/main.py").readText())
        assertEquals("notes", File(current, "home/ana/notes.txt").readText())
        assertEquals(listOf(SystemFiles.MARKER_PREFIX + "3.25.0"), markers())
        assertFalse(FileTrees.exists(staged))
        assertFalse(FileTrees.exists(File(base, SystemCarry.OLD)))
        assertFalse(archive.exists())
    }

    @Test
    fun `an update stops Linux, then carries the home into the new image and marks the new release`() = runTest {
        oldSystem()
        val done = replacer.replaceChecked(plan, "3.25.0")

        assertEquals(listOf("stopAll", "fetch", "unpack", "configure"), calls)
        assertHomeInNewSystem()
        assertEquals("export EDITOR=nano\n", File(current, "root/locus-backup/${plan.stamp}/etc/profile.d/mine.sh").readText())
        assertEquals(Step.REINSTALLING, done.step)
        assertEquals(done, Journal.read(base))
        assertEquals(listOf("git"), done.pendingPackages)
        assertEquals(LinuxStatus.Ready, status.value)
        // The old system's leftovers are emptied once the update is done.
        assertTrue(base.list()!!.none { it.startsWith(SystemCarry.TRASH) })
    }

    @Test
    fun `a download that fails its checksum leaves the old system as it was`() = runTest {
        oldSystem()
        fetchFails = ChecksumException("0000")
        assertFailsWith<ChecksumException> { replacer.replaceChecked(plan, "3.25.0") }

        assertEquals(listOf("stopAll", "fetch"), calls)
        assertOldSystemUntouched()
    }

    @Test
    fun `an unpack that fails partway leaves the old system as it was`() = runTest {
        oldSystem()
        unpackFails = IOException("disk full")
        assertFailsWith<IOException> { replacer.replaceChecked(plan, "3.25.0") }

        assertEquals(listOf("stopAll", "fetch", "unpack"), calls)
        assertOldSystemUntouched()
    }

    @Test
    fun `a cancel before the swap leaves the old system as it was`() = runTest {
        oldSystem()
        unpackSuspends = true
        val job = launch { replacer.replaceChecked(plan, "3.25.0") }
        runCurrent()
        // Stopped with the new system half unpacked beside the old one, and the journal saying so.
        assertTrue(FileTrees.exists(staged))
        assertEquals(Step.PLANNED, Journal.read(base)?.step)

        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertOldSystemUntouched()
    }

    @Test
    fun `a failure after the swap started is finished, never rolled back`() = runTest {
        oldSystem()
        // The swap's renames are done; writing Locus's files into the new system fails once.
        configureFailures = 1
        assertFailsWith<IOException> { replacer.replaceChecked(plan, "3.25.0") }

        // Finished on the spot: the home is in the new system, which has Locus's files and its marker.
        assertEquals(listOf("stopAll", "fetch", "unpack", "configure", "configure"), calls)
        assertHomeInNewSystem()
        assertEquals(Step.REINSTALLING, Journal.read(base)?.step)
        assertEquals(restored, status.value)
    }

    @Test
    fun `a swap that can't be finished now is left for the next start, with the home not lost`() = runTest {
        oldSystem()
        configureFailures = 2
        assertFailsWith<IOException> { replacer.replaceChecked(plan, "3.25.0") }

        // The renames are done and the journal still says swapping, so the next start finishes it.
        assertEquals(Step.SWAPPING, Journal.read(base)?.step)
        assertTrue(SystemFiles(base).stoppedPartway())
        assertEquals("print('hi')\n", File(current, "root/project/main.py").readText())
        assertEquals(restored, status.value)

        replacer.recover()
        assertHomeInNewSystem()
        assertEquals(Step.REINSTALLING, Journal.read(base)?.step)
    }

    @Test
    fun `a cancel during the swap doesn't stop it halfway`() = runTest {
        oldSystem()
        val job = launch { replacer.replaceChecked(plan, "3.25.0") }
        onConfigure = { job.cancel() }
        job.join()

        assertTrue(job.isCancelled)
        assertHomeInNewSystem()
        assertEquals(Step.REINSTALLING, Journal.read(base)?.step)
    }

    @Test
    fun `a system with a home but no marker is carried into the new image, never unpacked over`() = runTest {
        oldSystem(marked = false)
        assertFalse(replacer.needsFreshInstall("3.25.0"))

        assertEquals(listOf("stopAll", "fetch", "unpack", "configure"), calls)
        assertHomeInNewSystem()
        val journal = Journal.read(base)!!
        assertEquals(Step.REINSTALLING, journal.step)
        // The packages the user added to the orphaned system are installed again.
        assertEquals(listOf("git"), journal.packages)
        assertEquals(LinuxStatus.Ready, status.value)
    }

    @Test
    fun `a marked system needs no install, and one with nothing of the user's is installed fresh`() = runTest {
        oldSystem()
        status.value = LinuxStatus.NotInstalled
        assertFalse(replacer.needsFreshInstall("3.24.3"))
        assertEquals(LinuxStatus.Ready, status.value)

        FileTrees.delete(base)
        File(current, "root").mkdirs()
        put(current, "etc/alpine-release", "3.24.3\n")
        assertTrue(replacer.needsFreshInstall("3.25.0"))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `an update while Linux can't run here is refused before anything stops`() = runTest {
        oldSystem()
        status.value = LinuxStatus.Unavailable("no seccomp")
        assertFailsWith<EngineStateException> { replacer.replaceChecked(plan, "3.25.0") }

        assertTrue(calls.isEmpty())
        assertEquals("3.24.3\n", File(current, "etc/alpine-release").readText())
    }

    @Test
    fun `an update that stopped before swapping is dropped before the next one starts`() = runTest {
        oldSystem()
        put(staged, "etc/alpine-release", "half\n")
        Journal.write(base, plan.copy(stamp = "older"))
        val done = replacer.replaceChecked(plan, "3.25.0")

        assertEquals(plan.stamp, done.stamp)
        assertHomeInNewSystem()
    }
}

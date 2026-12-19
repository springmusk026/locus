package dev.locus.core.data.linux

import dev.locus.core.linux.ApkWorld
import dev.locus.core.linux.LinuxInventory
import dev.locus.core.linux.SystemCarry
import org.junit.Test
import kotlin.test.assertEquals

/** Packages recorded as the user's own (world, an update's journal) that aren't installed now. */
class MissingPackagesTest {

    private val base = LinuxInventory.BASE_SYSTEM

    private fun journal(step: SystemCarry.Step = SystemCarry.Step.REINSTALLING) = SystemCarry.Journal(
        stamp = "2026-12-19-101500-abc123",
        from = "3.24.3",
        to = "3.25.0",
        step = step,
        packages = listOf("git", "ripgrep", "oldpkg", "so:libfoo.so.1"),
        agents = listOf("claude-acp"),
        done = listOf("git"),
        failed = mapOf("oldpkg" to LinuxUpdateReport.REASON_MISSING, "agent:claude-acp" to "npm ERR! network"),
    )

    @Test
    fun `world entries with no package installed are missing, in world's order`() {
        // An apk add that stopped leaves its name in world with nothing in the database.
        val world = ApkWorld.added("busybox\nalpine-baselayout\ngit\nhtop\nripgrep\n", base)
        val missing = MissingPackages.of(world, journal = null, installed = setOf("busybox", "alpine-baselayout", "git"))
        assertEquals(listOf(MissingPackage("htop"), MissingPackage("ripgrep")), missing)
    }

    @Test
    fun `pins and tags in world are matched by name`() {
        val world = ApkWorld.added("python3=3.12.8-r1 nodejs>=20 ripgrep@edge !vim .build-deps htop<4", base)
        val missing = MissingPackages.of(world, journal = null, installed = setOf("python3", "nodejs"))
        assertEquals(listOf("ripgrep", "htop"), missing.map { it.name })
    }

    @Test
    fun `provides are never missing from world alone`() {
        val world = ApkWorld.added("so:libssl.so.3 cmd:rg pc:zlib git", base)
        assertEquals(listOf("git"), MissingPackages.of(world, journal = null, installed = emptySet()).map { it.name })
    }

    @Test
    fun `the journal adds what an update didn't put back, with why, and never its agents`() {
        val missing = MissingPackages.of(world = emptyList(), journal = journal(), installed = setOf("git"))
        assertEquals(
            listOf(
                MissingPackage("ripgrep"),
                MissingPackage("oldpkg", ReinstallFailure("oldpkg", ReinstallProblem.Missing)),
                // A provide the journal recorded can't be matched by name, so it stays until it's put back.
                MissingPackage("so:libfoo.so.1"),
            ),
            missing,
        )
    }

    @Test
    fun `a finished update's failures still count, and an installed one doesn't`() {
        val done = journal(SystemCarry.Step.DONE).copy(done = listOf("git", "ripgrep", "so:libfoo.so.1"))
        assertEquals(listOf("oldpkg"), MissingPackages.of(emptyList(), done, installed = setOf("git", "ripgrep")).map { it.name })
        // The user installed it another way since: not missing.
        assertEquals(emptyList(), MissingPackages.of(emptyList(), done, installed = setOf("oldpkg")))
    }

    @Test
    fun `a journal before the swap is the old system's, so it adds nothing`() {
        for (step in listOf(SystemCarry.Step.PLANNED, SystemCarry.Step.SWAPPING)) {
            assertEquals(emptyList(), MissingPackages.of(emptyList(), journal(step), installed = emptySet()), "$step")
        }
    }

    @Test
    fun `a name in both world and the journal is listed once, and the journal's reason wins over this session's`() {
        // Every run writes the journal, so for a package it lists, the journal is never older.
        val missing = MissingPackages.of(
            world = listOf("oldpkg", "htop"),
            journal = journal(),
            installed = setOf("git"),
            lastFailed = mapOf("oldpkg" to LinuxUpdateReport.REASON_TIMED_OUT, "htop" to "ERROR: htop-3.3: BAD signature"),
        )
        assertEquals(
            listOf(
                MissingPackage("oldpkg", ReinstallFailure("oldpkg", ReinstallProblem.Missing)),
                MissingPackage("htop", ReinstallFailure("htop", ReinstallProblem.Failed, "ERROR: htop-3.3: BAD signature")),
                MissingPackage("ripgrep"),
                MissingPackage("so:libfoo.so.1"),
            ),
            missing,
        )
    }

    @Test
    fun `a world entry another package provides is installed`() {
        // `apk add pkgconfig` installs pkgconf, which provides pkgconfig; world keeps the name asked for.
        val installed = LinuxInventory.parseInstalledDb("P:pkgconf\nV:2.3.0-r0\np:pkgconfig=2.3.0 cmd:pkg-config=2.3.0-r0\n")
            .flatMap { listOf(it.name) + it.provides }.toSet()
        assertEquals(emptyList(), MissingPackages.of(listOf("pkgconfig"), journal = null, installed = installed))
        // A provide the journal recorded is matched the same way.
        val j = journal().copy(packages = listOf("cmd:pkg-config"), done = emptyList(), failed = emptyMap())
        assertEquals(emptyList(), MissingPackages.of(emptyList(), j, installed))
    }

    @Test
    fun `a package this session put back is never missing`() {
        assertEquals(listOf("htop"), MissingPackages.of(listOf("odd-alias", "htop"), journal = null, installed = emptySet(), lastDone = setOf("odd-alias")).map { it.name })
    }
}

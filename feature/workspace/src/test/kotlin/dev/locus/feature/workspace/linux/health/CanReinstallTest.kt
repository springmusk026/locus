package dev.locus.feature.workspace.linux.health

import dev.locus.core.data.linux.MissingPackage
import dev.locus.core.data.linux.ReinstallFailure
import dev.locus.core.data.linux.ReinstallProblem
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Reinstall is offered for a missing package unless Alpine no longer has it (docs/design/linux-setup.md, "Missing packages"). */
class CanReinstallTest {
    @Test
    fun `offered until Alpine turns out not to have it`() {
        assertTrue(canReinstall(MissingPackage("git")), "not tried yet")
        ReinstallProblem.entries.filter { it != ReinstallProblem.Missing }.forEach {
            assertTrue(canReinstall(MissingPackage("git", ReinstallFailure("git", it))), "$it can be tried again")
        }
        assertFalse(canReinstall(MissingPackage("python2", ReinstallFailure("python2", ReinstallProblem.Missing))))
    }
}

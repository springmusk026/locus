package dev.locus.core.data.remote

import dev.locus.core.data.repository.KeysClosedException
import dev.locus.core.testing.TestVault
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The saved keys closing before or right after a login: nothing goes up unchecked, and what's on the machine still comes back. */
class RemoteClosedKeysTest {
    private val vault = TestVault(open = true)
    private var closeAtLogin = false
    private val h = RemoteHarness(vault) { if (closeAtLogin) vault.setOpen(false) }

    @After
    fun tearDown() = h.close()

    @Test
    fun `linking checks the files first, so it doesn't start`() = runBlocking<Unit> {
        h.setUp()
        vault.setOpen(false)
        assertFailsWith<KeysClosedException> { h.graph.remote.preview(h.project.folder, "h1", "~/locus/app") }
        assertFailsWith<KeysClosedException> { h.graph.remote.link(h.project.id, h.project.folder, "h1", h.remoteFolder.path) }
        assertFalse(h.remoteFolder.exists())
        assertEquals(emptyMap(), h.graph.settingsRepository.current().projectRemotes)

        vault.setOpen(true)
        h.link()
        assertEquals("first\n", h.machine("a.txt").readText())
    }

    @Test
    fun `a command isn't run and nothing is copied there`() = runBlocking<Unit> {
        h.setUp()
        h.link()
        h.phone("a.txt").writeText("second\n")
        closeAtLogin = true
        assertFailsWith<KeysClosedException> { h.call("run_command", "command" to "touch ran") }
        vault.setOpen(true)
        assertFailsWith<KeysClosedException> { h.graph.remote.syncOnce(h.project.id, h.project.folder, up = true) }
        assertEquals("first\n", h.machine("a.txt").readText())
        assertFalse(h.machine("ran").exists())

        closeAtLogin = false
        vault.setOpen(true)
        h.call("run_command", "command" to "touch ran")
        assertEquals("second\n", h.machine("a.txt").readText())
        assertTrue(h.machine("ran").exists())
    }

    @Test
    fun `changes made on the machine still come back`() = runBlocking<Unit> {
        h.setUp()
        h.link()
        h.machine("made-there.txt").writeText("there\n")
        closeAtLogin = true
        h.graph.remote.syncOnce(h.project.id, h.project.folder, up = false)
        assertEquals("there\n", h.phone("made-there.txt").readText())
    }
}

package dev.locus.feature.workspace

import dev.locus.core.data.repository.WorkspaceEntry
import dev.locus.core.model.ConnectedFolder
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The page back peeks at in the Workspace (docs/design/design-system.md, "Page motion"): a file's folder,
 * the trash's folder, a folder's parent with its listing from earlier (or loading), and up showing that
 * listing at once.
 */
class WorkspacePagesTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private fun WorkspaceUiState.paths() = entries.map { it.path }.toSet()

    @Test
    fun `back peeks at the folder under a file and the trash, and at a listed parent`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            g.workspace.resolve("garden/notes/plan.md").apply { parentFile?.mkdirs() }.writeText("# Plan")
            g.workspace.resolve("top.txt").writeText("top")
            val vm = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))
            val root = vm.uiState.first { s -> !s.loading && s.entries.any { it.name == "garden" } }
            assertNull(vm.upState(), "at the top, back is the app's")

            vm.open(root.entries.first { it.name == "garden" })
            // A folder not listed yet loads; it never shows the folder it was opened from.
            assertTrue(vm.uiState.value.loading)
            assertTrue(vm.uiState.value.entries.isEmpty())
            val peekRoot = assertNotNull(vm.upState())
            assertEquals(WorkspacePage("."), WorkspacePage.of(peekRoot))
            assertFalse(peekRoot.loading, "the root was listed: its listing, not loading")
            assertEquals(root.paths(), peekRoot.paths())

            val garden = vm.uiState.first { s -> !s.loading && s.entries.any { it.name == "notes" } }
            vm.open(garden.entries.first { it.name == "notes" })
            val notes = vm.uiState.first { s -> !s.loading && s.entries.any { it.name == "plan.md" } }
            vm.open(notes.entries.first { it.name == "plan.md" })
            val file = vm.uiState.first { it.openFile != null }
            assertEquals(WorkspacePage(notes.folder, file = file.openFile?.path), WorkspacePage.of(file))

            // File -> its folder, whose entries are still in the state.
            val underFile = assertNotNull(vm.upState())
            assertNull(underFile.openFile)
            assertEquals(WorkspacePage(notes.folder), WorkspacePage.of(underFile))
            assertEquals(notes.paths(), underFile.paths())
            assertTrue(vm.up())
            assertNull(vm.uiState.value.openFile)

            // Trash -> its folder.
            vm.showTrash(true)
            val underTrash = assertNotNull(vm.upState())
            assertEquals(WorkspacePage(notes.folder), WorkspacePage.of(underTrash))
            assertTrue(vm.up())
            assertFalse(vm.uiState.value.showTrash)

            // Folder -> parent: up shows the parent's listing at once, as the peek did, and still refreshes.
            assertEquals(garden.paths(), assertNotNull(vm.upState()).paths())
            assertTrue(vm.up())
            val shown = vm.uiState.value
            assertEquals(garden.folder, shown.folder)
            assertFalse(shown.loading)
            assertEquals(garden.paths(), shown.paths())
            g.workspace.resolve("garden/new.txt").writeText("new")
            vm.uiState.first { s -> s.entries.any { it.name == "new.txt" } }
        } finally {
            host.clear()
        }
    }

    @Test
    fun `back from a file opened from elsewhere is the app's`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            g.workspace.resolve("notes/plan.md").apply { parentFile?.mkdirs() }.writeText("# Plan")
            val vm = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))
            vm.openFromOutside("notes/plan.md")
            // Loading it is already its page, so it doesn't move when it arrives.
            assertEquals(WorkspacePage(".", file = "notes/plan.md"), WorkspacePage.of(vm.uiState.value))
            val open = vm.uiState.first { it.openFile != null && it.opening == null }
            assertEquals(WorkspacePage(".", file = "notes/plan.md"), WorkspacePage.of(open))
            assertFalse(vm.canGoUp(open))
            assertNull(vm.upState(open))
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a parent not listed this session peeks loading`() {
        val entry = WorkspaceEntry("a/b/c.txt", "c.txt", isDirectory = false, size = 1, modified = 0)
        val state = WorkspaceUiState(folder = "a/b", entries = listOf(entry), loading = false)
        val under = assertNotNull(pageUnder(state, FolderListings()))
        assertEquals("a", under.folder)
        assertTrue(under.loading)
        assertTrue(under.entries.isEmpty(), "never the child's entries under the parent's name")

        val listings = FolderListings().apply { record("a", listOf(WorkspaceEntry("a/b", "b", isDirectory = true, size = 0, modified = 0))) }
        val cached = assertNotNull(pageUnder(state, listings))
        assertFalse(cached.loading)
        assertEquals(listOf("a/b"), cached.entries.map { it.path })
        assertNull(pageUnder(WorkspaceUiState(), listings), "nothing under the workspace's top")
    }

    @Test
    fun `up from a connected folder's top is the workspace, deeper it's the parent`() {
        val connected = listOf(ConnectedFolderRow(ConnectedFolder("f1", "receipts", "content://tree/receipts")))
        val top = WorkspaceUiState(folder = "folders/receipts", connected = connected)
        assertEquals(".", parentOf(top))
        assertEquals(WorkspacePage("."), WorkspacePage.of(assertNotNull(pageUnder(top, FolderListings()))))
        assertEquals("folders/receipts", parentOf(top.copy(folder = "folders/receipts/2025")))
        assertEquals("garden", parentOf(WorkspaceUiState(folder = "garden/notes")))
        assertEquals(".", parentOf(WorkspaceUiState(folder = "garden")))
    }

    @Test
    fun `pages deepen by folder, and by one for the trash or a file`() {
        assertEquals(0, WorkspacePage(".").depth)
        assertEquals(1, WorkspacePage(".", trash = true).depth)
        assertEquals(2, WorkspacePage("garden/notes").depth)
        assertEquals(3, WorkspacePage("garden/notes", file = "garden/notes/plan.md").depth)
        assertEquals(2, WorkspacePage("folders/receipts").depth)
    }

    @Test
    fun `only the most recent folders' listings are kept`() {
        val listings = FolderListings(size = 2)
        listings.record("a", emptyList())
        listings.record("b", emptyList())
        listings.record("a", emptyList()) // seen again: kept as the newest
        listings.record("c", emptyList())
        assertNotNull(listings["a"])
        assertNull(listings["b"])
        assertNotNull(listings["c"])
    }
}

package dev.locus.feature.workspace

import dev.locus.core.designsystem.UiText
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

/** Deleting from the workspace offers Undo, which restores the file from the trash. */
class WorkspaceViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    @Test
    fun `a recent file from Home opens in the viewer, and back from it leaves the screen`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val file = g.workspace.resolve("garden-app/notes/plan.md")
            file.parentFile?.mkdirs()
            file.writeText("# Plan\nWater the tomatoes.")
            val vm = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))

            vm.openFromOutside("garden-app/notes/plan.md")
            // Until it's read, the screen shows the file loading rather than the folder list.
            assertEquals("garden-app/notes/plan.md", vm.uiState.value.opening)
            val open = vm.uiState.first { it.openFile != null && it.opening == null }.openFile!!
            assertEquals("garden-app/notes/plan.md", open.path)
            assertEquals("plan.md", open.name)
            // Opening again (a rotation re-runs the screen's effect) changes nothing.
            vm.openFromOutside("garden-app/notes/plan.md")
            // Back closes the screen (returns to Home), not to the folder list.
            assertFalse(vm.up())
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a file picked in the list after opening from Home closes back to the list`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            listOf("a.txt", "b.txt").forEach { g.workspace.resolve(it).apply { parentFile?.mkdirs() }.writeText(it) }
            val vm = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))
            vm.openFromOutside("a.txt")
            vm.uiState.first { it.openFile?.path == "a.txt" }
            val b = vm.uiState.first { s -> s.entries.any { it.path == "b.txt" } }.entries.first { it.path == "b.txt" }
            vm.open(b)
            vm.uiState.first { it.openFile?.path == "b.txt" }
            assertTrue(vm.up())
            assertNull(vm.uiState.value.openFile)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a recent file that has since gone shows the list with a message, not a blank viewer`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            g.workspace.resolve("kept.txt").apply { parentFile?.mkdirs() }.writeText("still here")
            val vm = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))

            vm.openFromOutside("old/report.pdf")
            val gone = vm.uiState.first { it.message != null && it.opening == null }
            assertNull(gone.openFile)
            assertEquals(UiText.Res(R.string.workspace_files_gone, "report.pdf"), gone.message)
            // The list is there to pick from, and back leaves as from the root.
            assertTrue(vm.uiState.first { !it.loading }.entries.any { it.path == "kept.txt" })
            assertFalse(vm.up())
            // A path outside the workspace is treated the same way, never opened.
            val vm2 = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))
            vm2.openFromOutside("../../etc/passwd")
            assertNull(vm2.uiState.first { it.message != null }.openFile)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `emptying the trash deletes everything in it and says how many`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            listOf("a.txt", "b.txt", "keep.txt").forEach { g.workspace.resolve(it).apply { parentFile?.mkdirs() }.writeText(it) }
            val vm = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))
            vm.delete("a.txt")
            vm.uiState.first { it.undoTrashId != null }
            vm.messageShown()
            vm.delete("b.txt")
            vm.uiState.first { it.undoTrashId != null }
            assertEquals(2, g.workspaceRepository.trash().size)

            vm.emptyTrash()
            vm.uiState.first { it.message == UiText.Plural(R.plurals.workspace_trash_emptied, 2) }
            assertTrue(g.workspaceRepository.trash().isEmpty())
            assertTrue(g.workspace.resolve("keep.txt").exists(), "files outside the trash stay")
        } finally {
            host.clear()
        }
    }

    @Test
    fun `emptying the trash says what couldn't be deleted, and keeps showing it`() = runTest {
        val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        var stuck: java.io.File? = null
        try {
            listOf("a.txt", "b.txt").forEach { g.workspace.resolve(it).apply { parentFile?.mkdirs() }.writeText(it) }
            val vm = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))
            for (name in listOf("a.txt", "b.txt")) {
                vm.delete(name)
                vm.uiState.first { it.undoTrashId != null }
                vm.messageShown()
            }
            val kept = g.workspaceRepository.trash().first { it.originalPath == "b.txt" }
            stuck = java.io.File(g.workspace.trashFolder, kept.id).also { assertTrue(it.setWritable(false)) }

            vm.emptyTrash()
            val after = vm.uiState.first { it.message != null }
            assertEquals(UiText.Plural(R.plurals.workspace_trash_left, 1, 1, 1), after.message)
            assertEquals(listOf(kept.id), vm.uiState.first { it.trash.size == 1 }.trash.map { it.id })
        } finally {
            stuck?.setWritable(true)
            host.clear()
        }
    }

    @Test
    fun `a delete can be undone from its message`() = runTest {
        try {
            // The repository's file work runs on the test dispatcher, so waiting on uiState is enough.
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val file = g.workspace.resolve("notes.txt")
            file.parentFile?.mkdirs()
            file.writeText("buy milk")
            val vm = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))

            vm.delete("notes.txt")
            val deleted = vm.uiState.first { it.undoTrashId != null }
            assertFalse(file.exists())
            val undo = assertNotNull(deleted.undoTrashId)
            assertEquals(UiText.Res(R.string.workspace_files_moved_to_trash), deleted.message)

            vm.messageShown()
            assertNull(vm.uiState.value.undoTrashId)
            vm.restore(undo)
            val restored = vm.uiState.first { it.message == UiText.Res(R.string.workspace_files_restored, "notes.txt") }
            assertEquals("buy milk", file.readText())
            assertNull(restored.undoTrashId)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `deleting from a connected folder asks first, a workspace file goes to Trash at once`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val dir = java.io.File(g.root, "phone/Download/Receipts").apply { mkdirs() }
            val receipt = java.io.File(dir, "march.pdf").apply { writeText("%PDF-1.7") }
            val uri = g.folderGrants.uriOf(dir)
            g.connectedFolders.connect(uri, "receipts", readOnly = false, source = g.connectedFolders.describe(uri).source)
            val vm = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io, folders = g.connectedFolders))
            vm.uiState.first { s -> s.connected.any { it.folder.name == "receipts" } }

            // It's the person's own file: nothing is deleted until they confirm.
            vm.requestDelete("folders/receipts/march.pdf")
            val asking = assertNotNull(vm.uiState.value.confirmingDelete)
            assertEquals("march.pdf", asking.name)
            assertEquals("Phone storage › Documents/Receipts", asking.folder)
            assertTrue(receipt.exists())
            vm.cancelDelete()
            assertNull(vm.uiState.value.confirmingDelete)
            assertTrue(receipt.exists())

            vm.requestDelete("folders/receipts/march.pdf")
            vm.confirmDelete()
            val deleted = vm.uiState.first { it.undoTrashId != null }
            assertFalse(receipt.exists())
            assertEquals(UiText.Res(R.string.workspace_files_deleted_connected), deleted.message)
            vm.messageShown()

            // A workspace file has Trash and Undo, so it doesn't ask.
            val notes = g.workspace.resolve("notes.txt").apply { parentFile?.mkdirs(); writeText("buy milk") }
            vm.requestDelete("notes.txt")
            assertNull(vm.uiState.value.confirmingDelete)
            vm.uiState.first { it.undoTrashId != null }
            assertFalse(notes.exists())
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a protected PDF's password stays with the open file, in memory only, and goes when it's closed`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            listOf("locked.pdf", "other.pdf").forEach { g.workspace.resolve(it).apply { parentFile?.mkdirs() }.writeBytes("%PDF-1.7".toByteArray()) }
            val vm = host.add(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))
            val entries = vm.uiState.first { s -> s.entries.size >= 2 }.entries
            vm.open(entries.first { it.path == "locked.pdf" })
            val locked = vm.uiState.first { it.openFile?.path == "locked.pdf" }.openFile!!
            assertNull(vm.pdfPasswordFor(locked))

            vm.givePdfPassword(locked, "hunter2")
            // The viewer leaves composition (another screen on top) and comes back: the view model still has it.
            assertEquals("hunter2", vm.pdfPasswordFor(locked))
            // Not in the screen's state, and never printed.
            assertFalse("hunter2" in vm.uiState.value.toString())
            assertFalse("hunter2" in vm.pdfPassword.value.toString())
            // The view model takes no SavedStateHandle: nothing of it goes to the saved-state Bundle.
            assertTrue(WorkspaceViewModel::class.java.constructors.all { c -> c.parameterTypes.none { it.name == "androidx.lifecycle.SavedStateHandle" } })

            // Closed: gone. The same file opened again asks again.
            assertTrue(vm.up())
            testScheduler.runCurrent()
            assertNull(vm.pdfPassword.value)
            vm.open(entries.first { it.path == "locked.pdf" })
            val again = vm.uiState.first { it.openFile != null }.openFile!!
            assertNull(vm.pdfPasswordFor(again))
            assertNull(vm.pdfPasswordFor(locked))

            // Replaced by another file: not handed to it, and dropped.
            vm.givePdfPassword(again, "hunter2")
            vm.open(entries.first { it.path == "other.pdf" })
            val other = vm.uiState.first { it.openFile?.path == "other.pdf" }.openFile!!
            assertNull(vm.pdfPasswordFor(other))
            testScheduler.runCurrent()
            assertNull(vm.pdfPassword.value)
            // A password for a file that isn't the open one is refused.
            vm.givePdfPassword(again, "hunter2")
            assertNull(vm.pdfPassword.value)
        } finally {
            host.clear()
        }
    }
}

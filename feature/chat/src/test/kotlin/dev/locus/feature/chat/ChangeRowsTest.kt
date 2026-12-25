package dev.locus.feature.chat

import dev.locus.core.data.repository.FileEdit
import dev.locus.core.data.repository.TrackedChange
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The changes card's compact rows: the tag, the counts or words, the short folder and TalkBack's label. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChangeRowsTest {

    private val locale = Locale.getDefault()

    @Before fun english() = Locale.setDefault(Locale.US)

    @After fun restore() = Locale.setDefault(locale)

    private fun change(
        path: String = "dayledger/app/src/core/data/backup/BackupValidation.kt",
        kind: TrackedChange.Kind = TrackedChange.Kind.MODIFIED,
        added: Int = 12,
        removed: Int = 3,
        binary: Boolean = false,
        dir: Boolean = false,
        undone: Boolean = false,
        canUndo: Boolean = true,
        tools: List<String> = emptyList(),
    ) = TrackedChange(
        1, "t", path, kind, added, removed, null, binary = binary, isDirectory = dir, undone = undone, canUndo = canUndo,
        edits = tools.mapIndexed { i, tool -> FileEdit(path, "k$i", tool, i.toLong(), added, removed) },
    )

    @Test
    fun `each change gets its tag, moves and copies told from new files by the tool`() {
        assertEquals(ChangeTag.MODIFIED, changeTag(change()))
        assertEquals(ChangeTag.NEW, changeTag(change(kind = TrackedChange.Kind.CREATED, tools = listOf("write_file"))))
        assertEquals(ChangeTag.NEW, changeTag(change(kind = TrackedChange.Kind.CREATED)), "no history (an old row): just new")
        assertEquals(ChangeTag.DELETED, changeTag(change(kind = TrackedChange.Kind.DELETED, tools = listOf("delete_path"))))
        assertEquals(ChangeTag.MOVED, changeTag(change(kind = TrackedChange.Kind.CREATED, tools = listOf("move_path"))))
        assertEquals(ChangeTag.MOVED_AWAY, changeTag(change(kind = TrackedChange.Kind.DELETED, tools = listOf("move_path"))))
        assertEquals(ChangeTag.MOVED_AWAY, changeTag(change(kind = TrackedChange.Kind.DELETED, tools = listOf("edit_file", "move_path"))), "edited, then moved away")
        assertEquals(ChangeTag.COPIED, changeTag(change(kind = TrackedChange.Kind.CREATED, tools = listOf("copy_path", "edit_file"))))
        assertEquals(ChangeTag.UNDONE, changeTag(change(kind = TrackedChange.Kind.DELETED, undone = true)))
    }

    @Test
    fun `a row says tag, counts and the last two folders, never the whole path`() {
        val text = changeRowText(testResources, change())
        assertEquals(ChangeRowText(ChangeTag.MODIFIED, 12 to 3, null, "…/data/backup"), text)
        assertEquals("Modified", changeTagLabel(testResources, text.tag))
        assertEquals(ChangeRowText(ChangeTag.NEW, 121 to 0, null, "…/data/backup"), changeRowText(testResources, change(kind = TrackedChange.Kind.CREATED, added = 121, removed = 0)))
        assertEquals(ChangeRowText(ChangeTag.DELETED, 0 to 40, null, "src"), changeRowText(testResources, change("src/old.ts", TrackedChange.Kind.DELETED, 0, 40)))
        assertNull(changeRowText(testResources, change("README.md")).folder, "a file at the top has no folder")
    }

    @Test
    fun `binary files, folders, empty edits, moves and undone changes have words or nothing instead of counts`() {
        assertEquals("Binary", changeRowText(testResources, change(binary = true, added = 0, removed = 0)).words)
        assertEquals("Folder", changeRowText(testResources, change(kind = TrackedChange.Kind.CREATED, dir = true, added = 0, removed = 0)).words)
        assertEquals(ChangeRowText(ChangeTag.MODIFIED, null, "No line changes", "…/data/backup"), changeRowText(testResources, change(added = 0, removed = 0)))
        // A move's net counts are the whole file, edited after the move or not: left off.
        assertNull(changeRowText(testResources, change(kind = TrackedChange.Kind.CREATED, added = 80, removed = 0, tools = listOf("move_path"))).counts)
        assertNull(changeRowText(testResources, change(kind = TrackedChange.Kind.CREATED, added = 80, removed = 0, tools = listOf("move_path", "edit_file"))).counts)
        assertEquals(ChangeRowText(ChangeTag.UNDONE, null, null, "…/data/backup"), changeRowText(testResources, change(undone = true)))
    }

    @Test
    fun `TalkBack reads name, tag, counts in words, folder and how it was changed`() {
        val c = change(tools = listOf("edit_file", "run_command")).copy(byCommand = true)
        assertEquals(
            "BackupValidation.kt, Modified, 12 lines added, 3 removed, in …/data/backup, Edited 2 times, By a command, Edit 1 · +12 −3, Edit 2 · +12 −3",
            changeRowLabel(testResources, c).replace(' ', ' '),
        )
        assertEquals("BackupValidation.kt, Undone, in …/data/backup", changeRowLabel(testResources, change(undone = true)).replace(' ', ' '))
        assertEquals("pic.png, Modified, Binary", changeRowLabel(testResources, change("pic.png", binary = true, added = 0, removed = 0)))
    }

    @Test
    fun `a file is on disk unless it was deleted, or made and then undone`() {
        assertTrue(changeOnDisk(change()))
        assertFalse(changeOnDisk(change(kind = TrackedChange.Kind.DELETED)))
        assertTrue(changeOnDisk(change(kind = TrackedChange.Kind.DELETED, undone = true)), "undoing a delete brings it back")
        assertFalse(changeOnDisk(change(kind = TrackedChange.Kind.CREATED, undone = true)))
    }

    @Test
    fun `files in a connected folder aren't offered to the Workspace's viewer`() {
        assertTrue(inConnectedFolder("folders/Notes/plan.md"))
        assertFalse(inConnectedFolder("garden-app/folders/plan.md"))
        assertFalse(inConnectedFolder("plan.md"))
    }

    @Test
    fun `a long list of changes folds like a reply's files`() {
        val twelve = (1..12).toList()
        assertEquals(listOf(1, 2, 3), shownFiles(twelve, expanded = false))
        assertEquals(twelve, shownFiles(twelve, expanded = true))
        assertEquals(listOf(1, 2, 3, 4), shownFiles(listOf(1, 2, 3, 4), expanded = false), "four show whole")
        assertFalse(collapsible(4))
        assertTrue(collapsible(5))
    }

    @Test
    fun `an undo that left something says how much went back and how much didn't`() {
        fun said(vararg failed: String, restored: List<String> = emptyList()) =
            undoProblemText(testResources, dev.locus.core.data.repository.UndoOutcome(restored, failed.toList()))
        assertEquals("1 file put back. 1 change couldn't be undone and still stands.", said("a", restored = listOf("b")))
        assertEquals("2 changes couldn't be undone and still stand.", said("a", "b"))
        val broke = dev.locus.core.data.repository.UndoOutcome(restored = listOf("b"), incomplete = listOf("a"))
        assertEquals(
            "1 file put back. 1 file didn't go back whole and may be missing or cut short. Look for its versions in the workspace trash.",
            undoProblemText(testResources, broke),
        )
        assertEquals("The undo didn't run, so nothing was put back. Try again.", said())
    }
}

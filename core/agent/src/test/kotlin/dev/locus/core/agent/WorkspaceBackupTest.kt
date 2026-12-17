package dev.locus.core.agent

import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.FileTrees
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The copy kept before an overwrite never reads through a link out of the workspace (#542): a coding
 * agent writing `app/locus.db` while `app` is a link to Locus's data would otherwise get the private
 * file copied into the trash, and Restore would put it into the workspace.
 */
class WorkspaceBackupTest {
    private val base: File = Files.createTempDirectory("backup").toFile().canonicalFile
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))
    private val private = File(base, "databases").apply { mkdirs(); File(this, "locus.db").writeText("SQLite format 3") }

    @AfterTest
    fun cleanup() {
        FileTrees.delete(base)
    }

    @Test
    fun `a file's copy is kept as before`() {
        val file = File(ws.base, "notes/a.md").apply { parentFile.mkdirs(); writeText("v1") }
        val entry = ws.backup(file, TrashEntry.Reason.OVERWRITTEN)
        ws.restore(entry.id)
        assertEquals("v1", file.readText())
    }

    @Test
    fun `restoring an overwritten script keeps its executable bit`() {
        // The copy used to keep the file's mode (FileTrees.copy); Undo of an overwrite put a script back without +x.
        val script = File(ws.base, "scripts/build.sh").apply { parentFile.mkdirs(); writeText("#!/bin/sh\necho hi\n") }
        Files.setPosixFilePermissions(script.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        val entry = ws.backup(script, TrashEntry.Reason.OVERWRITTEN)
        script.writeText("overwritten")
        ws.restore(entry.id)
        assertEquals("#!/bin/sh\necho hi\n", script.readText())
        assertEquals("rwxr-xr-x", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(script.toPath())))
    }

    @Test
    fun `a file reached through a linked folder is never copied`() {
        Files.createSymbolicLink(File(ws.base, "app").toPath(), private.toPath())
        assertFailsWith<Exception> { ws.backup(File(ws.base, "app/locus.db"), TrashEntry.Reason.OVERWRITTEN) }
        assertTrue(ws.trashEntries().isEmpty())
        val leaked = File(base, "trash").walkTopDown().filter { it.isFile }.any { it.readText().contains("SQLite") }
        assertTrue(!leaked, "Locus's file was copied into the trash")
    }
}

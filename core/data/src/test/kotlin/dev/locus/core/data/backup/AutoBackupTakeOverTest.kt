package dev.locus.core.data.backup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Older automatic backups in the folder are never counted by Locus itself (#861): Settings shows them, and only the
 * user's confirm records them, exactly as they were listed when the sheet opened.
 */
class AutoBackupTakeOverTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun stop() = scope.cancel()

    private fun auto(daysBefore: Int) = autoBackupName(JAN_1 - daysBefore * DAY)

    @Test fun `counting them too records only what was listed and is still there, and deletes nothing`() = runTest {
        val folder = DiskFolder(tmp.newFolder())
        val install = Install.make(tmp, scope, { folder }, keep = 1)
        val takeOver = AutoBackupTakeOver(install.store) { folder }
        listOf(auto(3), auto(2), auto(1), "locus-2026-01-01.locusbackup", "notes.txt").forEach { folder.file(it).writeText("x") }
        install.store.update { it.withRecorded(FOLDER_URI, listOf(auto(1))) }

        val shown = takeOver.unrecorded()
        assertEquals(OtherBackups(FOLDER_URI, listOf(auto(3), auto(2))), shown)

        // Meanwhile: one listed file went, a new one came, and one listed is now the file being written.
        folder.file(auto(3)).delete()
        folder.file(auto(4)).writeText("x")
        folder.file(auto(5)).writeText("x")
        install.store.update { it.copy(writing = auto(5), writingIn = FOLDER_URI) }
        takeOver.countToo(shown!!.copy(names = shown.names + auto(5)))

        assertEquals(listOf(auto(2), auto(1)), install.store.current().recorded[FOLDER_URI])
        assertEquals(listOf(auto(5), auto(4), auto(2), auto(1), "locus-2026-01-01.locusbackup", "notes.txt").sorted(), folder.list())
        assertEquals(OtherBackups(FOLDER_URI, listOf(auto(4))), takeOver.unrecorded())
    }

    @Test fun `after counting them, the next backup keeps only the number to keep`() = runTest {
        val folder = DiskFolder(tmp.newFolder())
        val install = Install.make(tmp, scope, { folder }, keep = 2)
        val takeOver = AutoBackupTakeOver(install.store) { folder }
        listOf(auto(3), auto(2), auto(1)).forEach { folder.file(it).writeText("x") }
        install.runner.run()
        // Not counted by Locus itself.
        assertEquals(listOf(auto(3), auto(2), auto(1), autoBackupName(JAN_1)).sorted(), folder.list())
        takeOver.countToo(takeOver.unrecorded()!!)
        install.now += DAY
        install.runner.run()
        assertEquals(listOf(autoBackupName(JAN_1), autoBackupName(JAN_1 + DAY)), folder.list())
    }

    @Test fun `a lost folder, a folder not in use or automatic backups off show nothing`() = runTest {
        val folder = DiskFolder(tmp.newFolder())
        folder.file(auto(1)).writeText("x")
        val install = Install.make(tmp, scope, { folder }, keep = 1)
        val takeOver = AutoBackupTakeOver(install.store) { folder }
        folder.lost = true
        assertNull(takeOver.unrecorded())
        folder.lost = false
        install.store.update { it.copy(enabled = false) }
        assertNull(takeOver.unrecorded())
        // A sheet opened for another folder records nothing in this one.
        install.store.update { it.copy(enabled = true) }
        takeOver.countToo(OtherBackups("content://tree/other", listOf(auto(1))))
        assertEquals(emptyMap(), install.store.current().recorded)
    }
}

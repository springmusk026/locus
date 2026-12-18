package dev.locus.core.data.backup

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AutoBackupRetentionTest {
    private val others = listOf(
        // Manual backups, as the save dialog names them.
        "locus-2026-01-03.locusbackup",
        "locus-2026-01-03 (1).locusbackup",
        // Near misses: never Locus's own automatic files.
        "locus-auto-20260101-000000.locusbackup.bak",
        "locus-auto-20260101-000000 (1).locusbackup",
        "Locus-auto-20260101-000000.locusbackup",
        "locus-auto-2026011-000000.locusbackup",
        "locus-auto-20260101-0000000.locusbackup",
        "locus-auto-20260101-000000.locusbackupx",
        "xlocus-auto-20260101-000000.locusbackup",
        "locus-auto-20260101_000000.locusbackup",
        "locus-auto-२०२६०१०१-000000.locusbackup",
        "notes.txt",
    )

    private fun auto(day: Int) = "locus-auto-202601%02d-021500.locusbackup".format(day)

    @Test fun `keeps the newest automatic backups and deletes only older ones of its own`() {
        val autos = (1..8).map(::auto)
        val victims = retentionVictims((autos + others).shuffled(), keep = 5)
        assertEquals(listOf(auto(3), auto(2), auto(1)), victims)
        assertTrue(victims.none { it in others })
    }

    @Test fun `manual backups and other files are never chosen, however many there are`() {
        assertEquals(emptyList(), retentionVictims(others, keep = 1))
        assertEquals(listOf(auto(1)), retentionVictims(others + auto(1) + auto(2), keep = 1))
    }

    @Test fun `nothing is deleted while there are no more than the number to keep`() {
        assertEquals(emptyList(), retentionVictims((1..5).map(::auto), keep = 5))
        assertEquals(emptyList(), retentionVictims((1..3).map(::auto), keep = 10))
    }

    @Test fun `keep is at least one, so the backup just made is never deleted`() {
        assertEquals(listOf(auto(1)), retentionVictims(listOf(auto(1), auto(2)), keep = 0))
    }

    @Test fun `names sort in the order they were made`() {
        val a = autoBackupName(1_767_225_600_000) // 2026-01-01T00:00:00Z
        val b = autoBackupName(1_767_225_600_000 + 1_000)
        assertEquals("locus-auto-20260101-000000.locusbackup", a)
        assertTrue(AUTO_BACKUP_NAME.matches(a) && AUTO_BACKUP_NAME.matches(b))
        assertEquals(listOf(a), retentionVictims(listOf(a, b), keep = 1))
    }

    @Test fun `the backup just written is never chosen and counts among the kept`() {
        val future = "locus-auto-20990101-000000.locusbackup"
        val now = auto(5)
        assertEquals(listOf(future, auto(1)), retentionVictims(listOf(auto(1), now, future), keep = 1, written = now))
        assertEquals(listOf(auto(1)), retentionVictims(listOf(auto(1), now, future), keep = 2, written = now))
        assertEquals(emptyList(), retentionVictims(listOf(now), keep = 1, written = now))
    }
}

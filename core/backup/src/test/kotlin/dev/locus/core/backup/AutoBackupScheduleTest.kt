package dev.locus.core.backup

import dev.locus.core.data.backup.AutoBackupWorker
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoBackupScheduleTest {
    @Test fun `automatic backups run only while charging, idle and with room to write`() {
        val c = AutoBackupSchedule.constraints()
        assertTrue(c.requiresCharging())
        assertTrue(c.requiresDeviceIdle())
        assertTrue(c.requiresStorageNotLow())
    }

    @Test fun `the periodic request runs the worker every day or every week`() {
        for ((days, millis) in listOf(1 to TimeUnit.DAYS.toMillis(1), 7 to TimeUnit.DAYS.toMillis(7))) {
            @Suppress("RestrictedApi")
            val work = AutoBackupSchedule.request(days).workSpec
            assertEquals(millis, work.intervalDuration)
            assertTrue(work.isPeriodic)
            assertTrue(work.constraints.requiresCharging())
            assertTrue(work.constraints.requiresDeviceIdle())
            assertTrue(work.constraints.requiresStorageNotLow())
            assertEquals(AutoBackupWorker::class.java.name, work.workerClassName)
        }
        assertEquals("auto-backup", AutoBackupSchedule.WORK_NAME)
    }

    @Test fun `back up now runs the same worker once, without waiting to charge or for idle`() {
        @Suppress("RestrictedApi")
        val work = AutoBackupSchedule.nowRequest().workSpec
        assertFalse(work.isPeriodic)
        assertFalse(work.constraints.requiresCharging())
        assertFalse(work.constraints.requiresDeviceIdle())
        assertEquals(AutoBackupWorker::class.java.name, work.workerClassName)
        assertTrue(AutoBackupSchedule.NOW_NAME != AutoBackupSchedule.WORK_NAME)
    }

    /**
     * What WorkManager saved on phones with automatic backups on: under another name their scheduled backup would stop
     * after an update. Never change these to make the test pass.
     */
    @Test fun `the names WorkManager saves stay as they are`() {
        assertEquals("dev.locus.core.data.backup.AutoBackupWorker", AutoBackupWorker::class.java.name)
        assertEquals("auto-backup", AutoBackupSchedule.WORK_NAME)
        assertEquals("auto-backup-now", AutoBackupSchedule.NOW_NAME)
    }
}

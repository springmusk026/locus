package dev.locus.core.data.backup

import android.app.Application
import dev.locus.core.testing.Steps
import dev.locus.core.testing.Stop
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.everyStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A restore by the app's own [BackupManager], stopped at every change it makes on the disk, then the app started again
 * (#874; docs/TESTING.md, "Stopped at every step"): the phone has all of its old data or all of the backup's, never a
 * mix, in the database, settings, vault, agent-home, workspace and schedules together.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class RestoreStoppedAtEveryStepTest {
    @get:Rule val quick = QuickPasswords()

    @get:Rule val tmp = TemporaryFolder()

    private val idleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idle by lazy { TestGraph(idleScope) }

    @After
    fun close() = idleScope.cancel()

    private fun <T> on(disk: PhoneDisk, steps: Steps = Steps(), started: Boolean = true, block: suspend (BackupPhone) -> T): T = runBlocking {
        val phone = BackupPhone(disk, idle, steps)
        try {
            if (started) phone.start()
            block(phone)
        } finally {
            phone.close()
            disk.delete()
        }
    }

    /** Ada's backup, made on another phone. */
    private val backup: File by lazy {
        tmp.newFile().also { file ->
            on(runBlocking { UsedPhone("Ada").disk(idle, "another phone") }) { phone ->
                phone.backUp()
                phone.picked.copyTo(file, overwrite = true)
            }
        }
    }

    private val bobs by lazy { runBlocking { UsedPhone("Bob").disk(idle) } }
    private val old by lazy { on(bobs.copy()) { it.contents() } }

    /** Bob's phone with the restore confirmed and Locus closed. */
    private val confirmed by lazy {
        on(bobs.copy()) {
            it.check(backup)
            it.confirm(withPermissions = true)
            it.end()
        }
    }
    private val new by lazy { on(confirmed.copy()) { it.contents() } }

    /** Which data [phone] has: true for the backup's, false for its own. Anything else is a mix, and fails. */
    private suspend fun BackupPhone.hasNew(what: String): Boolean {
        val now = contents()
        val isNew = now == new
        assertTrue(isNew || now == old, "$what: a mix. Old: ${now.sameAs(old)}, new: ${now.sameAs(new)}, scheduled: ${now.scheduled}")
        assertEquals(emptyList(), sealAlerts, "$what: held back as changed outside Locus")
        return isNew
    }

    /** Two more starts on [disk]: whole data, the same both times, nothing left aside. Returns whether it is the backup's. */
    private fun startedAgain(disk: PhoneDisk, check: suspend (BackupPhone, Boolean) -> Unit = { _, _ -> }): Boolean {
        var isNew = false
        val last = on(disk) { phone ->
            isNew = phone.hasNew("the next start")
            check(phone, isNew)
            assertEquals(emptyList(), phone.leftovers().filterNot { it.endsWith(FAILURE_NOTE) })
            phone.end()
        }
        on(last) { assertEquals(isNew, it.hasNew("the start after"), "the start after that changes nothing") }
        return isNew
    }

    @Test
    fun `checked and confirmed, then stopped`() {
        assertTrue(old.sameAs(new).isEmpty(), "every kind of data differs, or a mix wouldn't show: ${old.sameAs(new)}")
        val expected = setOf("backup unpacked", "vault staged", "policy sealed", "instructions sealed", "schedules cancelled", "CONFIRMED written", "CONFIRMED.tmp moved to CONFIRMED")
        everyStep(expected, listOf(Stop.KILLED, Stop.CANCELLED, Stop.CANCELLED_AFTER, Stop.FAILED)) { steps ->
            var confirmed = false
            var alive = false
            val left = on(bobs.copy(), steps) { phone ->
                steps.arm()
                val result = phone.asked {
                    check(backup)
                    confirm(withPermissions = true)
                    confirmed = true
                }
                alive = steps.alive
                if (alive) {
                    val now = phone.contents()
                    assertEquals(old.copy(scheduled = now.scheduled), now, "nothing changes before the restart")
                    if (!confirmed) assertEquals(old.scheduled, now.scheduled, "a restore that didn't happen gives the tasks back: ${phone.rescheduleProblem()}, ${result.exceptionOrNull()?.stackTraceToString()?.take(1500)}")
                    val error = (result.exceptionOrNull() as? BackupException)?.error
                    if (steps.stopped == "backup unpacked" && steps.how == Stop.FAILED) assertEquals(BackupError.NoSpace, error, "a full disk isn't a damaged backup")
                }
                phone.end()
            }
            val isNew = startedAgain(left) { phone, _ -> assertNull(phone.manager.restoreFailure(), "nothing was swapped, so nothing failed") }
            // Killed as it was confirmed, either is right. Told it failed, or told nothing after leaving, it didn't happen.
            if (alive) assertEquals(confirmed, isNew, "the restore happens exactly when it was confirmed")
        }
    }

    @Test
    fun `swapped in at the next start, then stopped`() {
        assertTrue(old.sameAs(new).isEmpty())
        val expected = setOf(
            "CONFIRMED moved to STARTED", "JOURNAL written", "locus.db moved to locus.db.restore-old", "locus.db moved to locus.db", "settings.json moved to settings.json",
            "vault.enc moved to secrets.enc", "agent-home moved to agent-home", "workspace moved to workspace", "COMMITTED written", "DATABASE_UNCONFIRMED deleted",
            "locus.db.restore-old deleted", "restore deleted", "task scheduled",
        )
        everyStep(expected, listOf(Stop.KILLED, Stop.FAILED)) { steps ->
            var told = false
            val left = on(confirmed.copy(), steps, started = false) { phone ->
                steps.arm()
                val started = runCatching { phone.start() }
                if (steps.alive) {
                    started.getOrThrow()
                    val now = phone.contents()
                    val whole = listOf(old, new).any { it.copy(scheduled = now.scheduled) == now }
                    assertTrue(whole, "this start: a mix. Old: ${now.sameAs(old)}, new: ${now.sameAs(new)}")
                    told = phone.manager.restoreFailure() != null
                }
                phone.end()
            }
            startedAgain(left) { phone, isNew ->
                val failure = phone.manager.restoreFailure()
                if (isNew) assertNull(failure) else assertTrue(assertNotNull(failure, "the user is told it didn't happen").rolledBack)
                if (told) assertEquals(false, isNew, "told it failed, and then it happened")
            }
        }
    }

    private companion object {
        /** The record of a restore that was rolled back, until the user has seen it. */
        const val FAILURE_NOTE = "restore-failed"
    }
}

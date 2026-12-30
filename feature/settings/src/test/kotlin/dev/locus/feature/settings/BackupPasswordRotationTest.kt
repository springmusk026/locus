package dev.locus.feature.settings

import androidx.compose.runtime.remember
import dev.locus.core.screenshot.PrivateComposable
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.recreateAfter
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The backup password sheets keep their fields when the phone turns (a recreated activity: the view model
 * holding [BackupPasswordFields] outlives it), and never put the password in the saved-state Bundle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupPasswordRotationTest {
    private val secret = "violet harbor lamp"

    @Test
    fun `both password fields survive a rotation`() {
        // Made outside the composition, as the view model is: a rotation doesn't make a new one.
        val fields = BackupPasswordFields()
        val (before, after) = recreateAfter(listOf(Step.Type(secret, 0), Step.Type(secret, 1))) {
            NewPasswordSheet(includesVault = false, fields = fields, onDismiss = {}, onDone = {})
        }
        // A masked field reads as one dot per character: both fields hold the password before the rotation…
        val dots = "•".repeat(secret.length)
        assertEquals(2, before.texts.count { it == dots }, before.texts.toString())
        assertTrue(before.shows("Strength: strong"))
        // …and after it, so neither came back empty.
        assertEquals(2, after.texts.count { it == dots }, after.texts.toString())
        assertTrue(after.shows("Strength: strong"), after.texts.toString())
        assertFalse(after.shows("The passwords don't match."))
    }

    /*
     * Process death, as Android does it: the view model is gone, the activity comes back from the saved-state
     * Bundle. A new holder per composition plays the new view model; a field saved in the Bundle would come back
     * filled (as every field did before, see the rotation test's history), one that isn't comes back empty.
     */

    @Test
    fun `the new password never goes into saved state`() {
        val (before, after) = recreateAfter(listOf(Step.Type(secret, 0), Step.Type(secret, 1))) {
            NewPasswordSheet(includesVault = true, fields = remember { BackupPasswordFields() }, onDismiss = {}, onDone = {})
        }
        val dots = "•".repeat(secret.length)
        assertEquals(2, before.texts.count { it == dots }, before.texts.toString())
        assertEquals(0, after.texts.count { it == dots }, after.texts.toString())
        // The sheet itself is still the password sheet, just empty.
        assertTrue(after.shows("Backup password"), after.texts.toString())
    }

    @Test
    fun `the restore password never goes into saved state`() {
        val step = RestoreStep.Password(android.net.Uri.parse("content://downloads/backup.locusbackup"))
        val (before, after) = recreateAfter(listOf(Step.Type(secret, 0))) {
            PrivateComposable("dev.locus.feature.settings.BackupSettingsKt", "RestoreSheet", step, false, remember { BackupPasswordFields() }, { _: String -> }, {}, {}, {}, { _: Boolean -> })
        }
        val dots = "•".repeat(secret.length)
        assertEquals(1, before.texts.count { it == dots }, before.texts.toString())
        assertEquals(0, after.texts.count { it == dots }, after.texts.toString())
    }

    @Test
    fun `clearing empties every field`() {
        // In a snapshot of its own: a write to the global snapshot outside any composition would leave Compose's
        // global apply scheduler (shared by every Robolectric test in this JVM) waiting, and later screens stuck.
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
            val fields = BackupPasswordFields().apply {
                password = secret
                again = secret
                restore = secret
            }
            fields.clear()
            assertTrue(fields.isEmpty)
        }
    }
}

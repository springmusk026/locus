package dev.locus.feature.settings

import dev.locus.core.data.backup.BackupManifest
import dev.locus.core.data.backup.BackupSection
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupSettingsTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources

    @Test
    fun `sizes read naturally`() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("1023 B", formatBytes(1023))
        assertEquals("1.5 KB", formatBytes(1536))
        assertEquals("1 MB", formatBytes(1024 * 1024))
        assertEquals("700 MB", formatBytes(700L * 1024 * 1024))
        assertEquals("2.3 GB", formatBytes(2_469_606_195))
        // The decimal separator follows the language.
        assertEquals("1,5 KB", formatBytes(1536, java.util.Locale.forLanguageTag("es")))
        assertEquals("1.5 KB", formatBytes(1536, java.util.Locale.US))
    }

    @Test
    fun `backup outcomes say what happened, and running out of space links to Storage`() {
        val full = backupFailure(java.io.IOException("write failed: ENOSPC (No space left on device)"))
        assertTrue(full.failed)
        assertEquals(dev.locus.core.model.SettingsDestination.Storage, full.link)
        assertTrue(full.text.asString(res).startsWith("Backup failed: the phone ran out of space."), full.text.asString(res))
        val other = backupFailure(java.io.IOException("EIO"))
        assertNull(other.link)
        assertEquals(
            "Backup failed: Locus couldn't write the file. Try again, or save it in another folder. Any earlier backup in that file was kept.",
            other.text.asString(res),
        )
        // No room for the temporary copy the backup is written to first: its own message, and the same way to see what uses space.
        val noRoomForCopy = backupFailure(java.io.IOException("copy", dev.locus.core.data.backup.BackupTempSpaceException(java.io.IOException("ENOSPC (No space left on device)"))))
        assertEquals(dev.locus.core.model.SettingsDestination.Storage, noRoomForCopy.link)
        assertTrue(noRoomForCopy.text.asString(res).startsWith("Backup failed: not enough free space for the temporary copy."), noRoomForCopy.text.asString(res))
        // The earlier backup couldn't be put back: its own message.
        val notRestored = backupFailure(java.io.IOException("x", dev.locus.core.data.backup.BackupNotRestoredException(java.io.IOException("ENOSPC (No space left on device)"), null)))
        assertTrue(notRestored.text.asString(res).contains("couldn't be put back"), notRestored.text.asString(res))
        assertEquals("1 entry", sectionSummary(res, "vault", 1, 0))
        assertEquals("1 file · 1 KB", sectionSummary(res, "workspace", 1, 1024))
    }

    @Test
    fun `the workspace toggle says chat attachments are in the workspace, in every language`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val attachments = mapOf("en" to "chat attachments", "es" to "adjuntos de los chats", "pt" to "anexos das conversas", "zh-Hans" to "对话附件", "ar" to "مرفقات المحادثات")
        for ((tag, words) in attachments) {
            val config = android.content.res.Configuration(context.resources.configuration).apply { setLocale(java.util.Locale.forLanguageTag(tag)) }
            val r = context.createConfigurationContext(config).resources
            val texts = listOf(
                r.getString(R.string.settings_backup_workspace_subtitle),
                r.getString(R.string.settings_backup_workspace_estimating),
                r.getString(R.string.settings_backup_workspace_size, "12 MB"),
            )
            for (text in texts) assertTrue(words in text, "$tag: $text")
        }
    }

    @Test
    fun `the backup password needs eight characters, typed twice`() {
        assertEquals(PasswordProblem.TooShort, backupPasswordProblem("short", "short"))
        assertEquals(PasswordProblem.Mismatch, backupPasswordProblem("long enough", "long enougH"))
        assertNull(backupPasswordProblem("long enough", "long enough"))
    }

    @Test
    fun `a backup password anyone would try first is refused, and the meter says how strong one is`() {
        // Long enough, but trivially guessed: refused with its own reason.
        listOf("aaaaaaaa", "abababab", "12345678", "87654321", "abcdefgh", "password1", "Password2024", "qwertyuiop").forEach { weak ->
            assertEquals(PasswordStrength.Weak, passwordStrength(weak), weak)
            assertEquals(PasswordProblem.TooWeak, backupPasswordProblem(weak, weak), weak)
        }
        assertEquals(PasswordProblem.TooShort, backupPasswordProblem("Xq7!", "Xq7!"))
        assertEquals(PasswordStrength.Fair, passwordStrength("violet harbor"))
        assertEquals(PasswordStrength.Strong, passwordStrength("violet harbor lamp"))
        assertEquals(PasswordStrength.Strong, passwordStrength("Tq7!kd92Lmx#"))
        assertNull(backupPasswordProblem("violet harbor", "violet harbor"))
        assertEquals(PasswordProblem.Mismatch, backupPasswordProblem("violet harbor", "violet harbour"))
    }

    @Test
    fun `the restore warning says what is replaced and what is kept`() {
        fun manifest(vararg names: String) = BackupManifest(appVersion = "0.1.0", appVersionCode = 1, schemaVersion = 8, createdAt = 0, sections = names.map { BackupSection(it, 1, 1) })
        val plain = restoreWarning(res, manifest("database", "settings", "agent-home"))
        assertTrue("workspace files stay" in plain && "Keys saved on this phone are kept" in plain, plain)
        val full = restoreWarning(res, manifest("database", "settings", "agent-home", "workspace", "vault"))
        assertTrue("workspace is replaced" in full && "keys are replaced" in full, full)
        assertEquals("3 entries", sectionSummary(res, "vault", 3, 120))
        assertEquals("2 files · 1 KB", sectionSummary(res, "workspace", 2, 1024))
    }

    @Test
    fun `a restore that doesn't fit says how much it needs and how much to free`() {
        val need = SpaceNeeded(neededBytes = 2L * 1024 * 1024 * 1024, freeBytes = 512L * 1024 * 1024)
        assertEquals(1536L * 1024 * 1024, need.shortBytes)
        val text = noSpaceText(res, need)
        assertTrue("needs about 2 GB" in text && "512 MB is free" in text && "at least 1.5 GB" in text, text)
        assertEquals(0, SpaceNeeded(10, 20).shortBytes)
    }
}

package dev.locus.feature.settings

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals

/**
 * The privacy map's backup line and Settings → Models' note (#850) say how many projects and chats narrow the backup
 * models, and claim no more than the settings show.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupScopesTextTest {
    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(locale) }).resources
    }

    private val english = resources(Locale.US)

    @Test
    fun `the privacy map's lines`() {
        assertEquals(
            listOf("Backup, not in 2 projects and 1 chat", "Backup in 1 project only for chats on OpenRouter"),
            backupScopeLines(english, BackupScopes(offProjects = 2, offChats = 1, sameProjects = 1), "OpenRouter"),
        )
        assertEquals(listOf("Backup in 3 chats only for chats on OpenRouter"), backupScopeLines(english, BackupScopes(sameChats = 3), "OpenRouter"))
        assertEquals(emptyList(), backupScopeLines(english, BackupScopes(), "OpenRouter"))
        assertEquals(
            listOf("Respaldo, salvo en 1 proyecto"),
            backupScopeLines(resources(Locale.forLanguageTag("es")), BackupScopes(offProjects = 1), "OpenRouter"),
        )
    }

    @Test
    fun `settings models says projects and chats can narrow the list, and how many do`() {
        assertEquals("Projects and chats can turn these off or limit them.", backupScopeNote(english, BackupScopes()))
        assertEquals(
            "Projects and chats can turn these off or limit them. Limited now in 3 projects and 1 chat.",
            backupScopeNote(english, BackupScopes(offProjects = 2, sameProjects = 1, sameChats = 1)),
        )
    }
}

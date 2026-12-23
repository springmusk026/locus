package dev.locus.feature.chat

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.LikelyCause
import dev.locus.core.agent.RunFailure
import dev.locus.core.llm.LlmFailure
import dev.locus.core.model.BackupLimit
import dev.locus.core.model.BackupUse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The backup setting in the failure banner and the project's delete confirmation (#850 review): the banner doesn't
 * repeat what its advice says, its button shows only where it can act, and a delete says what happens to backups.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupWordsTest {
    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(locale) }).resources
    }

    private val english = resources(Locale.US)
    private val project = BackupLimit(BackupUse.NONE, byChat = false)
    private val message = "Anthropic: your credit balance is too low to use the API (HTTP 402)."

    private fun failure(cause: LikelyCause, limit: BackupLimit = project) = RunFailure(
        provider = "Anthropic", model = "claude", httpStatus = 402, errorCode = null, requestId = null, responseId = null,
        at = 0, rawBody = null, kind = LlmFailure.QUOTA, cause = cause, backupLimit = limit,
    )

    @Test
    fun `with advice that already says what to try, the banner keeps only the reason and where to change it`() {
        val f = failure(LikelyCause.USAGE_LIMIT)
        assertNotNull(failureAdviceInWords(english, f))
        val error = message + BackupLimit.SEPARATOR + project.english
        val shown = bannerErrorInWords(english, error, f, null, adviceShown = true)
        assertEquals("$message\n\nBackup models are off for this project. You can change it in the project's settings.", shown)
        assertFalse("Try again" in shown, shown)
        val chat = BackupLimit(BackupUse.SAME_PROVIDER, byChat = true)
        assertEquals(
            "$message\n\nThis chat only allows backup models from the same provider. You can change it in this chat's options.",
            bannerErrorInWords(english, message + BackupLimit.SEPARATOR + chat.english, failure(LikelyCause.USAGE_LIMIT, chat), null, adviceShown = true),
        )
        // In Spanish too: the short form, never the full one.
        val spanish = resources(Locale.forLanguageTag("es"))
        val es = bannerErrorInWords(spanish, error, f, null, adviceShown = true)
        assertTrue(es.endsWith("Puedes cambiarlo en los ajustes del proyecto."), es)
    }

    @Test
    fun `without advice the banner keeps the whole sentence, as core's English does`() {
        val f = failure(LikelyCause.TRANSIENT)
        val error = message + BackupLimit.SEPARATOR + project.english
        assertEquals(error, bannerErrorInWords(english, error, f, null, adviceShown = false))
        assertEquals(error, runErrorInWords(english, error, f))
    }

    @Test
    fun `the banner's button opens only what exists`() {
        val chat = BackupLimit(BackupUse.NONE, byChat = true)
        val choice = ChatBackupChoice(BackupUse.NONE, project = BackupUse.SAME_PROVIDER, noBackups = false)
        val sheet = {}
        val editor = {}
        // Nothing to open: no project, no choice (an on-device chat).
        val bare = ChatBackups(choice = null, set = {}, onEditProject = null)
        assertNull(bare.openerFor(project, sheet))
        assertNull(bare.openerFor(chat, sheet))
        // A project limit opens the project's editor; a chat limit the sheet, once it has a choice to show.
        val full = ChatBackups(choice, set = {}, onEditProject = editor)
        assertEquals(editor, full.openerFor(project, sheet))
        assertEquals(sheet, full.openerFor(chat, sheet))
        assertNull(ChatBackups(choice = null, set = {}, onEditProject = editor).openerFor(chat, sheet))
        assertNull(ChatBackups(choice, set = {}, onEditProject = null).openerFor(project, sheet))
    }

    @Test
    fun `the delete confirmation says what happens to backups only when the project limits them`() {
        val body = english.getString(R.string.chat_projecteditor_delete_body, "projects/garden")
        assertEquals(body, projectDeleteMessage(english, "projects/garden", BackupUse.LIST))
        assertEquals(
            "$body Its chats keep its backup models setting. Its scheduled tasks will use your usual backup models.",
            projectDeleteMessage(english, "projects/garden", BackupUse.SAME_PROVIDER),
        )
    }
}

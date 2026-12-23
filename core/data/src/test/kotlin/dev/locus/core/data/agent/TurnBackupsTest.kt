package dev.locus.core.data.agent

import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmFailure
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupLimit
import dev.locus.core.model.BackupUse
import dev.locus.core.model.Conversation
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * One turn's backups (#850): a choice narrowed while the turn runs applies to the switches still to come and is what a
 * failure names, a widened one waits for the next turn, and a comparison has none under any choice.
 */
class TurnBackupsTest {
    private val anthropic = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-x")
    private val openAi = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-x")
    private val chat = Conversation("c", "Chat", "a", "", 0, 0, projectId = "p")
    private val start = AppSettings(providers = listOf(anthropic, openAi), fallbackModels = listOf(ModelRef("o", "gpt-x"), ModelRef("a", "claude-y")))
    private val quota = LlmException("Out of credit.", kind = LlmFailure.QUOTA)

    @Test
    fun `a choice narrowed mid-turn refuses the switch and is what the failure names`() = runTest {
        var now = start
        val backups = TurnBackups.of(start, anthropic, chat, compare = null) { BackupsNow(now, chat.projectId) }
        assertEquals(listOf("o", "a"), backups.chain.map { it.first.id })
        assertTrue(backups.allowsNow(openAi))
        assertNull(backups.limitFor(quota))

        now = start.copy(projectBackupUse = mapOf("p" to BackupUse.SAME_PROVIDER))
        assertFalse(backups.allowsNow(openAi))
        assertTrue(backups.allowsNow(anthropic))
        assertEquals(BackupLimit(BackupUse.SAME_PROVIDER, byChat = false), backups.limitFor(quota))

        now = start.copy(projectBackupUse = mapOf("p" to BackupUse.SAME_PROVIDER), chatBackupUse = mapOf("c" to BackupUse.NONE))
        assertFalse(backups.allowsNow(anthropic))
        assertEquals(BackupLimit(BackupUse.NONE, byChat = true), backups.limitFor(quota))
        // An error no backup is tried for names nothing.
        assertNull(backups.limitFor(LlmException("Bad request.")))
    }

    @Test
    fun `a choice widened mid-turn waits for the next turn, and the start's still names the failure`() = runTest {
        val strict = start.copy(projectBackupUse = mapOf("p" to BackupUse.NONE))
        val backups = TurnBackups.of(strict, anthropic, chat, compare = null) { BackupsNow(start, chat.projectId) }
        assertEquals(emptyList(), backups.chain)
        assertEquals(BackupLimit(BackupUse.NONE, byChat = false), backups.limitFor(quota))
    }

    @Test
    fun `a comparison has no backups and nothing to explain, under any choice`() = runTest {
        val compare = ModelRef("o", "gpt-x")
        for (use in BackupUse.entries) {
            val s = start.copy(projectBackupUse = mapOf("p" to use))
            val backups = TurnBackups.of(s, anthropic, chat, compare) { BackupsNow(s, chat.projectId) }
            assertEquals(emptyList(), backups.chain)
            assertNull(backups.limitFor(quota))
        }
    }
}

package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Which backups a chat may use (#850): the stricter of its project's and its own choice, who set it, and the chain
 * [FallbackChain.resolve] gives under each.
 */
class BackupRulesTest {
    private val anthropic = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-x")
    private val openAi = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-x")
    private val phone = ProviderConfig("d", "Phone", ApiFormat.ON_DEVICE, "", "gemma", requiresKey = false)
    private val list = listOf(ModelRef("o", "gpt-x"), ModelRef("a", "claude-y"), ModelRef("o", "gpt-mini"))

    private fun settings(project: BackupUse, chat: BackupUse) = AppSettings(
        providers = listOf(anthropic, openAi, phone),
        fallbackModels = list,
        projectBackupUse = BackupRules.with(emptyMap(), "p", project),
        chatBackupUse = BackupRules.with(emptyMap(), "c", chat),
    )

    @Test
    fun `the stricter of the project's and the chat's applies, in all nine combinations`() {
        for (project in BackupUse.entries) {
            for (chat in BackupUse.entries) {
                val expected = BackupUse.entries[maxOf(project.ordinal, chat.ordinal)]
                assertEquals(expected, BackupRules.effective(settings(project, chat), "p", "c"), "project $project, chat $chat")
                val limit = BackupRules.limit(settings(project, chat), "p", "c")
                if (expected == BackupUse.LIST) {
                    assertNull(limit)
                } else {
                    // The chat's own choice is named only when it's what narrowed the list.
                    assertEquals(BackupLimit(expected, byChat = chat.ordinal > project.ordinal), limit, "project $project, chat $chat")
                }
            }
        }
    }

    @Test
    fun `outside a project only the chat's choice counts, and a chat with none follows its project`() {
        val s = settings(BackupUse.NONE, BackupUse.SAME_PROVIDER)
        assertEquals(BackupUse.SAME_PROVIDER, BackupRules.effective(s, null, "c"))
        assertEquals(BackupUse.NONE, BackupRules.effective(s, "p", "another-chat"))
        assertEquals(BackupUse.LIST, BackupRules.effective(s, "another-project", "another-chat"))
    }

    @Test
    fun `only choices other than the list are stored`() {
        val map = BackupRules.with(mapOf("x" to BackupUse.NONE), "y", BackupUse.SAME_PROVIDER)
        assertEquals(mapOf("x" to BackupUse.NONE, "y" to BackupUse.SAME_PROVIDER), map)
        assertEquals(mapOf("y" to BackupUse.SAME_PROVIDER), BackupRules.with(map, "x", BackupUse.LIST))
    }

    @Test
    fun `the chain under each choice`() {
        fun chain(use: BackupUse) = FallbackChain.resolve(settings(use, BackupUse.LIST), anthropic, "claude-x", use).map { (p, m) -> p.id to m }
        assertEquals(listOf("o" to "gpt-x", "a" to "claude-y", "o" to "gpt-mini"), chain(BackupUse.LIST))
        assertEquals(listOf("a" to "claude-y"), chain(BackupUse.SAME_PROVIDER))
        assertEquals(emptyList(), chain(BackupUse.NONE))
        // On OpenAI, "same provider" keeps OpenAI's models, never the chat's own.
        assertEquals(listOf("o" to "gpt-mini"), FallbackChain.resolve(settings(BackupUse.LIST, BackupUse.LIST), openAi, "gpt-x", BackupUse.SAME_PROVIDER).map { (p, m) -> p.id to m })
    }

    @Test
    fun `what was left out is named only when something was`() {
        // Same provider only, and the list has another company's models: they were left out.
        assertEquals(BackupLimit(BackupUse.SAME_PROVIDER, byChat = false), BackupRules.leftOut(settings(BackupUse.SAME_PROVIDER, BackupUse.LIST), anthropic, "claude-x", "p", "c"))
        assertEquals(BackupLimit(BackupUse.NONE, byChat = true), BackupRules.leftOut(settings(BackupUse.SAME_PROVIDER, BackupUse.NONE), anthropic, "claude-x", "p", "c"))
        // A list of nothing but the chat's provider's models under "same provider": nothing left out.
        val sameOnly = settings(BackupUse.SAME_PROVIDER, BackupUse.LIST).copy(fallbackModels = listOf(ModelRef("a", "claude-y")))
        assertNull(BackupRules.leftOut(sameOnly, anthropic, "claude-x", "p", "c"))
        // No backups set up: nothing to say, whatever the choice.
        assertNull(BackupRules.leftOut(settings(BackupUse.NONE, BackupUse.NONE).copy(fallbackModels = emptyList()), anthropic, "claude-x", "p", "c"))
        assertNull(BackupRules.leftOut(settings(BackupUse.LIST, BackupUse.LIST), anthropic, "claude-x", "p", "c"))
    }

    @Test
    fun `an on-device chat has no backups under any choice and nothing to explain`() {
        for (use in BackupUse.entries) {
            val s = settings(use, use)
            assertEquals(emptyList(), FallbackChain.resolve(s, phone, "gemma", use))
            assertNull(BackupRules.leftOut(s, phone, "gemma", "p", "c"))
        }
    }

    @Test
    fun `old settings load without the fields, the choices round-trip, and an unknown value reads as none`() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val old = """{"providers":[],"fallbackModels":[{"providerId":"o","model":"gpt-x"}],"shellSnapshotProjects":["p"]}"""
        val loaded = json.decodeFromString(AppSettings.serializer(), old)
        assertEquals(emptyMap(), loaded.projectBackupUse)
        assertEquals(emptyMap(), loaded.chatBackupUse)
        val s = settings(BackupUse.SAME_PROVIDER, BackupUse.NONE)
        assertEquals(s, json.decodeFromString(AppSettings.serializer(), json.encodeToString(AppSettings.serializer(), s)))
        val newer = """{"projectBackupUse":{"p":"ONLY_EU"},"chatBackupUse":{"c":"SAME_PROVIDER"}}"""
        val read = json.decodeFromString(AppSettings.serializer(), newer)
        assertEquals(mapOf("p" to BackupUse.NONE), read.projectBackupUse)
        assertEquals(mapOf("c" to BackupUse.SAME_PROVIDER), read.chatBackupUse)
    }

    @Test
    fun `the english the run, receipts and notices say`() {
        assertEquals(
            "Backup models are off for this project. Try again, pick another model, or change it in the project's settings.",
            BackupLimit(BackupUse.NONE, byChat = false).english,
        )
        assertEquals(
            "This chat only allows backup models from the same provider. Try again, pick another model, or change it in this chat's options.",
            BackupLimit(BackupUse.SAME_PROVIDER, byChat = true).english,
        )
    }
}

package dev.locus.feature.settings

import androidx.compose.runtime.saveable.SaverScope
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** Settings → Models keeps its open sheet across a rotation (#554), and never a key in saved state. */
class ModelsSheetStateTest {
    private val scope = SaverScope { true }

    private fun roundTrip(e: Editing?): Editing? = with(EditingSaver) { scope.save(e) }?.let { EditingSaver.restore(it) }

    @Test
    fun `every sheet comes back as it was`() {
        val config = ProviderConfig("p1", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "gpt-5", contextWindow = 400_000)
        listOf(
            Editing.PickPreset,
            Editing.AddFallback,
            Editing.Draft("d1"),
            Editing.Provider(config, isNew = true, hasKey = false, isDefault = true, hasBackupKeys = false),
            Editing.Provider(config, isNew = false, hasKey = true, isDefault = false, hasBackupKeys = true),
        ).forEach { assertEquals(it, roundTrip(it)) }
        assertNull(roundTrip(null))
    }

    @Test
    fun `what's saved holds the config only, never a key`() {
        val saved = with(EditingSaver) { scope.save(Editing.Provider(ProviderConfig("p1", "OpenAI", ApiFormat.OPENAI_CHAT, "https://x.test/v1", "m"), true, true, true)) }
        assertFalse(saved.toString().contains("sk-"), saved.toString())
        assertEquals("provider", (saved as List<*>).first())
    }

    @Test
    fun `the network section's edits count as unsaved, and opening it doesn't`() {
        val saved = dev.locus.core.model.ProviderNetwork(headerNames = listOf("X-Team"), certificateIds = listOf("corp"))
        val draft = NetworkDraft(saved)
        assertFalse(draft.dirty)
        draft.headers.add(HeaderDraft("X-Region", "eu"))
        kotlin.test.assertTrue(draft.dirty)
        draft.headers.removeAt(1)
        assertFalse(draft.dirty)
        draft.proxyHost = "proxy.test"
        kotlin.test.assertTrue(draft.dirty)
    }
}

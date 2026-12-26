package dev.locus.core.ui

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.prompt.PromptStore
import dev.locus.core.agent.prompt.PromptTemplate
import dev.locus.core.model.SavedPrompt
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Starter prompts (docs/design/saved-prompts.md, "Starter prompts"): in every language Locus ships, each one can be
 * saved as it is, and a translation asks for the same blanks and uses the same text as the English one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StarterPromptsTest {
    private val languages = listOf("en", "es", "pt", "zh-Hans", "ar")

    private fun resources(tag: String) = ApplicationProvider.getApplicationContext<Context>().let { c ->
        c.createConfigurationContext(Configuration(c.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }).resources
    }

    private fun shape(p: SavedPrompt) = PromptTemplate.parse(p.text).let { t -> t.fields.size to t.variables }

    @Test
    fun `every role has a pack and every starter saves as it is, in every language`() {
        StarterRole.entries.forEach { assertTrue(StarterPrompts.of(it).size >= 4, "$it") }
        val english = StarterPrompts.all.map { it.toSaved(resources("en")) }
        for (tag in languages) {
            val res = resources(tag)
            val pack = StarterPrompts.all.map { it.toSaved(res) }
            pack.forEach { p ->
                PromptStore.validate(p)
                assertTrue(PromptTemplate.parse(p.text).fields.all { it.label.length <= 40 }, p.name)
            }
            assertEquals(pack.size, pack.map { it.name.lowercase() }.distinct().size, "names are distinct in $tag")
            // A translation, not the English left in place, with the same blanks.
            if (tag != "en") {
                pack.zip(english).forEach { (t, e) ->
                    assertTrue(t.name != e.name || t.text != e.text, "${e.name} untranslated in $tag")
                    assertEquals(shape(e), shape(t), "${e.name} in $tag")
                }
            }
        }
    }

    @Test
    fun `the preview shows blanks by their label and the shared text as an ellipsis`() {
        assertEquals("Explain [Topic] to me: …", starterPreview("Explain {{field:Topic}} to me:\n\n{{selection}}"))
        assertEquals("Plan [Days] days", starterPreview("Plan {{field:Days|5}} days"))
    }

    @Test
    fun `adding a pack twice keeps one copy, by name or text`() {
        val res = resources("en")
        val pack = StarterPrompts.of(StarterRole.WRITERS).map { it.toSaved(res) }
        assertTrue(pack.all { PromptStore.alreadySaved(it, pack) })
        assertTrue(pack.none { PromptStore.alreadySaved(it, emptyList()) })
    }
}

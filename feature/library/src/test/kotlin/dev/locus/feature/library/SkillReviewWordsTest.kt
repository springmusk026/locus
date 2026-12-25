package dev.locus.feature.library

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.SkillScope
import dev.locus.core.agent.home.SkillManifestDiff
import dev.locus.core.agent.home.SkillNote
import dev.locus.core.agent.home.SkillReview
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The skill review sheet says what a skill may do in the app's language; in English, word for word what
 * core/agent writes for the model (#578).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SkillReviewWordsTest {

    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val portuguese = resources(Locale.forLanguageTag("pt-BR"))
    private val chinese = resources(Locale.forLanguageTag("zh-Hans"))

    private val capabilities = SkillScope.GROUPS.keys + listOf("mcp:files", "connector:weather", "ssh:pi", "git_inspect")
    private val hosts = listOf("*", "*.example.com", "api.example.com")
    private val dependencies = listOf("apk:jq", "npm:left-pad", "pip:requests", "skill:pdf", "cargo:ripgrep")
    private val notes = listOf(
        SkillNote.Undeclared, SkillNote.LinuxUnlimited, SkillNote.Unpinned(listOf("jq", "requests")), SkillNote.AllowedTools("Bash"),
        SkillNote.NoVersion, SkillNote.HiddenRemoved(1), SkillNote.HiddenRemoved(4), SkillNote.HiddenInFile("run.py", 1), SkillNote.HiddenInFile("run.py", 2),
    )
    private val diff = SkillManifestDiff(
        addedCapabilities = listOf("linux", "mcp:files"), addedHosts = listOf("*.example.com"), addedDependencies = listOf("apk:jq"),
        removedCapabilities = listOf("web"), removedHosts = listOf("*"), removedDependencies = listOf("pip:requests"),
        becameUndeclared = true, becameDeclared = true,
    )

    @Test
    fun `every tool group has its words`() {
        SkillScope.GROUPS.keys.forEach { assertTrue(hasGroupText(it), it) }
    }

    @Test
    fun `in English the review says what core says`() {
        capabilities.forEach { assertEquals(SkillScope.describe(it), capabilityText(english, it)) }
        hosts.forEach { assertEquals(SkillScope.describeHost(it), hostText(english, it)) }
        dependencies.forEach { assertEquals(SkillReview.describeDependency(it), dependencyText(english, it)) }
        assertEquals("Alpine package jq (not pinned)", dependencyText(english, "apk:jq", unpinned = true))
        notes.forEach { assertEquals(it.english, noteText(english, it)) }
        assertEquals(diff.lines(), diff.changes().map { changeText(english, it) })
    }

    @Test
    fun `in Portuguese the banner a user approves is Portuguese`() {
        val lines = diff.changes().map { changeText(portuguese, it) }
        assertEquals("Novo: pode executar comandos do Linux. Os comandos podem acessar qualquer host; a lista de rede não consegue limitá-los", lines[1])
        assertEquals("Pode ler arquivos do seu espaço de trabalho", capabilityText(portuguese, "files.read"))
        assertEquals("O Locus removeu 4 caracteres ocultos do SKILL.md: texto que uma pessoa não vê, mas que o modelo teria lido.", noteText(portuguese, SkillNote.HiddenRemoved(4)))
    }

    @Test
    fun `nothing in the review stays English in Portuguese or Chinese`() {
        listOf(portuguese, chinese).forEach { res ->
            capabilities.forEach { assertFalse(capabilityText(res, it) == SkillScope.describe(it), it) }
            hosts.forEach { assertFalse(hostText(res, it) == SkillScope.describeHost(it), it) }
            notes.forEach { assertFalse(noteText(res, it) == it.english, it.english) }
            diff.changes().forEach { assertFalse(changeText(res, it) == it.english, it.english) }
        }
    }

    @Test
    fun `the new permissions an update asks for are worded in the app's language`() {
        assertEquals(diff.changes().take(5), diff.added())
        assertTrue(diff.copy(becameUndeclared = false, addedCapabilities = emptyList(), addedHosts = emptyList(), addedDependencies = emptyList()).added().isEmpty())
        diff.added().forEach { assertFalse(changeText(chinese, it).startsWith("New"), it.english) }
    }
}

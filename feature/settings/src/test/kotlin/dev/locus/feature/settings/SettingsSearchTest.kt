package dev.locus.feature.settings

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/** What Settings' search finds for what was typed (docs/design/settings-search.md). */
class SettingsSearchTest {
    private fun entry(title: String, words: String = "", about: String = "", path: String = "") = SettingEntry(title, path, SettingsPage.Hub, about = about, words = words)

    private val theme = entry("Theme", "dark mode, light mode, night, appearance", path = "Appearance and language")
    private val black = entry("Pure black", "dark, OLED, AMOLED", "Saves battery on some screens", "Appearance and language")
    private val proxy = entry("Default proxy", "VPN, SOCKS, HTTP proxy", "Applies to every provider", "Network")
    private val permissions = entry("Permissions", "allow, ask, safety")
    private val optimisation = entry("Battery optimisation", "doze, background", path = "Battery and heat")
    private val search = SettingsSearch(listOf(theme, black, proxy, permissions, optimisation))

    private fun titles(query: String, search: SettingsSearch = this.search) = search.find(query).map { it.title }

    @Test
    fun `a title, its start, an everyday word and the description all find it`() {
        assertEquals(listOf("Theme"), titles("theme"))
        assertEquals("Permissions", titles("perm").first())
        assertEquals(listOf("Default proxy"), titles("vpn"))
        assertEquals(listOf("Default proxy"), titles("every provider"))
        assertEquals("Battery optimisation", titles("battery").first(), "a title counts more than a description")
    }

    @Test
    fun `every word has to fit, and the entries with most of them come when none has all`() {
        assertEquals(listOf("Theme"), titles("dark mode"))
        assertEquals("Theme", titles("how do i change the dark mode").first())
    }

    @Test
    fun `small slips are forgiven, but only for a word that fits nothing as it is`() {
        for (typed in listOf("porxy", "proxi", "prxy", "prooxy")) assertEquals(listOf("Default proxy"), titles(typed), typed)
        assertEquals(listOf("Permissions"), titles("premisions"))
        assertEquals(listOf("Battery optimisation"), titles("optimization"))
        assertEquals(emptyList(), titles("vpm"), "three letters are too few to guess")
        assertEquals(listOf("Theme"), titles("them"), "a start that fits isn't a slip for something else")
    }

    @Test
    fun `case and accents don't matter`() {
        val spanish = SettingsSearch(listOf(entry("Batería y calor"), entry("Configuração da voz")))
        assertEquals(listOf("Batería y calor"), titles("BATERIA", spanish))
        assertEquals(listOf("Batería y calor"), titles("batería", spanish))
        assertEquals(listOf("Configuração da voz"), titles("configuracao", spanish))
    }

    @Test
    fun `Arabic is found with or without its article, hamza and marks`() {
        val arabic = SettingsSearch(listOf(entry("الأذونات"), entry("النسخ الاحتياطي والاستعادة"), entry("السمة")))
        assertEquals(listOf("الأذونات"), titles("اذونات", arabic))
        assertEquals(listOf("النسخ الاحتياطي والاستعادة"), titles("استعاده", arabic))
        assertEquals(listOf("السمة"), titles("سِمة", arabic))
    }

    @Test
    fun `Chinese is found inside a line, and with one wrong character`() {
        val chinese = SettingsSearch(listOf(entry("外观与语言", "深色模式，夜间"), entry("SSH 主机"), entry("备份与恢复")))
        assertEquals(listOf("外观与语言"), titles("深色", chinese))
        assertEquals(listOf("SSH 主机"), titles("ssh主机", chinese))
        assertEquals(listOf("外观与语言"), titles("深色模试", chinese))
        assertEquals(emptyList(), titles("天气", chinese))
    }

    @Test
    fun `nothing typed and nothing found are empty`() {
        assertTrue(search.find("").isEmpty())
        assertTrue(search.find(" … ").isEmpty())
        assertTrue(search.find("zzzzzz").isEmpty())
    }

    @Test
    fun `an ending on a word doesn't hide the setting`() {
        val steps = entry("Step limit of scheduled tasks", "how long a task goes on")
        assertEquals(listOf(steps), SettingsSearch(listOf(theme, steps, proxy)).find("steps"))
    }

    @Test
    fun `a slip in a whole word comes before one at the start of a longer word`() {
        val providers = entry("Providers", "models, keys")
        assertEquals(proxy, SettingsSearch(listOf(providers, proxy)).find("proxi").first())
    }
}

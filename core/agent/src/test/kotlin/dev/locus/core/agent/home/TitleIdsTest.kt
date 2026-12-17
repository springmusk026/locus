package dev.locus.core.agent.home

import dev.locus.core.agent.workflow.WorkflowDraft
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TitleIdsTest {
    private fun valid(id: String) = assertTrue(AgentHome.SKILL_NAME.matches(id), "not a valid id: \"$id\"")

    @Test
    fun `latin titles keep the slug they always had`() {
        assertEquals("weekly-report", TitleIds.from("Weekly report", "skill"))
        assertEquals("pdf-tools", TitleIds.from("  PDF -- Tools!  ", "skill"))
        // Accents fold to their letters instead of being dropped ("caf" before).
        assertEquals("cafe-creme", TitleIds.from("Café crème", "skill"))
        // Latin letters that don't decompose are spelled out, not treated as another script.
        assertEquals("strasse-ostergard", TitleIds.from("Straße Østergård", "skill"))
        assertEquals("lodz-notes", TitleIds.from("Łódź notes", "skill"))
    }

    @Test
    fun `non-latin titles get a valid id that is stable and differs per title`() {
        val titles = listOf("天气预报", "東京の店", "สรุปข่าว", "ملخص الأخبار", "Сводка", "नेपाली खाना", "🚀🔥", "📈")
        val ids = titles.map { TitleIds.from(it, "skill") }
        ids.forEach(::valid)
        // Stable: the same title gives the same id every time (an import of a newer copy finds the old one).
        assertEquals(ids, titles.map { TitleIds.from(it, "skill") })
        // Unique: no two of these collide, as they all did when every one became "note".
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it.startsWith("skill-") }, ids.toString())
    }

    @Test
    fun `mixed titles keep their latin words and add a tag for the rest`() {
        val a = TitleIds.from("Thai สรุปข่าว", "skill")
        val b = TitleIds.from("Thai ข่าวกีฬา", "skill")
        valid(a)
        valid(b)
        assertTrue(a.startsWith("thai-"), a)
        assertNotEquals(a, b)
        // Emoji beside words are decoration: the words are the id.
        assertEquals("launch-plan", TitleIds.from("🚀 Launch plan", "skill"))
    }

    @Test
    fun `blank titles fall back, long ones are cut to the limit and stay valid`() {
        assertEquals("skill", TitleIds.from("   ", "skill"))
        val long = TitleIds.from("word ".repeat(40) + "天气", "skill")
        valid(long)
        assertTrue(long.length <= 64, long)
        val short = TitleIds.from("服务器 " + "x".repeat(80), "server", maxLength = 48)
        valid(short)
        assertTrue(short.length <= 48, short)
    }

    @Test
    fun `workflow ids use the same rule`() {
        val a = WorkflowDraft.idFor("每日新闻")
        val b = WorkflowDraft.idFor("每周报告")
        valid(a)
        assertNotEquals(a, b)
        assertTrue(a.startsWith("workflow-"), a)
        assertEquals("morning-news", WorkflowDraft.idFor("Morning news"))
    }
}

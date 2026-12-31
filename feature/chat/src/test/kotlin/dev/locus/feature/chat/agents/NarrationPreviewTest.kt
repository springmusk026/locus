package dev.locus.feature.chat.agents

import kotlin.test.assertEquals
import org.junit.Test

/** The folded steps card's line: bold words lose their marks, everything else stays as the agent wrote it. */
class NarrationPreviewTest {
    @Test
    fun `bold words lose their marks`() {
        assertEquals("Hono is the fastest of the three", withoutBoldMarks("**Hono** is the **fastest** of the three"))
        assertEquals("(Hono), then Express.", withoutBoldMarks("(**Hono**), then **Express**."))
    }

    @Test
    fun `stars that are not bold stay`() = listOf(
        "pass **kwargs on", "f(*args, **kwargs) and g(**options)", "2 ** 3 ** 4", "`**bold**` in code", "a ** b", "__init__ runs first", "one **open mark",
        "Searching src/**/ui/**/*.kt", "Excluded **/build/** from the search",
    ).forEach { assertEquals(it, withoutBoldMarks(it)) }
}

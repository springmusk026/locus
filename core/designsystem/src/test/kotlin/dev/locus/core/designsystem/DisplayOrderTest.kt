package dev.locus.core.designsystem

import org.junit.Test
import java.util.Locale
import kotlin.test.assertEquals

/** Lists on screen are ordered the way the language orders words, not by code point. */
class DisplayOrderTest {

    @Test
    fun `an accented name sorts with its letter, not after z`() {
        val names = listOf("zeta.md", "Árbol.md", "beta.md", "Alpha.md")
        assertEquals(listOf("Alpha.md", "Árbol.md", "beta.md", "zeta.md"), names.sortedForDisplay(Locale.US) { it })
        assertEquals(listOf("Alpha.md", "Árbol.md", "beta.md", "zeta.md"), names.sortedForDisplay(Locale.forLanguageTag("es")) { it })
    }

    @Test
    fun `case only breaks ties`() {
        val names = listOf("b", "A", "a", "B")
        val sorted = names.sortedWith(displayOrder(Locale.US) { it })
        assertEquals(listOf("a", "a", "b", "b"), sorted.map { it.lowercase() })
    }

    @Test
    fun `it orders by the name it is given`() {
        data class Row(val id: Int, val title: String)
        val rows = listOf(Row(1, "zeta"), Row(2, "Éclair"), Row(3, "delta"))
        assertEquals(listOf(3, 2, 1), rows.sortedForDisplay(Locale.US) { it.title }.map { it.id })
    }
}

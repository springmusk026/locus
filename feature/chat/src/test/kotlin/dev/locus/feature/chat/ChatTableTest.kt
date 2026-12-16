package dev.locus.feature.chat

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTableTest {
    private fun peek(viewport: Int, cell: Int): Float {
        val w = peekingCellWidth(viewport.dp, cell.dp)
        val fits = viewport.dp / w
        return fits - kotlin.math.floor(fits)
    }

    @Test
    fun aCleanCutIsMovedIntoAColumn() {
        // 328dp holds two 160dp columns and a sliver: the third column would look absent.
        assertEquals(0.5f, peek(328, 160), 0.01f)
        // 318dp holds just under two: the second column's edge would look like the table's end.
        assertEquals(0.5f, peek(318, 160), 0.01f)
    }

    @Test
    fun aCutAlreadyInsideAColumnStays() {
        assertEquals(160f, peekingCellWidth(379.dp, 160.dp).value, 0.01f)
        assertTrue(peek(379, 160) in 0.3f..0.7f)
    }

    @Test
    fun aCellWiderThanTheViewIsNarrowed() {
        // A column wider than the reply is narrowed so one and a half show.
        assertEquals(0.5f, peek(200, 240), 0.01f)
    }
}

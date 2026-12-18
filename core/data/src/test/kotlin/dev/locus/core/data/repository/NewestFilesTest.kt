package dev.locus.core.data.repository

import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Home's recent files ([WorkspaceRepository.recent]) keep the newest few as they walk ([newest]) instead of
 * sorting every file: one modification time per file instead of one per comparison.
 */
class NewestFilesTest {
    private data class Item(val name: String, val modified: Long)

    // Times out of walk order, with ties.
    private val items = (0 until 1_000).map { Item("f$it", (it * 7_919L) % 500) }

    @Test
    fun `picks what a full sort picks, asking each file once`() {
        var sortAsks = 0
        val sorted = items.sortedByDescending { sortAsks++; it.modified }.take(3)
        var asks = 0
        val picked = newest(items.asSequence(), 3) { asks++; it.modified }

        assertEquals(sorted, picked)
        assertEquals(1_000, asks)
        // The sort Home used asks twice per comparison: over ten thousand times for a thousand files.
        assertTrue(sortAsks > 10_000, "the sort asked $sortAsks times")
    }

    @Test
    fun `ties keep walk order, and a short or empty folder is all there is`() {
        val tied = listOf(Item("a", 5), Item("b", 9), Item("c", 5), Item("d", 9), Item("e", 1))
        assertEquals(listOf("b", "d", "a"), newest(tied.asSequence(), 3) { it.modified }.map { it.name })
        assertEquals(tied.sortedByDescending { it.modified }, newest(tied.asSequence(), 10) { it.modified })
        assertEquals(emptyList(), newest(emptySequence<Item>(), 3) { it.modified })
        assertEquals(emptyList(), newest(tied.asSequence(), 0) { it.modified })
    }

    @Test
    fun `home's recent files are the newest three, hidden and dependency folders skipped`() = runTest {
        val g = TestGraph(backgroundScope)
        listOf("old.md" to 1_000L, "src/new.kt" to 5_000L, "docs/mid.md" to 3_000L, "notes.md" to 4_000L, "node_modules/x.js" to 9_000L, ".hidden" to 9_000L)
            .forEach { (path, at) -> g.workspace.resolve(path).apply { parentFile?.mkdirs(); writeText(path); setLastModified(at) } }
        assertEquals(listOf("new.kt", "notes.md", "mid.md"), g.workspaceRepository.recent(3).map { it.name })
    }
}

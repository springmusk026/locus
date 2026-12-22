package dev.locus.feature.chat

import dev.locus.core.data.remote.SyncConflict
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A chat's sync conflict banner: its own project's conflict only, while linked, and Dismiss for that project. */
@RunWith(RobolectricTestRunner::class)
class SyncConflictsTest {
    private val all = MutableStateFlow(
        mapOf(
            "garden" to SyncConflict("build-server", listOf("garden-app/src/a.txt", "garden-app/b.txt")),
            "notes" to SyncConflict("mac-mini", listOf("notes/todo.md")),
        ),
    )

    @Test
    fun `the chat's project's conflict shows, another project's doesn't`() = runTest {
        val conflicts = ChatSyncConflicts(all) {}
        assertEquals(ChatSyncConflict("garden", "build-server", listOf("garden-app/src/a.txt", "garden-app/b.txt")), conflicts.of(flowOf("garden")).first())
        assertNull(conflicts.of(flowOf("recipes")).first())
    }

    @Test
    fun `no project, or one that runs on the phone again, has none`() = runTest {
        assertNull(ChatSyncConflicts(all) {}.of(flowOf(null)).first())
    }

    @Test
    fun `dismiss calls through for the conflict's project, and the banner goes`() = runTest {
        val dismissed = mutableListOf<String>()
        val conflicts = ChatSyncConflicts(all) { id -> dismissed += id; all.value -= id }
        val shown = conflicts.of(flowOf("garden"))
        conflicts.dismiss(shown.first()!!)
        assertEquals(listOf("garden"), dismissed)
        assertNull(shown.first())
        assertEquals(setOf("notes"), all.value.keys)
    }

    @Test
    fun `the body lists three names, then how many more`() {
        assertEquals("a.txt, b.txt", syncConflictFiles(testResources, listOf("app/a.txt", "b.txt")))
        assertEquals("a, b, c and 2 more", syncConflictFiles(testResources, listOf("a", "x/b", "c", "d", "e")))
        assertEquals("a, b, c and 1 more", syncConflictFiles(testResources, listOf("a", "b", "c", "d")))
    }
}

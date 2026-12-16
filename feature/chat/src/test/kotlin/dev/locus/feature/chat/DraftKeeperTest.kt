package dev.locus.feature.chat

import dev.locus.core.data.repository.ChatDrafts
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Both chats' drafts: kept in memory per keystroke, written to disk once typing pauses or the chat closes. */
@OptIn(ExperimentalCoroutinesApi::class)
class DraftKeeperTest {
    @get:Rule val tmp = TemporaryFolder()
    private val id = "0b7c8f43-5d0e-4b8a-9f43-0c1d2e3f4a5b"

    private fun onDisk() = ChatDrafts(tmp.root).get(id)

    @Test
    fun `typing is written once it pauses, not per keystroke`() {
        val scope = TestScope()
        val drafts = ChatDrafts(tmp.root)
        val keeper = DraftKeeper(scope, drafts, id, delayMs = 500)
        "Fix the build".indices.forEach { keeper.set("Fix the build".take(it + 1)) }
        scope.runCurrent()
        // Every keystroke is in memory at once (another screen reading the draft sees it)…
        assertEquals("Fix the build", drafts.get(id))
        // …and nothing is on disk while typing goes on.
        scope.advanceTimeBy(400)
        assertNull(onDisk())
        scope.advanceTimeBy(200)
        assertEquals("Fix the build", onDisk())
    }

    @Test
    fun `leaving writes the last keystrokes at once, and a temporary chat never writes`() {
        val scope = TestScope()
        val keeper = DraftKeeper(scope, ChatDrafts(tmp.root), id, delayMs = 500)
        keeper.set("half a thought")
        keeper.flush()
        assertEquals("half a thought", onDisk())

        val other = "1a2b3c4d-5d0e-4b8a-9f43-0c1d2e3f4a5b"
        val temporary = DraftKeeper(scope, ChatDrafts(tmp.root), other, delayMs = 500).apply { onDisk = false }
        temporary.set("secret")
        scope.advanceTimeBy(1_000)
        temporary.flush()
        assertNull(ChatDrafts(tmp.root).get(other))
    }
}

package dev.locus.feature.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The undo window's own rules (docs/design/chat-selection.md, "The undo window"), over fakes: a staged chat the user
 * went back to is never deleted under them (#669), and a deleted chat that comes back is shown again (#675).
 * [BulkChatsTest] covers the same through the view model with the real runner and agents.
 */
class StagedDeletesTest {
    /** A database of [rows], the screen's [onScreen] chats and the drafts, behind a [StagedDeletes]. */
    private class Fake(scope: TestScope, vararg rows: String) {
        val listed = rows.toMutableSet()
        val onScreen = MutableStateFlow<Set<String>>(emptySet())
        val drafts = HashMap<String, String>()
        val deletes = mutableListOf<List<String>>()
        val outcomes = mutableListOf<DeleteOutcome>()
        val staged = StagedDeletes(
            scope = scope.backgroundScope,
            listed = { listed.toSet() },
            working = { emptySet() },
            delete = { ids -> deletes += ids; listed -= ids.toSet() },
            shown = { onScreen.value },
            draftOf = { drafts[it] },
        )

        init {
            scope.backgroundScope.launch { staged.outcomes.collect { outcomes += it } }
        }

        fun stage(vararg ids: String): StagedBatch = staged.stage(ids.toList(), listed.toSet())
    }

    // ---- #712: a backstop started again

    @Test
    fun `a timer already past its wait when its window starts again commits nothing, and the new Undo works`() = runTest {
        val f = Fake(this, "a")
        runCurrent()
        val batch = f.stage("a")
        // The screen offers Undo again just as the old timer has woken: its cancel comes too late to stop it.
        var restarted: StagedBatch? = null
        f.staged.beforeBackstopCommit = {
            if (restarted == null) restarted = f.staged.stillStaged(batch, restart = true)
        }
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS + 1)
        runCurrent()

        assertEquals<List<String>?>(listOf("a"), restarted)
        assertTrue(f.deletes.isEmpty(), "the old timer deleted nothing")
        assertTrue("a" in f.staged.hidden.value, "still in its new window")
        assertEquals(setOf("a"), f.staged.undo(restarted!!), "not \"Already deleted\"")
    }

    @Test
    fun `a window started again is committed by its new timer`() = runTest {
        val f = Fake(this, "a")
        runCurrent()
        val batch = f.stage("a")
        var restarted = false
        f.staged.beforeBackstopCommit = {
            if (!restarted) f.staged.stillStaged(batch, restart = true).also { restarted = true }
        }
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS + 1)
        runCurrent()
        assertTrue(f.deletes.isEmpty())

        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS)
        advanceUntilIdle()
        assertEquals(listOf(listOf("a")), f.deletes)
    }

    // ---- #669: a staged chat the user went back to

    @Test
    fun `a staged chat on screen at the commit is kept, listed again, and counted as kept in use`() = runTest {
        val f = Fake(this, "a", "b")
        runCurrent()
        assertEquals(listOf("a", "b"), f.stage("a", "b"))
        // Opened from its notification while nothing watched the screen (the list's model was gone).
        f.onScreen.value = setOf("a")

        val done = f.staged.commit(listOf("a", "b"))
        advanceUntilIdle()

        assertEquals(1, done.await(), "only the one not on screen went")
        assertEquals(listOf(listOf("b")), f.deletes)
        assertTrue("a" in f.listed)
        assertTrue("a" !in f.staged.hidden.value, "listed again")
        assertEquals(listOf(DeleteOutcome(failed = 0, keptWorking = 0, keptInUse = 1)), f.outcomes)
    }

    @Test
    fun `a staged chat with a draft typed since it was staged is kept`() = runTest {
        val f = Fake(this, "a")
        f.drafts["a"] = "half a thought"
        runCurrent()
        f.stage("a")
        f.drafts["a"] = "half a thought, and the rest of it"

        val done = f.staged.commit(listOf("a"))
        advanceUntilIdle()

        assertEquals(0, done.await())
        assertTrue(f.deletes.isEmpty(), "nothing was deleted")
        assertTrue("a" !in f.staged.hidden.value)
        assertEquals(listOf(DeleteOutcome(failed = 0, keptWorking = 0, keptInUse = 1)), f.outcomes)
    }

    @Test
    fun `a staged chat whose draft is as it was when staged is deleted`() = runTest {
        val f = Fake(this, "a", "b")
        f.drafts["a"] = "half a thought"
        f.drafts["b"] = "   "
        runCurrent()
        f.stage("a", "b")
        // A blank draft is no draft.
        f.drafts["b"] = "  \n "

        val done = f.staged.commit(listOf("a", "b"))
        advanceUntilIdle()

        assertEquals(2, done.await())
        assertEquals(listOf(listOf("a", "b")), f.deletes)
        assertTrue(f.outcomes.isEmpty(), "nothing to say")
    }

    @Test
    fun `a staged chat coming on screen is undone, its later commit deletes nothing, and Undo counts it as back`() = runTest {
        val f = Fake(this, "a", "b")
        backgroundScope.launch { f.staged.followPresence(f.onScreen) }
        runCurrent()
        f.stage("a", "b")
        assertEquals(setOf("a", "b"), f.staged.hidden.value)

        f.onScreen.value = setOf("a")
        runCurrent()
        assertEquals(setOf("b"), f.staged.hidden.value, "the opened one is listed again at once")
        // It's closed again before the message goes: still the user's, not staged any more.
        f.onScreen.value = emptySet()
        runCurrent()

        // The batch's message goes away: only the one still staged is deleted.
        val done = f.staged.commit(listOf("a", "b"))
        advanceUntilIdle()
        assertEquals(1, done.await())
        assertEquals(listOf(listOf("b")), f.deletes)
        assertTrue("a" in f.listed)
        assertTrue(f.outcomes.isEmpty(), "nothing was kept by the commit: it was undone before")
        assertEquals(setOf("a"), f.staged.undo(listOf("a", "b")), "an Undo tapped now says it's back, not \"already deleted\"")
        assertEquals(emptySet(), f.staged.undo(listOf("a")), "once")
    }

    @Test
    fun `a chat already on screen when staged isn't undone by staying there`() = runTest {
        val f = Fake(this, "a")
        // A chat open beside home, closing as it's staged.
        f.onScreen.value = setOf("a")
        backgroundScope.launch { f.staged.followPresence(f.onScreen) }
        runCurrent()
        f.stage("a")
        f.onScreen.value = setOf("a", "other")
        runCurrent()
        assertEquals(setOf("a"), f.staged.hidden.value, "it didn't come on screen")

        f.onScreen.value = emptySet()
        runCurrent()
        val done = f.staged.commit(listOf("a"))
        advanceUntilIdle()
        assertEquals(1, done.await())
    }

    // ---- #675: a deleted chat that comes back

    @Test
    fun `a deleted chat stays hidden until the list catches up, then shows again when it comes back and can be staged again`() = runTest {
        val f = Fake(this, "a", "b")
        runCurrent()
        f.staged.seen(f.listed.toSet())
        f.stage("a")
        assertEquals(1, f.staged.commit(listOf("a")).also { advanceUntilIdle() }.await())

        // The list the screen has hasn't caught up: no flash of the deleted chat, and it can't be staged again.
        f.staged.seen(setOf("a", "b"))
        assertEquals(setOf("a"), f.staged.hidden.value)
        assertEquals(emptyList(), f.staged.stage(listOf("a"), setOf("a", "b")))
        assertEquals(1, f.staged.commit(listOf("a")).await(), "asked again, it counts as deleted")

        // The list catches up; it stays left out, since another list may not have yet.
        f.staged.seen(setOf("b"))
        assertEquals(setOf("a"), f.staged.hidden.value)

        // Imported again (or a restored backup): the same id is back.
        f.listed += "a"
        f.staged.seen(setOf("a", "b"))
        assertEquals(emptySet(), f.staged.hidden.value, "listed again")
        assertEquals(listOf("a"), f.stage("a"), "and it can be deleted again")
        val again = f.staged.commit(listOf("a"))
        advanceUntilIdle()
        assertEquals(1, again.await())
        assertEquals(listOf(listOf("a"), listOf("a")), f.deletes)
    }

    @Test
    fun `a list that caught up before the commit finished still lets the chat come back`() = runTest {
        val f = Fake(this, "a")
        runCurrent()
        f.stage("a")
        val done = f.staged.commit(listOf("a"))
        // The list's own update arrives while the commit is still finishing: seen without the chat already.
        f.staged.seen(emptySet())
        advanceUntilIdle()
        assertEquals(1, done.await())
        assertEquals(setOf("a"), f.staged.hidden.value)

        f.listed += "a"
        f.staged.seen(setOf("a"))
        assertEquals(emptySet(), f.staged.hidden.value)
    }

    /** Stages a and b, then opens a (undone), closes it and stages it again [later] ms on: the two windows of a. */
    private suspend fun TestScope.restaged(f: Fake, later: Long): Pair<StagedBatch, StagedBatch> {
        backgroundScope.launch { f.staged.followPresence(f.onScreen) }
        runCurrent()
        val first = f.stage("a", "b")
        f.onScreen.value = setOf("a")
        runCurrent()
        f.onScreen.value = emptySet()
        advanceTimeBy(later)
        runCurrent()
        val second = f.stage("a")
        assertEquals(listOf("a"), second)
        return first to second
    }

    @Test
    fun `an earlier staging's message neither commits nor undoes a chat staged again since`() = runTest {
        val f = Fake(this, "a", "b")
        val (first, second) = restaged(f, later = 0)

        assertEquals(1, f.staged.commit(first).await(), "only b, still staged by the first")
        assertEquals(listOf(listOf("b")), f.deletes)
        assertTrue(f.staged.undo(first).isEmpty(), "the first Undo can't take the second window's chat")
        assertTrue("a" in f.staged.hidden.value, "still in its own window")
        assertEquals(setOf("a"), f.staged.undo(second), "the second Undo brings it back")
        assertTrue("a" in f.listed && "a" !in f.staged.hidden.value)
    }

    @Test
    fun `an earlier staging's backstop doesn't commit a chat staged again since`() = runTest {
        val f = Fake(this, "a", "b")
        val (_, second) = restaged(f, later = 10_000)

        // The first window's backstop fires; the second's has 10 s to go.
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS - 10_000 + 1)
        runCurrent()
        assertEquals(listOf(listOf("b")), f.deletes, "the first timer took only b")
        assertTrue("a" in f.listed)
        assertEquals(setOf("a"), f.staged.undo(second), "the second window still holds it")
    }
    @Test
    fun `a staged chat deleted meanwhile by run-chat retention can't be undone, and shows again if it comes back`() = runTest {
        val f = Fake(this, "a")
        runCurrent()
        val batch = f.stage("a")
        // A task's retention deletes the run chat during the window (#679).
        f.listed -= "a"
        f.staged.seen(f.listed.toSet())

        assertTrue(f.staged.undo(batch).isEmpty(), "Undo says too late: nothing comes back")
        assertTrue("a" in f.staged.hidden.value, "no flash while gone")
        assertEquals(0, f.staged.commit(batch).await(), "nothing left to delete")
        assertTrue(f.deletes.isEmpty())

        f.listed += "a"
        f.staged.seen(f.listed.toSet())
        assertTrue("a" !in f.staged.hidden.value, "back again, shown")
    }
}

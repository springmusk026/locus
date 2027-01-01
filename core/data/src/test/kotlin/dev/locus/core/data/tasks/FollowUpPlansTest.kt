package dev.locus.core.data.tasks

import dev.locus.core.agent.ToolException
import dev.locus.core.model.FollowUpState
import dev.locus.core.model.FollowUps
import dev.locus.core.testing.FakeFollowUpWork
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FollowUpPlansTest {
    private var now = at(10, 15)
    private val work = FakeFollowUpWork()
    private val prefs = MemoryPrefs()
    private val plans = plans()

    private fun plans() = FollowUpPlans(prefs, work, { now }, { ZoneOffset.UTC })

    private fun at(day: Int, hour: Int, minute: Int = 0) = LocalDateTime.of(2026, 11, day, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun add(chat: String, at: Long = at(11, 9)) = plans.add(chat, at, "Look again", "Look it up.")

    @Test
    fun `one is kept, scheduled and read back after a restart`() {
        assertFalse(plans.now.agreed)
        val f = add("a")
        assertEquals(mapOf(f.id to 18 * HOUR), work.waiting.toMap())
        assertEquals(StoredFollowUps(agreed = true, list = listOf(f)), plans().now)
    }

    @Test
    fun `a chat has one at a time`() {
        val f = add("a")
        assertNotNull(plans.problem("a", at(12, 9)))
        assertFailsWith<ToolException> { add("a", at(12, 9)) }
        assertNull(plans.problem("b", at(12, 9)))
        plans.move(f.id, FollowUpState.WAITING, FollowUpState.RUNNING)
        assertNotNull(plans.problem("a", at(12, 9)), "one that runs counts too")
        plans.move(f.id, FollowUpState.RUNNING, FollowUpState.DONE)
        assertNull(plans.problem("a", at(12, 9)))
    }

    @Test
    fun `a day has a few, cancelled ones included`() {
        repeat(FollowUps.MAX_PER_DAY) { plans.cancel(add("a").id) }
        assertFailsWith<ToolException> { add("b") }
        now = at(11, 0, 1)
        add("b")
    }

    @Test
    fun `it can't be right away or weeks ahead`() {
        assertNotNull(plans.problem("a", now + 9 * 60_000))
        assertNull(plans.problem("a", now + 10 * 60_000))
        assertNull(plans.problem("a", now + 14 * 24 * HOUR))
        assertNotNull(plans.problem("a", now + 14 * 24 * HOUR + 1))
    }

    @Test
    fun `a yes that took a while still sets it, and one whose time just passed runs at once`() {
        assertEquals(now + 60_000, add("a", now + 60_000).at, "asked for ten minutes ahead, answered nine minutes later")
        val late = add("b", now - 20 * 60_000)
        assertEquals(now, late.at)
        assertEquals(0L, work.waiting[late.id])
        assertFailsWith<ToolException> { add("c", now - 2 * HOUR) }
    }

    @Test
    fun `whether deleted chats have one is known without reading the file, once it was read`() {
        assertTrue(plans.mayHave(listOf("a")), "not read yet")
        add("a")
        assertTrue(plans.mayHave(listOf("b", "a")))
        assertFalse(plans.mayHave(listOf("b")))
        assertFalse(FollowUpPlans(null, work, { now }, { ZoneOffset.UTC }).mayHave(listOf("a")), "there is no file")
    }

    @Test
    fun `one due in the quiet hours waits until they end`() {
        assertEquals(at(11, 7), add("a", at(10, 23, 30)).at)
        assertEquals(at(12, 7), add("b", at(12, 3)).at)
        assertEquals(at(12, 7), add("c", at(12, 7)).at)
        assertEquals(at(12, 21, 59), add("d", at(12, 21, 59)).at)
    }

    @Test
    fun `cancelled, it doesn't run, and Undo plans it again unless the chat has another`() {
        val f = add("a")
        assertEquals(f, plans.cancel(f.id))
        assertTrue(work.waiting.isEmpty())
        assertNull(plans.cancel(f.id), "only once")
        assertTrue(plans.restore(f.id))
        assertEquals(setOf(f.id), work.waiting.keys)
        assertEquals(f, plans.now.list.single())
        plans.cancel(f.id)
        val other = add("a")
        assertFalse(plans.restore(f.id))
        assertEquals(setOf(other.id), work.waiting.keys)
    }

    @Test
    fun `a deleted chat's follow-up goes with it`() {
        add("a")
        val b = add("b")
        plans.forget(listOf("a"))
        assertEquals(listOf(b), plans.now.list)
        assertEquals(setOf(b.id), work.waiting.keys)
    }

    @Test
    fun `at start, one without its run gets it back and the others stay`() {
        val a = add("a")
        val b = add("b")
        plans.cancel(b.id)
        work.waiting.clear()
        now += HOUR
        plans.rescheduleAll()
        assertEquals(mapOf(a.id to 17 * HOUR), work.waiting.toMap())
    }

    @Test
    fun `a broken file reads as none, and the next one asks again`() {
        prefs.edit().putString("follow_ups", "{not json").commit()
        assertEquals(StoredFollowUps(), plans().now)
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}

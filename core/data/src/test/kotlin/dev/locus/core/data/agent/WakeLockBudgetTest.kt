package dev.locus.core.data.agent

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The rolling 24-hour ledger of wake-lock time (docs/design/stay-awake.md). */
class WakeLockBudgetTest {
    private class MemoryStore : WakeLockLedgerStore {
        var text = ""
        var pending = ""
        override fun read() = text
        override fun readPending() = pending
        override fun write(value: String, pending: String) {
            text = value
            this.pending = pending
        }
    }

    private val hour = 60 * 60 * 1000L
    private val minute = 60 * 1000L
    private val store = MemoryStore()
    private var now = 100 * hour
    private fun budget() = WakeLockBudget(store) { now }

    @Test
    fun `adds up what was recorded and reports what is left`() {
        val budget = budget()
        // One after the other (two stretches that both end now would overlap, and count once: #748).
        budget.record(10 * minute, now - 20 * minute)
        budget.record(20 * minute, now)
        assertEquals(30 * minute, budget.usedMs(now))
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS - 30 * minute, budget.remainingMs(now))
        assertEquals(30 * minute, budget.used.value)
    }

    @Test
    fun `building it reads nothing, the stored ledger is read on first use`() {
        var reads = 0
        val counting = object : WakeLockLedgerStore {
            override fun read(): String { reads++; return "${now - minute}:${30 * minute}" }
            override fun readPending() = ""
            override fun write(value: String, pending: String) = Unit
        }
        val budget = WakeLockBudget(counting) { now }
        assertEquals(0, reads, "the constructor runs on the main thread")
        // Reading the total doesn't load it either (#748): it is 0 until the first use loads the ledger.
        assertEquals(0, budget.used.value)
        assertEquals(0, reads, "reading used touches no storage")
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS - 30 * minute, budget.remainingMs(now))
        assertEquals(30 * minute, budget.used.value)
        assertEquals(1, reads, "read once")
    }

    @Test
    fun `the preferences store opens its preferences on first use`() {
        var opened = 0
        val prefs = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(android.content.SharedPreferences::class.java),
        ) { _, _, _ -> null } as android.content.SharedPreferences
        val store = PrefsLedgerStore { opened++; prefs }
        assertEquals(0, opened)
        store.read()
        store.read()
        assertEquals(1, opened)
    }

    @Test
    fun `the budget is ninety minutes, below the two hours Android vitals counts as excessive`() {
        assertEquals(90 * minute, WakeLockBudget.DAILY_BUDGET_MS)
        assertTrue(WakeLockBudget.DAILY_BUDGET_MS < 2 * hour)
    }

    @Test
    fun `remaining never goes below zero`() {
        val budget = budget()
        budget.record(3 * hour, now)
        assertEquals(0, budget.remainingMs(now))
        assertEquals(0, budget.remainingMs())
    }

    @Test
    fun `time older than 24 hours leaves the total, and a stretch that began before counts only inside the window`() {
        val budget = budget()
        budget.record(30 * minute, now)
        assertEquals(30 * minute, budget.usedMs(now + 23 * hour))
        // The stretch ended exactly 24 h ago: none of it is inside the window.
        assertEquals(0, budget.usedMs(now + 24 * hour))
        // It ended 5 minutes inside the window's start: only those 5 minutes count, though it lasted 30.
        assertEquals(5 * minute, budget.usedMs(now + 24 * hour - 5 * minute))
    }

    @Test
    fun `old entries are dropped from storage at the next record`() {
        val budget = budget()
        budget.record(10 * minute, now)
        now += 25 * hour
        budget.record(5 * minute, now)
        // Without the boot count its age is only the wall clock's word, which may be wrong (#746): kept, not counted.
        assertEquals("${now - 25 * hour}:${10 * minute};${now}:${5 * minute}", store.text)
        assertEquals(5 * minute, budget.usedMs(now))
        now += 8 * 24 * hour
        budget.record(5 * minute, now)
        assertEquals("${now}:${5 * minute}", store.text, "only the new entry is kept once the others are a week old")
    }

    @Test
    fun `survives a new instance, as after the process died`() {
        budget().record(42 * minute, now)
        now += hour
        val again = budget()
        assertEquals(42 * minute, again.usedMs(now))
        assertEquals(42 * minute, again.used.value)
    }

    @Test
    fun `the ledger stays small`() {
        val budget = budget()
        val start = now
        repeat(3_000) { now = start + it * 70_000L; budget.record(1, now) }
        assertEquals(1_000, store.text.split(';').size)
    }

    @Test
    fun `stretches within a minute of each other join, without counting the gap`() {
        val budget = budget()
        val start = now
        budget.record(10 * minute, now)
        // Starts 30 s after the last one ended.
        now = start + 5 * minute + 30_000
        budget.record(5 * minute, now)
        assertEquals("${start + 5 * minute + 30_000}:${15 * minute}", store.text)
        assertEquals(15 * minute, budget.usedMs(start + 6 * minute))
        // Starts 2 minutes after: its own entry.
        now = start + 8 * minute + 30_000
        budget.record(minute, now)
        assertEquals(2, store.text.split(';').size)
        assertEquals(16 * minute, budget.usedMs(start + 9 * minute))
    }

    @Test
    fun `a day of re-arms and trigger checks stays far below the cap`() {
        val budget = budget()
        // A run's re-arms every 4 minutes for 3 hours, and ten tasks' 5-second checks every 15 minutes.
        val start = now
        repeat(45) { now = start + it * 4 * minute; budget.record(4 * minute, now) }
        repeat(96) { check -> repeat(10) { now = start + 4 * hour + check * 15 * minute + it * 10_000; budget.record(5_000, now) } }
        assertTrue(store.text.split(';').size < 1_000)
    }

    @Test
    fun `a clock that was days ahead and is put back doesn't keep the budget spent (#710)`() {
        val budget = budget()
        now += 2 * 24 * hour
        budget.record(90 * minute)
        assertEquals(0, budget.remainingMs())
        // Network time puts the clock back: the stretches it recorded now all lie in the future.
        now -= 2 * 24 * hour
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS, budget.remainingMs())
        budget.refresh()
        assertEquals(0, budget.used.value)
        // A new process reads it the same way; the stored ledger is only rewritten by the next record.
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS, budget().remainingMs())
        budget.record(minute)
        // The stretches ahead are kept (#746): they could be the real ones, with today's clock the wrong one.
        assertEquals("${now + 2 * 24 * hour}:${90 * minute};${now}:${minute}", store.text)
        assertEquals(minute, budget.used.value)
    }

    @Test
    fun `reading the budget while the clock is behind keeps the real use for when it is right again`() {
        val budget = budget()
        budget.record(60 * minute)
        val saved = store.text
        // The phone starts with an old clock (before network time), or the clock is set back for a moment.
        now -= 2 * 24 * hour
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS, budget.remainingMs())
        budget.refresh()
        assertEquals(0, budget.used.value)
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS, budget().remainingMs())
        assertEquals(saved, store.text, "reads don't rewrite the ledger")
        // Back to the true time: the hour still counts, in this instance and in a new one.
        now += 2 * 24 * hour
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS - 60 * minute, budget.remainingMs())
        budget.refresh()
        assertEquals(60 * minute, budget.used.value)
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS - 60 * minute, budget().remainingMs())
    }

    @Test
    fun `a ledger saved while the clock was ahead reads as available, and is cleaned at the next record`() {
        val ahead = "${now + 2 * 24 * hour}:${90 * minute}"
        store.text = ahead
        val budget = budget()
        assertEquals(0, budget.used.value)
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS, budget.remainingMs())
        assertEquals(ahead, store.text, "loading and reading don't rewrite it")
        budget.record(minute)
        assertEquals("$ahead;${now}:${minute}", store.text, "kept for a clock that is behind now (#746)")
    }

    @Test
    fun `a clock put back a few minutes counts the stretch only up to now, and all of it again later`() {
        val budget = budget()
        budget.record(30 * minute)
        val saved = store.text
        now -= 5 * minute
        // The last 5 minutes of the stretch are in the future now: they don't count, and nothing stored changes.
        assertEquals(WakeLockBudget.DAILY_BUDGET_MS - 25 * minute, budget.remainingMs())
        assertEquals(saved, store.text)
        // Ten real minutes later a 10-minute stretch ends: it joins the first. On the wall clock its first 5 minutes
        // overlap the first stretch, and without the boot count nothing says otherwise, so they count once (#748);
        // with it, all 40 count (WakeLockClockTest).
        now += 10 * minute
        budget.record(10 * minute)
        assertEquals(35 * minute, budget.usedMs(now))
        assertEquals(1, store.text.split(';').size)
    }

    @Test
    fun `a record while the clock is behind stores the stretch cut to end now`() {
        val budget = budget()
        budget.record(30 * minute)
        now -= 5 * minute
        // The stretch is kept whole (#746), and the new minute lies inside it on the wall clock, so it adds nothing (#748).
        budget.record(minute)
        assertEquals("${now + 5 * minute}:${30 * minute}", store.text)
        assertEquals(25 * minute, budget.used.value)
    }

    @Test
    fun `a new record after the clock went back keeps the stretches that lie in the future (#746)`() {
        val budget = budget()
        now += 2 * 24 * hour
        budget.record(80 * minute)
        now -= 2 * 24 * hour
        budget.record(10 * minute)
        assertEquals("${now + 2 * 24 * hour}:${80 * minute};${now}:${10 * minute}", store.text)
        assertEquals(10 * minute, budget.used.value)
        // The clock was the wrong one: put right, the 80 minutes count again.
        now += 2 * 24 * hour
        assertEquals(80 * minute, budget.usedMs(now))
    }

    @Test
    fun `reading used touches no storage, and refresh fills it (#748)`() {
        var reads = 0
        val counting = object : WakeLockLedgerStore {
            override fun read(): String { reads++; return "${now - minute}:${30 * minute}" }
            override fun readPending() = ""
            override fun write(value: String, pending: String) = Unit
        }
        val budget = WakeLockBudget(counting) { now }
        repeat(3) { assertEquals(0, budget.used.value) }
        assertEquals(0, reads)
        budget.refresh()
        assertEquals(1, reads)
        assertEquals(30 * minute, budget.used.value)
    }

    @Test
    fun `an overlapping stretch counts only the part outside the last one (#748)`() {
        val budget = budget()
        val start = now
        budget.record(4 * minute, start)
        // A job that ran from 9 minutes before to 1 minute after the run lock's arm ended: 4 of its 10 minutes overlap.
        now = start + minute
        budget.record(10 * minute)
        assertEquals(10 * minute, budget.usedMs(now))
        // A 5-second trigger check inside the stretch adds nothing.
        budget.record(5_000, start)
        assertEquals(10 * minute, budget.usedMs(now))
        assertEquals(1, store.text.split(';').size)
    }

    @Test
    fun `adjacent re-arms still add up exactly`() {
        val budget = budget()
        val start = now
        repeat(3) { now = start + it * 4 * minute; budget.record(4 * minute) }
        assertEquals(12 * minute, budget.usedMs(now))
        // One that starts 30 s after the last end adds all of it, without the gap.
        now += 30_000 + minute
        budget.record(minute)
        assertEquals(13 * minute, budget.usedMs(now))
        assertEquals(1, store.text.split(';').size)
    }

    @Test
    fun `nothing or less is not recorded, and a damaged ledger reads as empty`() {
        val budget = budget()
        budget.record(0, now)
        budget.record(-5, now)
        assertEquals("", store.text)
        store.text = "garbage;1:2:3;x:y;"
        assertEquals(0, WakeLockBudget(store) { now }.usedMs(now))
    }
}

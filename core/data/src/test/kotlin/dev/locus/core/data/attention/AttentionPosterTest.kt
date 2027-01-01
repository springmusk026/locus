package dev.locus.core.data.attention

import dev.locus.core.data.attention.AttentionFixtures.approval
import dev.locus.core.data.attention.AttentionFixtures.pause
import dev.locus.core.data.attention.AttentionFixtures.permission
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** One notification per waiting item (docs/design/needs-you.md, "Notifications"), against a fake notification manager. */
class AttentionPosterTest {
    private class FakeSink : AttentionSink {
        var on = true
        val shown = LinkedHashMap<String, Boolean>()
        val log = mutableListOf<String>()
        var summary: List<String> = emptyList()

        override fun enabled() = on
        val brief = mutableSetOf<String>()

        override fun show(item: AttentionItem, alert: Boolean, brief: Boolean) {
            shown[item.key] = alert
            if (brief) this.brief += item.key else this.brief -= item.key
            log += "show ${item.key}" + if (alert) " alert" else " quiet"
        }
        override fun cancel(key: String) {
            shown.remove(key)
            brief.remove(key)
            log += "cancel $key"
        }
        override fun summary(items: List<AttentionItem>) {
            summary = items.map { it.key }
        }
    }

    /** The clock: items carry the time the list first saw them. */
    private var now = 1_000L
    private var list = emptyList<AttentionItem>()

    private fun see(vararg items: Attention): List<AttentionItem> {
        list = trackAttention(list, items.toList(), now)
        return list
    }

    private val a = Attention.Approval(approval("chat-a"))
    private val b = Attention.AgentPermission("chat-b", "Claude", permission(1))
    private val c = Attention.Budget("chat-c", pause)

    @Test
    fun `each item gets its own notification, alerting once, and goes as soon as it leaves the list`() {
        val sink = FakeSink()
        val poster = AttentionPoster(sink)
        poster.update(see(a), appVisible = false)
        assertEquals(mapOf(a.key to true), sink.shown)
        now += 10
        // A second request doesn't replace the first: two notifications, and the new one alerts.
        poster.update(see(a, b), appVisible = false)
        assertEquals(mapOf(a.key to true, b.key to true), sink.shown)
        assertEquals(listOf("show ${a.key} alert", "show ${b.key} alert"), sink.log)
        assertEquals(listOf(a.key, b.key), sink.summary)
        // The same list again: nothing posted twice.
        poster.update(see(a, b), appVisible = false)
        assertEquals(2, sink.log.size)
        // a answered (here, in Telegram, anywhere): its notification goes at once. The summary stays for
        // the one left: Android takes a group's notifications down with its summary.
        poster.update(see(b), appVisible = false)
        assertEquals(listOf(b.key), sink.shown.keys.toList())
        assertEquals("cancel ${a.key}", sink.log.last())
        assertEquals(listOf(b.key), sink.summary)
        poster.update(emptyList(), appVisible = false)
        assertEquals(emptyList(), sink.summary)
        // One alone gets none.
        poster.update(see(a), appVisible = false)
        assertEquals(emptyList(), sink.summary)
    }

    @Test
    fun `what a muted chat waits for is posted without alerting`() {
        val sink = FakeSink()
        AttentionPoster(sink).update(see(a, b).map { it.copy(muted = it.key == a.key) }, appVisible = false)
        assertEquals(listOf("show ${a.key} quiet", "show ${b.key} alert"), sink.log)
    }

    @Test
    fun `a parked approval keeps its one notification and never alerts again, not even after a restart`() {
        val sink = FakeSink()
        val poster = AttentionPoster(sink)
        poster.update(see(a), appVisible = false)
        // Its run parked (docs/design/approvals-waiting.md, "Parked approvals"): the same card, updated quietly.
        val parked = Attention.Approval(a.request, parked = true)
        poster.update(see(parked), appVisible = false)
        assertEquals(listOf("show ${a.key} alert", "show ${a.key} quiet"), sink.log)
        // The Live Update went with the service, so nothing covers it: still one notification, still quiet.
        poster.update(see(parked), appVisible = false, covered = null)
        assertEquals(2, sink.log.size)
        // A new process posts what still waits: a parked card comes back without sounding.
        val restarted = FakeSink()
        AttentionPoster(restarted).update(see(parked), appVisible = false)
        assertEquals(listOf("show ${a.key} quiet"), restarted.log)
        // Covered by a Live Update, it doesn't get the brief alert either.
        val covered = FakeSink()
        AttentionPoster(covered).update(see(parked), appVisible = false, covered = parked.key)
        assertTrue(covered.log.isEmpty())
    }

    @Test
    fun `with Locus on screen nothing is posted, and back in the background they return without alerting again`() {
        val sink = FakeSink()
        val poster = AttentionPoster(sink)
        poster.update(see(a), appVisible = false)
        poster.update(see(a), appVisible = true)
        assertTrue(sink.shown.isEmpty())
        // A new item while Locus is open: shown by the banner only.
        poster.update(see(a, c), appVisible = true)
        assertTrue(sink.shown.isEmpty())
        poster.update(see(a, c), appVisible = false)
        // a alerted already; c never did, so it alerts now.
        assertEquals(mapOf(a.key to false, c.key to true), sink.shown)
    }

    @Test
    fun `the item the Live Update carries buttons for alerts once, briefly, and isn't kept twice`() {
        val sink = FakeSink()
        val poster = AttentionPoster(sink)
        // The Live Update is a low-importance notification and never alerts: a covers its buttons, so a is posted
        // once on the high channel to alert, and only briefly (it times out), b as usual.
        poster.update(see(a, b), appVisible = false, covered = a.key)
        assertEquals(mapOf(a.key to true, b.key to true), sink.shown)
        assertEquals(setOf(a.key), sink.brief)
        // Updated again while still covered: a isn't posted again, so it doesn't stay beside the Live Update.
        sink.log.clear()
        poster.update(see(a, b), appVisible = false, covered = a.key)
        assertTrue(sink.log.isEmpty(), sink.log.toString())
        // The Live Update moves on to b: a gets its own lasting notification, without alerting again; b's goes.
        poster.update(see(a, b), appVisible = false, covered = b.key)
        assertEquals(mapOf(a.key to false), sink.shown)
        assertEquals(emptySet(), sink.brief)
        // Answered: a's notification goes; a brief one that's answered goes too.
        poster.update(see(b), appVisible = false, covered = b.key)
        assertTrue(sink.shown.isEmpty())
        poster.update(see(c), appVisible = false, covered = c.key)
        assertEquals(setOf(c.key), sink.brief)
        poster.update(emptyList(), appVisible = false)
        assertTrue(sink.shown.isEmpty())
    }

    @Test
    fun `notifications off posts nothing, and a changed lock re-posts quietly`() {
        val sink = FakeSink().apply { on = false }
        val poster = AttentionPoster(sink)
        poster.update(see(a), appVisible = false)
        assertTrue(sink.shown.isEmpty())
        sink.on = true
        poster.update(see(a), appVisible = false)
        assertEquals(mapOf(a.key to true), sink.shown)
        poster.update(see(a), appVisible = false, force = true)
        assertEquals(mapOf(a.key to false), sink.shown)
    }

    @Test
    fun `a notification taken down by its button comes back if the item still waits`() {
        val sink = FakeSink()
        val poster = AttentionPoster(sink)
        poster.update(see(b), appVisible = false)
        sink.cancel(b.key)
        poster.forget(b.key)
        poster.update(see(b), appVisible = false)
        assertEquals(mapOf(b.key to false), sink.shown)
    }

    @Test
    fun `an answer refused until the unlock posts its notification again, alerting once more`() {
        val sink = FakeSink()
        val poster = AttentionPoster(sink)
        poster.update(see(a, c), appVisible = false)
        sink.log.clear()
        // Allow came while the phone was locked (#686): a still waits, and its notification alerts again to open Locus.
        sink.cancel(a.key)
        poster.remind(a.key)
        poster.update(see(a, c), appVisible = false)
        assertEquals(listOf("cancel ${a.key}", "show ${a.key} alert"), sink.log)
        // Only once: the next update leaves it, and a later one doesn't alert.
        poster.update(see(a, c), appVisible = false, force = true)
        assertEquals(false, sink.shown[a.key])
        // A parked (quiet) approval alerts too when reminded; covered by the Live Update, briefly.
        // (Another request: a's later refusals no longer alert.)
        val parked = Attention.Approval(approval("chat-p"), parked = true)
        poster.remind(parked.key)
        poster.update(see(parked, c), appVisible = false, covered = parked.key)
        assertEquals(setOf(parked.key), sink.brief)
        assertEquals(true, sink.shown[parked.key])
        // Locus came to the screen meanwhile: no extra alert afterwards.
        poster.remind(c.key)
        poster.update(see(parked, c), appVisible = true)
        poster.update(see(parked, c), appVisible = false)
        assertEquals(false, sink.shown[c.key])
    }

    @Test
    fun `only the first refusal for a request alerts, later ones repost it quietly`() {
        val sink = FakeSink()
        val poster = AttentionPoster(sink)
        poster.update(see(a, b), appVisible = false)
        sink.log.clear()
        // First refusal: true, so the caller takes it down and it alerts again.
        assertTrue(poster.remind(a.key))
        sink.cancel(a.key)
        poster.update(see(a, b), appVisible = false)
        assertEquals(listOf("cancel ${a.key}", "show ${a.key} alert"), sink.log)
        // Pressed again (a watch, an app with notification access): false, it's posted again in place without alerting.
        sink.log.clear()
        assertFalse(poster.remind(a.key))
        poster.update(see(a, b), appVisible = false)
        assertEquals(listOf("show ${a.key} quiet"), sink.log)
        // Covered by the Live Update: a second refusal doesn't bring back the brief alert.
        assertTrue(poster.remind(b.key))
        poster.update(see(a, b), appVisible = false, covered = b.key)
        sink.log.clear()
        assertFalse(poster.remind(b.key))
        poster.update(see(a, b), appVisible = false, covered = b.key)
        assertTrue(sink.log.none { it.endsWith("alert") }, sink.log.toString())
        // Once Locus has been on screen, or the request left the list, a refusal alerts once more.
        poster.update(see(a, b), appVisible = true)
        assertTrue(poster.remind(a.key))
        poster.update(see(b), appVisible = false)
        assertTrue(poster.remind(a.key))
    }
}

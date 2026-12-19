package dev.locus.core.data.outbox

import dev.locus.core.agent.integrations.ReachMe
import dev.locus.core.database.ReachMeOutboxEntity
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One channel's waiting results as one message: a single one as it was, several as a digest, oldest first and capped. */
class OutboxDigestTest {
    private fun row(id: String, title: String?, body: String, at: Long) = ReachMeOutboxEntity(
        id = id, taskId = "t", conversationId = "c", channel = ReachMe.NTFY, title = title, body = body, createdAt = at,
        expiresAt = 0, attempts = 1, nextAttemptAt = 0, state = ReachMeOutboxEntity.QUEUED, lastError = null, updatedAt = 0,
    )

    @Test
    fun `one result goes as it was`() {
        assertEquals(OutboxDigest.Message("Weather: failed", "Couldn't reach the forecast."), OutboxDigest.of(listOf(row("a", "Weather: failed", "Couldn't reach the forecast.", 1))))
    }

    @Test
    fun `several go as one digest, oldest first, each title in bold over its text`() {
        val digest = OutboxDigest.of(listOf(row("c", "Inbox", "Two new mails.", 3), row("a", "Weather", "Rain after 3 pm.", 1), row("b", null, "Disk at 91%.", 2)))
        assertEquals("Locus: 3 results", digest.title)
        assertEquals("**Weather**\nRain after 3 pm.\n\n" + "Disk at 91%.\n\n" + "**Inbox**\nTwo new mails.", digest.body)
    }

    @Test
    fun `a long result is cut, and a long digest ends with how many more there are`() {
        val long = "x".repeat(2_000)
        val one = OutboxDigest.of(listOf(row("a", "A", long, 1), row("b", "B", "short", 2))).body
        assertTrue(one.startsWith("**A**\n" + "x".repeat(OutboxDigest.ITEM_CHARS - 1) + "…\n\n**B**"), one.take(700))

        val many = OutboxDigest.of((1..20).map { row("r$it", "Task $it", long, it.toLong()) })
        assertTrue(many.body.length <= OutboxDigest.BODY_CHARS, "${many.body.length}")
        assertEquals("Locus: 20 results", many.title)
        // Five 611–613-character items fit under 3,500 with the "more" line; a sixth wouldn't.
        assertEquals(5, Regex("""\*\*Task \d+\*\*""").findAll(many.body).count())
        assertTrue(many.body.endsWith("…and 15 more in Locus"), many.body.takeLast(80))
        assertTrue(many.body.startsWith("**Task 1**"))
    }
}

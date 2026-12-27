package dev.locus.core.data.outbox

import dev.locus.core.testing.TestVault
import dev.locus.core.testing.TestGraph
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.agent.integrations.ReachMe
import dev.locus.core.database.ReachMeOutboxEntity
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.model.QuietHours
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import dev.locus.core.testing.FakeDatabase
import dev.locus.core.testing.FakeOutboxWork
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reach-me outbox (docs/design/reach-me-channels.md, "Outbox") over a fake HTTP engine: the first send as before,
 * only failed channels queued, retries with backoff, digests, giving up, quiet hours, Retry, and what's stored.
 */
class ReachMeOutboxTest {
    private val db = FakeDatabase()
    private val work = FakeOutboxWork()
    private val minute = 60_000L

    /** 2026-05-01 12:00 UTC. */
    private var now = LocalDateTime.of(2026, 5, 1, 12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
    private var online = true

    private val telegramToken = "123456789:AAH7tQwXk2bLmN9pQrStUvWxYz0123456789"
    private val ntfyTopic = "https://ntfy.example/results_4f9a"
    private val vault = mutableMapOf(
        Integrations.ntfy.secret to ntfyTopic,
        Integrations.telegram.secret to "$telegramToken 42",
    )

    /** What the vault holds besides the channels, for the scrubber. */
    private val password = "hunter2-correct-horse"
    private var vaultValues: suspend () -> Collection<String> = { vault.values + password }

    /** Hosts that fail: Telegram is api.telegram.org, ntfy is ntfy.example. */
    private val down = mutableSetOf<String>()
    private val requests = mutableListOf<HttpRequestData>()
    private val http = HttpClient(
        MockEngine { r ->
            requests += r
            if (r.url.host in down) respond("""{"ok":false,"description":"Bad Gateway"}""", HttpStatusCode.BadGateway) else respond("""{"ok":true,"result":{}}""")
        },
    ) { expectSuccess = false }

    private val outbox = ReachMeOutbox(
        db.reachMeOutboxDao, db.scheduledTaskDao, http, SecretResolver { vault[it] }, { vaultValues() }, work,
        clock = { now }, online = { online }, zone = { ZoneOffset.UTC },
    )

    private val telegram = "api.telegram.org"
    private val ntfy = "ntfy.example"

    private fun sentTo(host: String) = requests.filter { it.url.host == host }

    private fun HttpRequestData.text() = (body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private val rows get() = db.outboxRows

    init {
        // Results are only queued for tasks that still exist.
        kotlinx.coroutines.runBlocking { listOf("t", "u", "v").forEach { task(it) } }
    }

    private suspend fun task(id: String) = db.scheduledTaskDao.upsert(ScheduledTaskEntity(id, id, "Check", 60, true, 1, null, null, null))

    private fun row(id: String, task: String, state: String, updatedAt: Long, attempts: Int = 2) = ReachMeOutboxEntity(
        id, task, "c", ReachMe.TELEGRAM, "Weather", "Rain.", updatedAt, updatedAt + OutboxPolicy.MAX_AGE_MS, attempts, updatedAt,
        state, "HTTP 502", updatedAt,
    )

    /** Text a run made link-safe, ending in an address on a host it trusts, placed so a digest's cut falls inside its host. */
    private val trustedAtCut = "=".repeat(OutboxDigest.ITEM_CHARS - 1 - "https://secret123.example.co".length) + "https://secret123.example.com/x and more"

    private val cutHost = Regex("secret123\\.example\\.co(?!m)")

    @Test
    fun `results go out as plain text, and a digest's cut is checked again`() = runTest {
        down += ntfy
        outbox.deliver("t", "c", "Weather", trustedAtCut)
        outbox.deliver("t", "c", "Weather", "Rain at evil[.]example, see https://secret123.example.com/x")
        // The first send: Telegram as plain text, the trusted address kept as it was.
        val first = sentTo(telegram).first().text()
        assertFalse("parse_mode" in first, first)
        assertTrue("https://secret123.example.com/x" in first, first)
        assertTrue(sentTo(ntfy).all { it.headers["Markdown"] == null })

        down.clear()
        requests.clear()
        now += 2 * minute
        outbox.flush()
        val digest = sentTo(ntfy).single().text()
        assertTrue(digest.startsWith("**Weather**"), digest)
        // The digest cut the first result inside its address's host; what's left of it isn't a link to another host.
        assertFalse(cutHost.containsMatchIn(digest), digest)
        assertTrue("https://secret123.example.com/x" in digest, digest)
        assertNull(sentTo(ntfy).single().headers["Markdown"])
    }

    /** A row an older version queued: a bare UUID for its id, and its text stored as the run wrote it. */
    private fun oldRow(body: String, state: String = ReachMeOutboxEntity.QUEUED) =
        row(java.util.UUID.randomUUID().toString(), "t", state, now).copy(body = body, nextAttemptAt = now)

    @Test
    fun `a row an older version queued has its addresses sent as text, on flush and on retry`() = runTest {
        db.reachMeOutboxDao.insert(listOf(oldRow("See https://old.example/plan")))
        outbox.flush()
        val flushed = sentTo(telegram).single().text()
        assertFalse("https://old.example" in flushed, flushed)
        assertTrue("hxxps[:]//old[.]example/plan" in flushed, flushed)

        requests.clear()
        db.reachMeOutboxDao.insert(listOf(oldRow("Also https://old.example/again", ReachMeOutboxEntity.GAVE_UP)))
        assertEquals(RetryResult.Delivered, outbox.retryNow("t"))
        val retried = sentTo(telegram).single().text()
        assertFalse("https://old.example" in retried, retried)
        assertTrue("hxxps[:]//old[.]example/again" in retried, retried)
    }

    @Test
    fun `a row queued now keeps its trusted address on retry, and a digest with an older row keeps only that one`() = runTest {
        down += telegram
        outbox.deliver("t", "c", "Plan", "See https://docs.example.org/plan")
        assertTrue(rows.single().id.startsWith(ReachMeOutbox.LINK_SAFE_PREFIX), rows.single().id)
        down.clear()
        requests.clear()
        assertEquals(RetryResult.Delivered, outbox.retryNow("t"))
        assertTrue("https://docs.example.org/plan" in sentTo(telegram).single().text())

        down += telegram
        outbox.deliver("t", "c", "Plan", "Again https://docs.example.org/plan")
        db.reachMeOutboxDao.insert(listOf(oldRow("Old https://old.example/x")))
        down.clear()
        requests.clear()
        now += 2 * minute
        outbox.flush()
        val digest = sentTo(telegram).single().text()
        assertTrue("Locus: 2 results" in digest, digest)
        assertTrue("https://docs.example.org/plan" in digest, digest)
        assertFalse("https://old.example" in digest, digest)
        assertTrue("hxxps[:]//old[.]example/x" in digest, digest)
    }

    @Test
    fun `in a digest, an older row's address on a host a newer row trusts is still sent as text`() = runTest {
        down += telegram
        outbox.deliver("t", "c", "Plan", "See https://docs.example.org/plan")
        db.reachMeOutboxDao.insert(listOf(oldRow("Old https://docs.example.org/old").copy(title = "Open docs.example.org/t")))
        down.clear()
        requests.clear()
        now += 2 * minute
        outbox.flush()
        val digest = sentTo(telegram).single().text()
        assertTrue("Locus: 2 results" in digest, digest)
        assertTrue("https://docs.example.org/plan" in digest, digest)
        assertFalse("https://docs.example.org/old" in digest, digest)
        assertTrue("hxxps[:]//docs[.]example[.]org/old" in digest, digest)
        assertTrue("docs[.]example[.]org/t" in digest, digest)
    }

    @Test
    fun `a host in a result's title isn't trusted, only those left intact in its text`() = runTest {
        outbox.deliver("t", "c", "Open evil.example/x", "See https://docs.example.org/plan")
        val title = sentTo(ntfy).single().headers["Title"]!!
        assertEquals("Open evil[.]example/x", title)
        assertTrue("https://docs.example.org/plan" in sentTo(ntfy).single().text())
    }

    @Test
    fun `a first send every channel takes queues nothing`() = runTest {
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        assertEquals(1, sentTo(telegram).size)
        assertEquals(1, sentTo(ntfy).size)
        assertEquals(emptyList(), rows)
        assertEquals(emptyList(), work.scheduled)
    }

    @Test
    fun `only the channel that failed is queued, to be tried a minute later`() = runTest {
        down += telegram
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        val row = rows.single()
        assertEquals(ReachMe.TELEGRAM, row.channel)
        assertEquals(ReachMeOutboxEntity.QUEUED, row.state)
        assertEquals(1, row.attempts)
        assertEquals(now + minute, row.nextAttemptAt)
        assertEquals(now + OutboxPolicy.MAX_AGE_MS, row.expiresAt)
        assertTrue(row.lastError!!.isNotBlank())
        assertEquals("t", row.taskId)
        assertEquals("c", row.conversationId)
        assertEquals(now + minute, work.next)
        // Not due yet: nothing goes out.
        requests.clear()
        assertEquals(now + minute, outbox.flush())
        assertEquals(emptyList(), requests)
    }

    @Test
    fun `three results waiting for one channel go out as one digest`() = runTest {
        down += telegram
        outbox.deliver("t", "c1", "Weather", "Rain after 3 pm.")
        now += 1_000
        outbox.deliver("u", "c2", "Inbox", "Two new mails.")
        now += 1_000
        outbox.deliver("v", "c3", "Disk", "91% full.")
        assertEquals(3, rows.size)
        down.clear()
        requests.clear()
        now += 2 * minute
        assertNull(outbox.flush())
        val sent = sentTo(telegram).single().text()
        assertTrue("Locus: 3 results" in sent, sent)
        val order = listOf("Weather", "Rain after 3 pm.", "Inbox", "Two new mails.", "Disk", "91% full.").map { sent.indexOf(it) }
        assertTrue(order.all { it >= 0 } && order == order.sorted(), sent)
        assertTrue(rows.all { it.state == ReachMeOutboxEntity.DELIVERED && it.attempts == 2 })
        assertEquals(emptyList(), sentTo(ntfy))
    }

    @Test
    fun `each channel gets its own message`() = runTest {
        down += setOf(telegram, ntfy)
        outbox.deliver("t", "c1", "Weather", "Rain after 3 pm.")
        outbox.deliver("u", "c2", "Inbox", "Two new mails.")
        assertEquals(4, rows.size)
        down.clear()
        requests.clear()
        now += 2 * minute
        outbox.flush()
        assertEquals(1, sentTo(telegram).size)
        assertEquals(1, sentTo(ntfy).size)
        assertEquals("Locus: 2 results", sentTo(ntfy).single().headers["Title"])
        assertTrue(rows.all { it.state == ReachMeOutboxEntity.DELIVERED })
    }

    @Test
    fun `after eight tries it gives up`() = runTest {
        down += telegram
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        var next: Long? = rows.single().nextAttemptAt
        var waits = 0
        while (next != null && waits < 20) {
            now = next
            next = outbox.flush()
            waits++
        }
        val row = rows.single()
        assertEquals(ReachMeOutboxEntity.GAVE_UP, row.state)
        assertEquals(OutboxPolicy.MAX_ATTEMPTS, row.attempts)
        assertEquals(OutboxPolicy.MAX_ATTEMPTS, sentTo(telegram).size)
        assertEquals(7, waits)
        assertTrue(row.lastError!!.isNotBlank())
    }

    @Test
    fun `a result past its day is given up without a send`() = runTest {
        down += telegram
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        requests.clear()
        now += 25 * 60 * minute
        assertNull(outbox.flush())
        assertEquals(ReachMeOutboxEntity.GAVE_UP, rows.single().state)
        assertEquals(emptyList(), requests)
    }

    @Test
    fun `a channel removed since is given up`() = runTest {
        down += telegram
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        vault.remove(Integrations.telegram.secret)
        requests.clear()
        now += 2 * minute
        outbox.flush()
        assertEquals(ReachMeOutboxEntity.GAVE_UP, rows.single().state)
        assertEquals(OutboxPolicy.CHANNEL_REMOVED, rows.single().lastError)
        // The first send and this one: Tasks says "after 2 tries", never fewer than were made.
        assertEquals(2, rows.single().attempts)
        assertEquals(
            DeliveryStatus(DeliveryState.GAVE_UP, listOf(ReachMe.TELEGRAM), lastError = OutboxPolicy.CHANNEL_REMOVED, attempts = 2),
            outbox.statuses().first()["t"],
        )
        assertEquals(emptyList(), requests)
    }

    @Test
    fun `retry sends a given-up result now and delivers it`() = runTest {
        down += telegram
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        now += 25 * 60 * minute
        outbox.flush()
        assertEquals(DeliveryState.GAVE_UP, outbox.statuses().first().getValue("t").state)
        down.clear()
        requests.clear()
        assertEquals(RetryResult.Delivered, outbox.retryNow("t"))
        assertEquals(1, sentTo(telegram).size)
        assertTrue("Rain after 3 pm." in sentTo(telegram).single().text())
        assertEquals(ReachMeOutboxEntity.DELIVERED, rows.single().state)
        assertEquals(DeliveryStatus(DeliveryState.DELIVERED, listOf(ReachMe.TELEGRAM), attempts = 1), outbox.statuses().first()["t"])
        // Nothing left to retry.
        assertEquals(RetryResult.Nothing, outbox.retryNow("t"))
    }

    @Test
    fun `a retry that fails says why and keeps trying`() = runTest {
        down += telegram
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        val result = outbox.retryNow("t")
        assertTrue(result is RetryResult.Failed && result.error.isNotBlank(), "$result")
        val row = rows.single()
        assertEquals(ReachMeOutboxEntity.QUEUED, row.state)
        assertEquals(1, row.attempts)
        assertEquals(now + minute, row.nextAttemptAt)
    }

    @Test
    fun `retry offline sends nothing and waits for the network`() = runTest {
        down += telegram
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        now += 25 * 60 * minute
        outbox.flush()
        online = false
        requests.clear()
        assertEquals(RetryResult.Offline, outbox.retryNow("t"))
        assertEquals(emptyList(), requests)
        val row = rows.single()
        assertEquals(ReachMeOutboxEntity.QUEUED, row.state)
        assertEquals(now, row.nextAttemptAt)
        assertEquals(now + OutboxPolicy.MAX_AGE_MS, row.expiresAt)
        assertEquals(0, row.attempts)
        assertEquals(now, work.next)
        // Back online, the worker (held until there's a network) sends it.
        online = true
        down.clear()
        outbox.flush()
        assertEquals(ReachMeOutboxEntity.DELIVERED, rows.single().state)
    }

    @Test
    fun `a task's quiet hours hold its results until they end, and retry doesn't wait`() = runTest {
        val trigger = TaskTrigger(TriggerSource.NTFY, quietHours = QuietHours(22 * 60, 7 * 60))
        db.scheduledTaskDao.upsert(
            ScheduledTaskEntity("t", "Alerts", "Check", 60, true, 1, null, null, null, triggerJson = trigger.toJson()),
        )
        now = LocalDateTime.of(2026, 5, 1, 22, 30).toInstant(ZoneOffset.UTC).toEpochMilli()
        down += telegram
        outbox.deliver("t", "c", "Alerts", "Door opened.")
        down.clear()
        requests.clear()
        now += 2 * minute
        val morning = LocalDateTime.of(2026, 5, 2, 7, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertEquals(morning, outbox.flush())
        assertEquals(emptyList(), requests)
        assertEquals(morning, rows.single().nextAttemptAt)
        assertEquals(morning, work.next)
        assertEquals(RetryResult.Delivered, outbox.retryNow("t"))
        assertEquals(1, sentTo(telegram).size)
    }

    @Test
    fun `a send a dead process left is sent again once stale`() = runTest {
        val left = ReachMeOutboxEntity(
            "r", "t", "c", ReachMe.NTFY, "Weather", "Rain.", now - 10 * minute, now + 60 * minute, 2, now - 9 * minute,
            ReachMeOutboxEntity.SENDING, "HTTP 502", now - 4 * minute,
        )
        db.reachMeOutboxDao.insert(listOf(left))
        assertEquals(DeliveryState.SENDING, outbox.statuses().first().getValue("t").state)
        // Still within five minutes: it may be going out.
        assertEquals(now + minute, outbox.flush())
        assertEquals(emptyList(), requests)
        now += 2 * minute
        assertNull(outbox.flush())
        assertEquals(1, sentTo(ntfy).size)
        assertEquals(ReachMeOutboxEntity.DELIVERED, rows.single().state)
    }

    @Test
    fun `stored text has vault values and tokens taken out, and no row holds a credential`() = runTest {
        down += setOf(telegram, ntfy)
        val other = "987654321:ZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZ"
        outbox.deliver("t", "c", "Login $password", "Your password is $password and the bot token $other. Two new mails.")
        // The first send went out as before, with the text as it was.
        assertTrue("Two new mails." in sentTo(ntfy).single().text())
        assertEquals(2, rows.size)
        for (row in rows) {
            assertTrue("Two new mails." in row.body, row.body)
            for (secret in listOf(password, other, telegramToken, ntfyTopic, "$telegramToken 42")) {
                assertFalse(secret in row.toString(), "$secret in $row")
            }
        }
    }

    @Test
    fun `if the vault can't be read, nothing is stored`() = runTest {
        down += telegram
        vaultValues = { error("The vault is locked") }
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        assertEquals(1, sentTo(telegram).size)
        assertEquals(emptyList(), rows)
        assertEquals(emptyList(), work.scheduled)
    }

    @Test
    fun `while the saved keys are closed, the app's own outbox stores nothing`() = runTest {
        down += telegram
        val graph = TestGraph(backgroundScope, vault = TestVault(open = false))
        val app = ReachMeOutbox(graph.context, db.reachMeOutboxDao, db.scheduledTaskDao, http, SecretResolver { vault[it] }, graph.secrets)
        app.deliver("t", "c", "Weather", "Rain after 3 pm.")
        assertEquals(1, sentTo(telegram).size)
        assertEquals(emptyList(), rows)
    }

    @Test
    fun `without a task the result is sent but not queued`() = runTest {
        down += telegram
        outbox.deliver(null, "c", "Weather", "Rain after 3 pm.")
        assertEquals(1, sentTo(telegram).size)
        assertEquals(emptyList(), rows)
    }

    @Test
    fun `forget drops a deleted task's rows, and only its rows`() = runTest {
        down += telegram
        outbox.deliver("t", "c1", "Weather", "Rain after 3 pm.")
        outbox.deliver("u", "c2", "Inbox", "Two new mails.")
        outbox.forget("t")
        assertEquals(listOf("u"), rows.map { it.taskId })
        assertEquals(setOf("u"), outbox.statuses().first().keys)
    }

    @Test
    fun `a retry the screen cancels mid-send is seen through, and a run was scheduled before the rows were marked`() = runTest {
        down += telegram
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        down.clear()
        val entered = kotlinx.coroutines.CompletableDeferred<Long?>()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val held = ReachMeOutbox(
            db.reachMeOutboxDao, db.scheduledTaskDao,
            HttpClient(MockEngine { entered.complete(work.next); gate.await(); respond("""{"ok":true,"result":{}}""") }) { expectSuccess = false },
            SecretResolver { vault[it] }, { vaultValues() }, work, clock = { now }, zone = { ZoneOffset.UTC },
        )
        val retry = launch { held.retryNow("t") }
        // While it sends: the rows say so, and a run is waiting for when they'd go stale.
        assertEquals(now + OutboxPolicy.STALE_SENDING_MS, entered.await())
        assertEquals(ReachMeOutboxEntity.SENDING, rows.single().state)
        retry.cancel()
        gate.complete(Unit)
        retry.join()
        assertEquals(ReachMeOutboxEntity.DELIVERED, rows.single().state)
        // Nothing left: the waiting run is dropped.
        assertNull(work.next)
    }

    @Test
    fun `retry takes a send a dead process left, and leaves one that may still be going`() = runTest {
        db.reachMeOutboxDao.insert(listOf(row("stale", "t", ReachMeOutboxEntity.SENDING, now - OutboxPolicy.STALE_SENDING_MS - 1)))
        db.reachMeOutboxDao.insert(listOf(row("live", "u", ReachMeOutboxEntity.SENDING, now - minute)))
        // Tasks shows the stale one as waiting, with Retry on.
        assertEquals(DeliveryState.QUEUED, outbox.statuses().first().getValue("t").state)
        assertEquals(RetryResult.Delivered, outbox.retryNow("t"))
        assertEquals(1, sentTo(telegram).size)
        assertEquals(RetryResult.Nothing, outbox.retryNow("u"))
        assertEquals(1, sentTo(telegram).size)
        assertEquals(mapOf("stale" to ReachMeOutboxEntity.DELIVERED, "live" to ReachMeOutboxEntity.SENDING), rows.associate { it.id to it.state })
    }

    @Test
    fun `queueing and retrying prune old settled rows too`() = runTest {
        val oldDone = row("old-done", "u", ReachMeOutboxEntity.DELIVERED, now - OutboxPolicy.KEEP_DELIVERED_MS - 1)
        val oldGone = row("old-gone", "u", ReachMeOutboxEntity.GAVE_UP, now - OutboxPolicy.KEEP_GAVE_UP_MS - 1)
        db.reachMeOutboxDao.insert(listOf(oldDone, oldGone))
        down += telegram
        outbox.deliver("t", "c", "Weather", "Rain after 3 pm.")
        assertEquals(listOf("t"), rows.map { it.taskId })

        db.reachMeOutboxDao.insert(listOf(oldDone, oldGone))
        outbox.retryNow("v")
        assertEquals(listOf("t"), rows.map { it.taskId })
    }

    @Test
    fun `a task given up on more than a week ago shows nothing in Tasks`() = runTest {
        db.reachMeOutboxDao.insert(listOf(row("old", "t", ReachMeOutboxEntity.GAVE_UP, now - OutboxPolicy.KEEP_GAVE_UP_MS - 1, attempts = 8)))
        db.reachMeOutboxDao.insert(listOf(row("recent", "u", ReachMeOutboxEntity.GAVE_UP, now - minute, attempts = 8)))
        assertEquals(setOf("u"), outbox.statuses().first().keys)
    }

    @Test
    fun `a task deleted while its result was out gets no rows`() = runTest {
        val racing = ReachMeOutbox(
            db.reachMeOutboxDao, db.scheduledTaskDao,
            HttpClient(
                MockEngine {
                    // The user deletes the task while the first send is out (TaskRepository.delete: the row, then forget).
                    db.scheduledTaskDao.delete("t")
                    respond("", HttpStatusCode.BadGateway)
                },
            ) { expectSuccess = false },
            SecretResolver { vault[it] }, { vaultValues() }, work, clock = { now }, zone = { ZoneOffset.UTC },
        )
        racing.deliver("t", "c", "Weather", "Rain after 3 pm.")
        assertEquals(emptyList(), rows)
        assertEquals(emptyList(), work.scheduled)
    }

    @Test
    fun `old delivered and given-up rows are pruned`() = runTest {
        down += telegram
        outbox.deliver("t", "c1", "Weather", "Rain after 3 pm.")
        down.clear()
        now += 2 * minute
        outbox.flush()
        assertEquals(ReachMeOutboxEntity.DELIVERED, rows.single().state)
        now += 25 * 60 * minute
        outbox.flush()
        assertEquals(emptyList(), rows)
    }
}

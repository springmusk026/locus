package dev.locus.core.database

import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TokenUsage
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [MESSAGE_USAGE_ROWS], what a helper's row counts its steps, tokens and spend from (#719), on a real SQLite with the
 * v28 schema: the same counts as the old count over every message of the chat, read through the chat's index without
 * the messages' content.
 */
class MessageUsageRowsSqlTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    private val json = Json { ignoreUnknownKeys = true }

    /** One sample message: seq, chat, role, usage JSON (null for none) and who answered. */
    private data class Row(val seq: Int, val chat: String, val role: String, val usage: String?, val providerId: String? = null, val model: String? = null)

    private val rows = listOf(
        Row(1, "h", "USER", null),
        Row(2, "h", "ASSISTANT", """{"input":1200,"output":80,"cacheRead":1000}""", "p", "m1"),
        Row(3, "other", "ASSISTANT", """{"input":999,"output":999}""", "p", "m1"),
        Row(4, "h", "TOOL", null),
        // A reply without usage is still a step.
        Row(5, "h", "ASSISTANT", null),
        Row(6, "h", "ASSISTANT", """{"input":900,"output":40,"cacheRead":300,"serverCompaction":{"input":500,"output":60}}""", null, "m2"),
        // Usage the old count read on any role, and usage it couldn't read (counted as none).
        Row(7, "h", "TOOL", """{"input":10,"output":1}"""),
        Row(8, "h", "ASSISTANT", "not json", "p", null),
        Row(9, "other", "USER", null),
    )

    private fun sql(s: String?) = s?.let { "'" + it.replace("'", "''") + "'" } ?: "NULL"

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(28).createAll())
        db.run(
            "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt) VALUES ('h', 'Helper', 'p', 'prompt', 1, 2), " +
                "('other', 'Other', 'p', 'prompt', 1, 2);",
        )
        rows.forEach { r ->
            db.run(
                "INSERT INTO messages (seq, id, conversationId, role, partsJson, createdAt, usageJson, providerId, model) VALUES " +
                    "(${r.seq}, 'm${r.seq}', '${r.chat}', '${r.role}', '[{\"type\":\"text\",\"text\":\"${"x".repeat(2_000)}\"}]', ${r.seq}, " +
                    "${sql(r.usage)}, ${sql(r.providerId)}, ${sql(r.model)});",
            )
        }
    }

    private fun usageRows(chat: String, after: Long, upTo: Long): List<Row> =
        db.rows(MESSAGE_USAGE_ROWS.replace(":conversationId", "'$chat'").replace(":after", "$after").replace(":upTo", "$upTo") + ";").map { line ->
            val c = line.split('|').map { it.ifEmpty { null } }
            Row(c[0]!!.toInt(), chat, c[1]!!, c[2], c[3], c[4])
        }

    private fun decode(usage: String?): TokenUsage? = usage?.let { runCatching { json.decodeFromString(TokenUsage.serializer(), it) }.getOrNull() }

    /** Steps, tokens and the requests to price, as the old code counted them from a chat's decoded messages. */
    private fun tally(messages: List<Row>): Triple<Int, Long, List<Triple<TokenUsage, String?, String?>>> {
        val billed = messages.mapNotNull { m -> decode(m.usage)?.let { Triple(it, m.providerId, m.model) } }
        return Triple(messages.count { it.role == "ASSISTANT" }, billed.sumOf { TaskBudget.budgetTokens(it.first) }, billed)
    }

    @Test
    fun `the rows give the counts the old count over every message gave`() {
        val old = tally(rows.filter { it.chat == "h" }.sortedBy { it.seq })
        val read = usageRows("h", 0, 9)
        assertEquals(old, tally(read))
        assertEquals(4, old.first)
        assertEquals(
            TaskBudget.budgetTokens(TokenUsage(1200, 80, cacheRead = 1000)) +
                TaskBudget.budgetTokens(TokenUsage(900, 40, cacheRead = 300, serverCompaction = TokenUsage(500, 60))) +
                TaskBudget.budgetTokens(TokenUsage(10, 1)),
            old.second,
        )
        assertEquals(listOf(1, 2, 4, 5, 6, 7, 8), read.map { it.seq }.sorted())
        assertEquals(read.map { it.seq }.sorted(), read.map { it.seq }, "in order, so the spend adds up in the same order")
    }

    @Test
    fun `a window reads only the rows written since, and the windows add up to the whole`() {
        val first = usageRows("h", 0, 4)
        val then = usageRows("h", 4, 9)
        assertEquals(listOf(1, 2, 4), first.map { it.seq })
        assertEquals(listOf(5, 6, 7, 8), then.map { it.seq })
        assertEquals(usageRows("h", 0, 9), first + then)
    }

    @Test
    fun `it searches the chat's rows through its index, without scanning the table`() {
        val plan = db.rows("EXPLAIN QUERY PLAN " + MESSAGE_USAGE_ROWS.replace(":conversationId", "'h'").replace(":after", "0").replace(":upTo", "9") + ";")
        assertTrue(plan.any { it.contains("SEARCH messages USING INDEX index_messages_conversationId") }, plan.joinToString("\n"))
        assertFalse(plan.any { it.contains("SCAN") || it.contains("TEMP B-TREE") }, plan.joinToString("\n"))
    }
}

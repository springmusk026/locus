package dev.locus.core.database

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/**
 * The v24 → v25 migration (run-chat retention, docs/design/scheduled-runs.md, "Run chats"): `scheduled_tasks.keepRuns`
 * and `conversations.runOfTaskId` with its index, run the way Room runs it ([RunRetentionMigration]'s statements), and
 * the backfill that gives untouched run chats from before back to their task. Also [RUN_CHATS] on a real SQLite.
 */
class RunRetentionMigrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(24).createAll())
    }

    private fun migrate() = db.run(MIGRATE_24_25)

    private fun shape(table: String) =
        "SELECT name, type, \"notnull\", CASE WHEN dflt_value = 'NULL' THEN NULL ELSE dflt_value END, pk FROM pragma_table_info('$table');"
    private fun indices(table: String) = "SELECT name, sql FROM sqlite_master WHERE type = 'index' AND tbl_name = '$table' AND name NOT LIKE 'sqlite_%' ORDER BY name;"
    private fun foreignKeys(table: String) = "SELECT \"table\", \"from\", \"to\", on_delete FROM pragma_foreign_key_list('$table');"

    private fun task(id: String, title: String, createdAt: Long = 1) =
        "INSERT INTO scheduled_tasks (id, title, prompt, intervalMinutes, enabled, createdAt, lastRunAt, lastConversationId, lastSummary) " +
            "VALUES ('$id', ${Sqlite3.literal(title)}, 'Check', 60, 1, $createdAt, NULL, NULL, NULL);"

    private fun chat(id: String, title: String, pinned: Int = 0, parent: String? = null, hidden: Int = 0, createdAt: Long = 1) =
        "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt, pinned, parentConversationId, hidden) " +
            "VALUES ('$id', ${Sqlite3.literal(title)}, 'p', 'prompt', $createdAt, $createdAt, $pinned, ${parent?.let { "'$it'" } ?: "NULL"}, $hidden);"

    @Test
    fun `the schema matches a fresh v25 database and keeps every row`() {
        db.run(task("t", "Inbox") + chat("c", "Chat") + "INSERT INTO messages (id, conversationId, role, partsJson, createdAt, format, rawPayload) VALUES ('m', 'c', 'USER', '[]', 1, NULL, NULL);")
        val before = db.run("SELECT * FROM conversations; SELECT * FROM scheduled_tasks; SELECT * FROM messages;")
        migrate()
        val fresh = Sqlite3(tmp.newFile("fresh.db")).apply { run(ExportedSchema(25).createAll()) }
        val tables = "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name;"
        assertEquals(fresh.rows(tables), db.rows(tables))
        for (table in fresh.rows(tables)) {
            assertEquals(fresh.run(shape(table)), db.run(shape(table)), table)
            assertEquals(fresh.run(indices(table)), db.run(indices(table)), table)
            assertEquals(fresh.run(foreignKeys(table)), db.run(foreignKeys(table)), table)
        }
        // The new columns come last: what was there is unchanged; the task keeps 50, the plain chat is no run's.
        val after = db.run("SELECT * FROM conversations; SELECT * FROM scheduled_tasks; SELECT * FROM messages;").lines()
        val expected = before.lines().mapIndexed { i, row -> row + if (i == 0) "|" else if (i == 1) "|50" else "" }
        assertEquals(expected, after)
        assertEquals("ok", db.run("PRAGMA integrity_check;"))
    }

    @Test
    fun `untouched run chats from before go back to their task, renamed and pinned ones stay the user's`() {
        db.run(
            task("inbox", "Inbox", createdAt = 1) + task("inbox-work", "Inbox · Work", createdAt = 2) + task("sale", "50%_off") + task("twin", "Inbox", createdAt = 3) +
                chat("s1", "Scheduled: Inbox · 12/1/26, 9:00 AM") +
                chat("e1", "Event: Inbox · 12/1/26, 9:15 AM") +
                chat("w1", "Scheduled: Inbox · Work · 12/1/26, 9:30 AM") +
                chat("p1", "Scheduled: 50%_off · 12/1/26, 10:00 AM") +
                chat("like", "Scheduled: 50X-off · 12/1/26, 10:00 AM") +
                chat("renamed", "Weekly inbox notes") +
                chat("pinned", "Scheduled: Inbox · 12/2/26, 9:00 AM", pinned = 1) +
                chat("helper", "Scheduled: Inbox · 12/2/26, 9:00 AM", parent = "s1", hidden = 1) +
                chat("gone", "Scheduled: Deleted task · 12/1/26, 9:00 AM") +
                chat("nodate", "Scheduled: Inbox") +
                // Forked from a run chat: the user's own (ConversationRepository.forkTitle adds " (fork)").
                chat("fork", "Scheduled: Inbox · 12/1/26, 9:00 AM (fork)"),
        )
        migrate()
        assertEquals(
            listOf(
                "e1|inbox", "fork|", "gone|", "helper|", "like|", "nodate|", "p1|sale", "pinned|", "renamed|", "s1|inbox", "w1|inbox-work",
            ),
            db.rows("SELECT id, runOfTaskId FROM conversations ORDER BY id;"),
        )
        assertEquals(listOf("inbox|50", "inbox-work|50", "sale|50", "twin|50"), db.rows("SELECT id, keepRuns FROM scheduled_tasks ORDER BY id;"))
    }

    private fun runChats(taskId: String) = db.rows(RUN_CHATS.replace(":taskId", "'$taskId'") + ";")

    @Test
    fun `RUN_CHATS lists a task's run chats newest first with their flags, reading no transcript`() {
        migrate()
        fun run(id: String, at: Long, task: String = "t", pinned: Int = 0) = chat(id, "Scheduled: Inbox · $at", pinned = pinned, createdAt = at) +
            "UPDATE conversations SET runOfTaskId = '$task' WHERE id = '$id';"
        fun user(id: String, chat: String, text: String? = "Check my inbox") =
            "INSERT INTO messages (id, conversationId, role, partsJson, createdAt, format, rawPayload, searchText) " +
                "VALUES ('$id', '$chat', 'USER', '[]', 1, NULL, NULL, ${text?.let(Sqlite3::literal) ?: "NULL"});"
        fun reply(id: String, chat: String) = "INSERT INTO messages (id, conversationId, role, partsJson, createdAt, format, rawPayload) VALUES ('$id', '$chat', 'ASSISTANT', '[]', 1, NULL, NULL);"
        fun proposal(id: String, chat: String, status: String, dismissed: Int = 0) =
            "INSERT INTO proposals (id, conversationId, taskId, source, callId, toolName, argumentsJson, summary, reason, flags, taintSources, previewJson, " +
                "createdAt, expiresAt, status, dismissed) VALUES ('$id', '$chat', 't', 'Inbox', 'call-$id', 'email_send', '{}', 's', NULL, '', '', NULL, 1, 9, '$status', $dismissed);"
        db.run(
            task("t", "Inbox") + task("other", "Other") +
                // The run's prompt, its reply and a note from Locus (a completion check: no searchText): one message of the user's.
                run("old", 1) + user("u1", "old") + reply("a1", "old") + user("n1", "old", text = null) +
                run("replied", 2) + user("u2", "replied") + user("u3", "replied") +
                run("pinned", 3, pinned = 1) +
                run("waiting", 4) + proposal("p1", "waiting", "PENDING") +
                run("decided", 5) + proposal("p2", "decided", "DONE") + proposal("p3", "decided", "PENDING", dismissed = 1) +
                run("open-turn", 6) + "INSERT INTO task_runs (id, conversationId, startedAt) VALUES ('r', 'open-turn', 6);" +
                run("marker", 7) + "UPDATE scheduled_tasks SET runWorkId = 'w', runConversationId = 'marker', runStartedAt = 7 WHERE id = 'other';" +
                run("theirs", 8, task = "other") +
                chat("plain", "Chat", createdAt = 9),
        )
        assertEquals(
            listOf(
                "marker|0|0|0|1", "open-turn|0|0|0|1", "decided|0|0|0|0", "waiting|0|0|1|0", "pinned|1|0|0|0", "replied|0|2|0|0", "old|0|1|0|0",
            ),
            runChats("t"),
        )
        assertEquals(listOf("theirs|0|0|0|0"), runChats("other"))
        assertEquals(emptyList(), runChats("missing"))
        val plan = db.run("EXPLAIN QUERY PLAN " + RUN_CHATS.replace(":taskId", "'t'") + ";")
        kotlin.test.assertTrue("index_conversations_runOfTaskId" in plan, plan)
    }

    @Test
    fun `RUN_CHATS_STILL_PRUNABLE keeps out what was touched since the list was read`() {
        migrate()
        fun run(id: String) = chat(id, "Scheduled: Inbox · $id") + "UPDATE conversations SET runOfTaskId = 't' WHERE id = '$id';"
        db.run(
            task("t", "Inbox") + run("plain") + run("pinned") + run("detached") + run("replied") + run("other") +
                "UPDATE conversations SET pinned = 1 WHERE id = 'pinned';" +
                "UPDATE conversations SET runOfTaskId = NULL WHERE id = 'detached';" +
                "UPDATE conversations SET runOfTaskId = 'x' WHERE id = 'other';" +
                "INSERT INTO messages (id, conversationId, role, partsJson, createdAt, format, rawPayload, searchText) VALUES " +
                "('u1', 'replied', 'USER', '[]', 1, NULL, NULL, 'prompt'), ('u2', 'replied', 'USER', '[]', 2, NULL, NULL, 'thanks'), " +
                "('u3', 'plain', 'USER', '[]', 1, NULL, NULL, 'prompt');",
        )
        val ids = listOf("plain", "pinned", "detached", "replied", "other", "missing").joinToString(", ") { "'$it'" }
        assertEquals(listOf("plain"), db.rows(RUN_CHATS_STILL_PRUNABLE.replace(":taskId", "'t'").replace(":ids", ids) + ";"))
    }

    private fun runOfTask(id: String, at: Long = 1, task: String = "t") =
        chat(id, "Scheduled: Inbox · $id", createdAt = at) + "UPDATE conversations SET runOfTaskId = '$task' WHERE id = '$id';"

    private fun proposalIn(id: String, chat: String, status: String, dismissed: Int = 0) =
        "INSERT INTO proposals (id, conversationId, taskId, source, callId, toolName, argumentsJson, summary, reason, flags, taintSources, previewJson, " +
            "createdAt, expiresAt, status, dismissed) VALUES ('$id', '$chat', 't', 'Inbox', 'call-$id', 'email_send', '{}', 's', NULL, '', '', NULL, 1, 9, '$status', $dismissed);"

    @Test
    fun `a task's last result is kept in RUN_CHATS and out of RUN_CHATS_STILL_PRUNABLE, whichever task's it is`() {
        migrate()
        db.run(
            task("t", "Inbox") + task("other", "Other") + runOfTask("news", 1) + runOfTask("quiet", 2) + runOfTask("theirs", 3) +
                "UPDATE scheduled_tasks SET lastConversationId = 'news' WHERE id = 't';" +
                "UPDATE scheduled_tasks SET lastConversationId = 'theirs' WHERE id = 'other';",
        )
        // Flags: pinned, userMessages, waiting, inFlight. The pointed-at chat is never deleted but counts (inFlight).
        assertEquals(listOf("theirs|0|0|0|1", "quiet|0|0|0|0", "news|0|0|0|1"), runChats("t"))
        val ids = listOf("news", "quiet", "theirs").joinToString(", ") { "'$it'" }
        assertEquals(listOf("quiet"), db.rows(RUN_CHATS_STILL_PRUNABLE.replace(":taskId", "'t'").replace(":ids", ids) + ";"))
    }

    @Test
    fun `RUN_CHATS counts every proposal Needs you shows as waiting, and only those`() {
        migrate()
        val statuses = listOf("PENDING", "RUNNING", "FAILED", "INTERRUPTED", "STALE", "DONE", "DECLINED")
        db.run(
            task("t", "Inbox") + statuses.mapIndexed { i, s -> runOfTask("c-$s", at = i + 1L) + proposalIn("p-$s", "c-$s", s) }.joinToString("") +
                runOfTask("c-dismissed", at = 10) + proposalIn("p-d", "c-dismissed", "FAILED", dismissed = 1),
        )
        val waiting = runChats("t").filter { it.split("|")[3] == "1" }.map { it.substringBefore("|") }
        assertEquals(listOf("c-STALE", "c-INTERRUPTED", "c-FAILED", "c-RUNNING", "c-PENDING"), waiting)
        val ids = (statuses.map { "c-$it" } + "c-dismissed").joinToString(", ") { "'$it'" }
        assertEquals(
            listOf("c-DONE", "c-DECLINED", "c-dismissed").sorted(),
            db.rows(RUN_CHATS_STILL_PRUNABLE.replace(":taskId", "'t'").replace(":ids", ids) + ";").sorted(),
        )
    }

    companion object {
        val MIGRATE_24_25 = RunRetentionMigration.STATEMENTS.joinToString(";\n", postfix = ";")
    }
}

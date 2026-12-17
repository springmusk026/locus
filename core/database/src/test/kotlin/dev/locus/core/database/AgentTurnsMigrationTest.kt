package dev.locus.core.database

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/**
 * The v22 → v23 migration: `task_runs` gains a coding agent's turn key and the cost it reported
 * (docs/design/external-agents.md, "After a turn"). Existing task records keep their data, with the new
 * columns empty.
 */
class AgentTurnsMigrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(22).createAll())
    }

    /** What Room runs to go from 22 to 23 (see the generated LocusDatabase_AutoMigration_22_23_Impl). */
    private fun migrate() = db.run(MIGRATE_22_23)

    private val shape = "SELECT name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('task_runs');"

    @Test
    fun `existing task records keep their data`() {
        db.run(
            "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt) VALUES ('c', 'Chat', 'p', '', 1, 2);" +
                "INSERT INTO task_runs (id, conversationId, startedAt, endedAt, outcome, detail) VALUES ('t', 'c', 3, 4, 'done', NULL);",
        )
        migrate()
        assertEquals(listOf("t|c|3|4|done||||"), db.rows("SELECT id, conversationId, startedAt, endedAt, outcome, detail, turnKey, cost, currency FROM task_runs;"))
    }

    @Test
    fun `the schema matches a fresh v23 database`() {
        migrate()
        val fresh = Sqlite3(tmp.newFile("fresh.db")).apply { run(ExportedSchema(23).createAll()) }
        assertEquals(fresh.run(shape), db.run(shape))
    }

    @Test
    fun `an agent's spend sums its turns by currency, from the period's start`() {
        migrate()
        db.run(
            "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt, hidden, agentType) VALUES ('a', 'A', NULL, '', 1, 2, 1, 'external-agent');" +
                "INSERT INTO external_agent_chats VALUES ('a', 'claude-acp', NULL, '/workspace', NULL, '{}', 1, 2);" +
                "INSERT INTO task_runs (id, conversationId, startedAt, endedAt, outcome, turnKey, cost, currency) VALUES " +
                "('1', 'a', 10, 11, 'done', 'u0', 0.25, 'USD'), ('2', 'a', 20, 21, 'done', 'u2', 0.5, 'USD'), " +
                "('3', 'a', 30, 31, 'done', 'u4', NULL, NULL), ('4', 'a', 5, 6, 'done', 'u6', 9.0, 'USD');",
        )
        assertEquals(listOf("claude-acp|USD|0.75|2"), db.rows(AGENT_SPEND.replace(":from", "10")))
    }

    private companion object {
        const val MIGRATE_22_23 =
            "ALTER TABLE `task_runs` ADD COLUMN `turnKey` TEXT;" +
                "ALTER TABLE `task_runs` ADD COLUMN `cost` REAL;" +
                "ALTER TABLE `task_runs` ADD COLUMN `currency` TEXT;"

        /** TaskRunDao.observeAgentSpend's query. */
        const val AGENT_SPEND =
            "SELECT e.agentId AS agentId, r.currency AS currency, SUM(r.cost) AS cost, COUNT(*) AS turns FROM task_runs r " +
                "JOIN external_agent_chats e ON e.conversationId = r.conversationId " +
                "WHERE r.cost IS NOT NULL AND r.startedAt >= :from GROUP BY e.agentId, r.currency ORDER BY cost DESC;"
    }
}

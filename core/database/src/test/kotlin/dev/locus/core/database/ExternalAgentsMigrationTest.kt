package dev.locus.core.database

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/**
 * The v21 → v22 migration: the `external_agent_chats` table for chats with an external agent
 * (docs/design/external-agents.md). Existing data is untouched; a chat's row goes when the chat does, and
 * an external chat (hidden, like a temporary one) isn't taken for a temporary chat.
 */
class ExternalAgentsMigrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(21).createAll())
    }

    /** What Room runs to go from 21 to 22 (see the generated LocusDatabase_AutoMigration_21_22_Impl). */
    private fun migrate() = db.run(MIGRATE_21_22)

    private fun chat(id: String, hidden: Int, type: String? = null) =
        "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt, hidden, agentType) " +
            "VALUES ('$id', 'Chat $id', NULL, '', 1, 2, $hidden, ${type?.let { "'$it'" } ?: "NULL"});"

    @Test
    fun `existing chats keep their data`() {
        db.run(chat("a", 0) + chat("b", 1))
        val columns = "SELECT * FROM conversations ORDER BY id;"
        val before = db.run(columns)
        migrate()
        assertEquals(before, db.run(columns))
        assertEquals("0", db.run("SELECT COUNT(*) FROM external_agent_chats;").trim())
    }

    @Test
    fun `the schema matches a fresh v22 database`() {
        migrate()
        val fresh = Sqlite3(tmp.newFile("fresh.db")).apply { run(ExportedSchema(22).createAll()) }
        val shape = "SELECT name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('external_agent_chats');"
        assertEquals(fresh.run(shape), db.run(shape))
        val keys = "SELECT \"table\", \"from\", \"to\", on_delete FROM pragma_foreign_key_list('external_agent_chats');"
        assertEquals(fresh.run(keys), db.run(keys))
        assertEquals(listOf("conversations|conversationId|id|CASCADE"), db.rows(keys))
    }

    @Test
    fun `an external chat goes with its conversation and isn't temporary`() {
        migrate()
        db.run(
            "PRAGMA foreign_keys = ON;" + chat("tmp", 1) + chat("ext", 1, "external-agent") +
                "INSERT INTO external_agent_chats VALUES ('ext', 'claude-acp', NULL, '/workspace', NULL, '{}', 1, 2);",
        )
        assertEquals(listOf("tmp"), db.rows(TEMPORARY_CHATS))
        db.run("PRAGMA foreign_keys = ON; DELETE FROM conversations WHERE id = 'ext';")
        assertEquals("0", db.run("SELECT COUNT(*) FROM external_agent_chats;").trim())
    }

    companion object {
        const val MIGRATE_21_22 =
            "CREATE TABLE IF NOT EXISTS `external_agent_chats` (`conversationId` TEXT NOT NULL, `agentId` TEXT NOT NULL, `hostId` TEXT, " +
                "`cwd` TEXT NOT NULL, `acpSessionId` TEXT, `transcript` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`conversationId`), FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE );"

        /** ConversationDao.temporaryChats's query. */
        const val TEMPORARY_CHATS =
            "SELECT id FROM conversations WHERE hidden = 1 AND parentConversationId IS NULL " +
                "AND NOT EXISTS (SELECT 1 FROM external_agent_chats e WHERE e.conversationId = conversations.id) ORDER BY id;"
    }
}

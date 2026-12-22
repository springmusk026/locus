package dev.locus.core.database

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/**
 * [MESSAGES_MENTIONING] on a real SQLite: the messages, in any chat, whose parts hold a connector-pictures folder's
 * path exactly. `_` and `%` in it are plain characters (instr, not LIKE).
 */
class MessagesMentioningSqlTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(24).createAll())
        for (chat in listOf("fork", "other")) {
            db.run("INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt) VALUES ('$chat', 'Chat', NULL, '', 1, 2);")
        }
    }

    private fun message(chat: String, id: String, parts: String) =
        db.run("INSERT INTO messages (id, conversationId, role, partsJson, createdAt) VALUES ('$id', '$chat', 'TOOL', '$parts', 1);")

    @Test
    fun `only messages naming the folder, from any chat`() {
        message("fork", "m1", """[{"path":"/data/user/0/dev.locus/files/connector-images/chat_1/ab.png"}]""")
        message("other", "m2", """[{"path":"/files/connector-images/chatX1/cd.png"}]""")
        message("other", "m3", """[{"text":"no pictures"}]""")
        val sql = MESSAGES_MENTIONING.replace(":fragment", "'connector-images/chat_1/'")
        assertEquals(listOf("""[{"path":"/data/user/0/dev.locus/files/connector-images/chat_1/ab.png"}]"""), db.rows("$sql;"))
    }
}

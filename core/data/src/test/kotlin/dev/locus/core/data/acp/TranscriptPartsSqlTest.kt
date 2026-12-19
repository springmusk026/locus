package dev.locus.core.data.acp

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.locus.core.database.EXTERNAL_TRANSCRIPT_BYTES
import dev.locus.core.database.EXTERNAL_TRANSCRIPT_PART
import dev.locus.core.database.TRANSCRIPT_PART_BYTES
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The SQL that reads a large agent-chat transcript in parts ([dev.locus.core.database.ExternalAgentChatDao.load]), on
 * the bundled SQLite the app ships: sizes and parts in bytes, so the parts put back together are the text stored,
 * even where a part ends inside a character.
 */
class TranscriptPartsSqlTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun SQLiteConnection.bytes(id: String): Long? = prepare(EXTERNAL_TRANSCRIPT_BYTES.replace(":id", "?")).use { s ->
        s.bindText(1, id)
        if (s.step() && !s.isNull(0)) s.getLong(0) else null
    }

    private fun SQLiteConnection.part(id: String, start: Long, count: Int): ByteArray = prepare(EXTERNAL_TRANSCRIPT_PART.replace(":start", "?").replace(":count", "?").replace(":id", "?")).use { s ->
        s.bindLong(1, start)
        s.bindLong(2, count.toLong())
        s.bindText(3, id)
        check(s.step())
        s.getBlob(0)
    }

    @Test
    fun `a transcript over the CursorWindow comes back whole from its parts`() {
        val db = BundledSQLiteDriver().open(tmp.newFile("chats.db").path)
        db.execSQL("CREATE TABLE external_agent_chats (conversationId TEXT NOT NULL PRIMARY KEY, transcript TEXT NOT NULL)")
        // ASCII, two-, three- and four-byte characters, so parts end inside characters.
        val text = buildString { repeat(160_000) { append("ab é 菜 \uD83D\uDE00 ") } }
        db.prepare("INSERT INTO external_agent_chats VALUES ('big', ?)").use { it.bindText(1, text); it.step() }

        val size = assertNotNull(db.bytes("big"))
        assertEquals(text.toByteArray().size.toLong(), size)
        assertTrue(size > 2L * 1024 * 1024)
        val out = ByteArrayOutputStream()
        var start = 1L
        while (start <= size) {
            val part = db.part("big", start, TRANSCRIPT_PART_BYTES)
            assertTrue(part.size <= TRANSCRIPT_PART_BYTES)
            out.write(part)
            start += part.size
        }
        assertEquals(text, out.toByteArray().decodeToString())
        assertNull(db.bytes("gone"))
        db.close()
    }
}

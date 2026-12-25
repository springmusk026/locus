package dev.locus.core.data.acp

import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Queued messages kept across a restart: paths, never bytes; one file per chat, gone once the queue is empty. */
class ExternalQueueStoreTest {
    private val dir = Files.createTempDirectory("external-queue").toFile()
    private val chat = "0b8f7c52-1d1e-4d55-9a57-2f7f3f5b9e10"

    @Test
    fun `a saved queue comes back in order with its file links, and inline pictures are left out`() = runTest {
        val store = ExternalQueueStore(dir)
        val link = AcpPromptBlock.Link("file:///workspace/app/a.kt", "a.kt", "text/x-kotlin", 12)
        val picture = AcpPromptBlock.Image("AAAA", "image/png")
        val queue = listOf(
            ExternalQueued(
                "q1", "look at this", 5,
                blocks = listOf(link, picture),
                attachments = listOf(
                    ExternalAttachment("a.kt", "/workspace/app/a.kt", "text/x-kotlin", image = false),
                    ExternalAttachment("shot.png", "/data/shot.png", "image/png", image = true),
                ),
                preface = "[Locus: note]",
            ),
            ExternalQueued("q2", "then this", 6, blocks = listOf(AcpPromptBlock.Resource("file:///workspace/app/b.md", "# B", "text/markdown"))),
            // Only an inline picture: nothing left to send after a restart, so it doesn't come back as an empty message.
            ExternalQueued("q3", "", 7, blocks = listOf(picture), attachments = listOf(ExternalAttachment("shot.png", "/data/shot.png", "image/png", image = true))),
        )
        store.save(chat, queue)
        val text = dir.listFiles()!!.single().readText()
        assertFalse("AAAA" in text, "no bytes on disk")
        assertFalse("# B" in text, "no file contents on disk")

        val back = ExternalQueueStore(dir).load(chat)
        assertEquals(listOf("q1", "q2"), back.map { it.id })
        assertEquals(listOf(link), back[0].blocks)
        assertEquals(listOf("a.kt"), back[0].attachments.map { it.name })
        assertEquals("[Locus: note]", back[0].preface)
        assertEquals(listOf(AcpPromptBlock.Link("file:///workspace/app/b.md", "b.md", "text/markdown")), back[1].blocks)
        assertTrue(back.all { it.steer == ExternalQueued.Steer.LOCAL })
    }

    @Test
    fun `an empty queue removes the file, and odd ids never become paths`() = runTest {
        val store = ExternalQueueStore(dir)
        store.save(chat, listOf(ExternalQueued("q1", "hi", 0)))
        store.save(chat, emptyList())
        assertTrue(dir.listFiles()!!.isEmpty())
        store.save("../escape", listOf(ExternalQueued("q1", "hi", 0)))
        assertTrue(dir.listFiles()!!.isEmpty())
        assertEquals(emptyList(), store.load("missing"))
    }

    @Test
    fun `a deleted chat's queue goes with the temporary file beside it, and another chat's stays`() = runTest {
        val store = ExternalQueueStore(dir)
        store.save(chat, listOf(ExternalQueued("q1", "hi", 0)))
        store.save("other", listOf(ExternalQueued("q2", "hello", 0)))
        for (name in listOf("$chat.json.tmp", "$chat.json.corrupt", "other.json.tmp")) File(dir, name).writeText("unsent")
        assertTrue(store.forget(chat))
        assertEquals(setOf("other.json", "other.json.tmp"), dir.list()!!.toSet())
        assertTrue(store.forget(chat), "nothing left to delete")
        assertTrue(store.forget("../other"), "never outside its folder")
    }
}

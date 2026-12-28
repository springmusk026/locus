package dev.locus.core.data.agent

import dev.locus.core.agent.tools.PreparedImage
import dev.locus.core.data.mcp.McpPictures
import dev.locus.core.data.mcp.PictureDecoder
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReplyPictures
import dev.locus.core.model.Role
import dev.locus.core.model.ToolExtra
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestDisk
import dev.locus.core.testing.TestProcess
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pictures a chat's model returns in its reply (docs/design/reply-pictures.md), through the real adapters, agent loop,
 * runner and database, for each of the three formats that have them. The provider is a fake stream.
 */
class ReplyPicturesRunTest {
    private val folders = mutableListOf<File>()
    private val processes = mutableListOf<TestProcess>()

    @After
    fun cleanUp() {
        processes.forEach { if (it.steps.alive) folders += it.end().root }
        processes.forEach { it.close() }
        folders.forEach { it.deleteRecursively() }
    }

    /** How a format sends text and pictures, in the shape its documentation gives. */
    private enum class Shape(val format: ApiFormat, val model: String) {
        GEMINI(ApiFormat.GEMINI, "gemini-3.1-flash-image") {
            override fun text(text: String) = event("""{"candidates":[{"content":{"role":"model","parts":[{"text":"$text"}]}}]}""")
            override fun picture(base64: String, n: Int) =
                event("""{"candidates":[{"content":{"role":"model","parts":[{"inlineData":{"mimeType":"image/png","data":"$base64"},"thoughtSignature":"c2ln"}]}}]}""")
            override fun end(pictures: List<String>) = event("""{"candidates":[{"content":{"role":"model","parts":[]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":1290}}""")
        },
        CHAT(ApiFormat.OPENAI_CHAT, "image-model") {
            override fun text(text: String) = event("""{"choices":[{"delta":{"content":"$text"}}]}""")
            override fun picture(base64: String, n: Int) =
                event("""{"choices":[{"delta":{"images":[{"type":"image_url","image_url":{"url":"data:image/png;base64,$base64"}}]}}]}""")
            override fun end(pictures: List<String>) = event("""{"choices":[{"delta":{},"finish_reason":"stop"}]}""") + event("[DONE]")
        },
        RESPONSES(ApiFormat.OPENAI_RESPONSES, "image-model") {
            private fun item(base64: String, n: Int) = """{"id":"ig_$n","type":"image_generation_call","status":"completed","result":"$base64"}"""
            override fun text(text: String) = event("""{"type":"response.output_text.delta","delta":"$text"}""") +
                event("""{"type":"response.output_item.done","item":{"id":"msg_1","type":"message","role":"assistant","content":[{"type":"output_text","text":"$text"}]}}""")
            override fun picture(base64: String, n: Int) = event("""{"type":"response.output_item.done","item":${item(base64, n)}}""")
            override fun end(pictures: List<String>) = event("""{"type":"response.completed","response":{"status":"completed","output":[]}}""")
        }, ;

        abstract fun text(text: String): String
        abstract fun picture(base64: String, n: Int): String
        abstract fun end(pictures: List<String>): String

        fun event(data: String) = "data: $data\n\n"

        /** A whole reply: [text] when there is some, then [pictures]. */
        fun reply(text: String?, vararg pictures: ByteArray): String = replyOf(text, pictures.map { Base64.getEncoder().encodeToString(it) })
        fun replyOf(text: String?, pictures: List<String>): String =
            text?.let(::text).orEmpty() + pictures.mapIndexed { i, p -> picture(p, i + 1) }.joinToString("") + end(pictures)
    }

    /** Text and pictures arrive, then the stream says nothing more. */
    private class Hanging(val body: String)

    private inner class App(test: TestScope, val shape: Shape, disk: TestDisk) {
        val process = TestProcess(disk, test.testScheduler).also { processes += it }
        val graph = process.graph
        val answers = ArrayDeque<Any>()
        val asked = CopyOnWriteArrayList<String>()

        init {
            graph.pictureDecoder = decoder
            graph.http = { request ->
                asked += (request.body as TextContent).text
                val sse = headersOf(HttpHeaders.ContentType, "text/event-stream")
                when (val next = answers.removeFirst()) {
                    is Hanging -> respond(ByteChannel().apply { writeStringUtf8(next.body); flush() }, HttpStatusCode.OK, sse)
                    else -> respond(next as String, HttpStatusCode.OK, sse)
                }
            }
        }

        suspend fun chat(): String = withContext(process.scope.coroutineContext) { graph.conversations.create(PROVIDER).id }.also {
            graph.runner
            delay(100)
        }

        /** Sends [text] and waits for the run to end. */
        suspend fun ask(chat: String, text: String): RunState {
            graph.runner.send(chat, text)
            return over(chat)
        }

        suspend fun over(chat: String): RunState {
            delay(1_000)
            graph.runner.states.first { it[chat]?.running != true }
            delay(1_000)
            return graph.runner.states.value[chat] ?: RunState()
        }

        suspend fun replies(chat: String): List<Message> = graph.conversations.history(chat).filter { it.role == Role.ASSISTANT }

        val folder get() = File(graph.context.filesDir, "connector-images")
        fun files() = folder.walkTopDown().filter { it.isFile }.toList()
    }

    /** Runs [body] once per format; the message of a failure names it. */
    private fun each(body: suspend App.() -> Unit) = Shape.entries.forEach { shape ->
        runCatching {
            runTest {
                val provider = ProviderConfig(PROVIDER, "Fake", shape.format, "https://llm.test/v1", shape.model, requiresKey = false, contextWindow = 100_000)
                val settings = AppSettings(providers = listOf(provider), defaultProviderId = PROVIDER, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false)
                App(this, shape, TestDisk(Files.createTempDirectory("locus-reply-pictures").toFile().also { folders += it }, settings)).body()
            }
        }.onFailure { throw AssertionError("$shape: ${it.message}", it) }
    }

    private fun List<ToolExtra>.kept() = map { (it as ToolExtra.Picture).image }

    @Test
    fun `a picture is kept whole with the AI mark, shown with its text, and never sent back`() = each {
        val chat = chat()
        val cat = png(300, 200)
        answers += shape.reply("Here is a cat.", cat)
        answers += shape.reply("You're welcome.")
        val state = ask(chat, "Draw a cat")
        assertNull(state.error)

        val reply = replies(chat).single()
        assertEquals("Here is a cat.", reply.text)
        val image = reply.replyPictures.kept().single()
        assertEquals(listOf("image-1.png", "image/png", 300, 200), listOf(image.name, image.mimeType, image.width, image.height))
        val file = File(image.path)
        assertEquals(File(folder, chat), file.parentFile)
        assertEquals(file.length(), image.sizeBytes)
        val bytes = file.readBytes()
        assertTrue("trainedAlgorithmicMedia" in String(bytes, Charsets.ISO_8859_1))
        // Still the same picture: every pixel, at its own size.
        assertContentEquals(pixels(cat), pixels(bytes))

        val data = Base64.getEncoder().encodeToString(cat)
        assertFalse(data in reply.rawPayload.orEmpty(), "its data isn't kept in the message")
        ask(chat, "Thanks")
        assertEquals(2, asked.size)
        assertFalse(data in asked[1] || file.name in asked[1])
        assertEquals(1, Regex.fromLiteral(ReplyPictures.NOTE).findAll(asked[1]).count(), asked[1])
        assertTrue("Here is a cat." in asked[1])
    }

    @Test
    fun `a picture without a word is a reply, asked for once`() = each {
        val chat = chat()
        answers += shape.reply(null, png(20, 10))
        val state = ask(chat, "Draw a cat")
        assertEquals(1, asked.size, "an empty reply would be asked for, and paid for, again")
        assertNull(state.error)
        assertEquals(1, replies(chat).single().replyPictures.kept().size)
        assertTrue(replies(chat).single().hasReply)

        // Where only words go (a scheduled task's result), it isn't "no answer".
        answers += shape.reply(null, png(21, 10))
        val run = withContext(process.scope.coroutineContext) { graph.runner.runInBackground(graph.conversations.create(PROVIDER).id, "Draw a dog") }
        assertEquals(ReplyPictures.ONLY, run.text)
        answers += shape.replyOf(null, listOf("not base64"))
        val refused = withContext(process.scope.coroutineContext) { graph.runner.runInBackground(graph.conversations.create(PROVIDER).id, "Draw a bird") }
        assertEquals(ReplyPictures.ONLY_NOT_SHOWN, refused.text)
        repeat(2) { asked.removeLast() }

        // The next request is one the format takes: the turn says something.
        answers += shape.reply("Fine.")
        assertNull(ask(chat, "And?").error)
        assertTrue(ReplyPictures.NOTE in asked[1])
    }

    @Test
    fun `several pictures, one of them twice and one past the most kept`() = each {
        val chat = chat()
        val many = (1..ReplyPictures.MAX + 1).map { png(10 + it, 10) }
        answers += shape.reply("All of them", *(many.take(1) + many).toTypedArray())
        ask(chat, "Draw cats")
        val pictures = replies(chat).single().replyPictures
        assertEquals((1..ReplyPictures.MAX).map { "image-$it.png" }, pictures.dropLast(1).kept().map { it.name })
        assertEquals(ToolExtra.PictureNotShown(NotShownReason.TOO_MANY), pictures.last())
        assertEquals(ReplyPictures.MAX, files().size)
    }

    @Test
    fun `one too large, broken data and a wrong type each say why, and nothing is written`() = each {
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".toByteArray()
        val html = "<!doctype html><script>alert(1)</script>".toByteArray()
        fun encoded(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
        val refused = listOf(
            "A".repeat(McpPictures.MAX_BASE64_CHARS + 4) to NotShownReason.TOO_LARGE,
            "not base64" to NotShownReason.BROKEN,
            encoded(png(30, 30).copyOf(40)) to NotShownReason.BROKEN,
            encoded(svg) to NotShownReason.UNSUPPORTED,
            encoded(html) to NotShownReason.UNSUPPORTED,
        )
        for ((data, reason) in refused) {
            val chat = chat()
            val before = asked.size
            answers += shape.replyOf(null, listOf(data))
            assertNull(ask(chat, "Draw a cat").error)
            assertEquals(listOf<ToolExtra>(ToolExtra.PictureNotShown(reason)), replies(chat).single().replyPictures)
            assertEquals(before + 1, asked.size, "$reason isn't asked for again")
            assertEquals(ReplyPictures.ONLY_NOT_SHOWN, ReplyPictures.inWords(replies(chat).single().replyPictures))
        }
        assertTrue(files().isEmpty())
    }

    @Test
    fun `stopped after a picture came, the picture and the words so far stay`() = each {
        val chat = chat()
        answers += Hanging(shape.text("Here is") + shape.picture(Base64.getEncoder().encodeToString(png(40, 40)), 1))
        graph.runner.send(chat, "Draw a cat")
        graph.runner.states.first { it[chat]?.streamingText == "Here is" }
        // The picture is being kept meanwhile.
        while (files().isEmpty()) delay(50)
        delay(500)
        graph.runner.cancel(chat)
        val state = over(chat)
        val reply = replies(chat).single()
        assertEquals("Here is", reply.text)
        assertTrue(File(reply.replyPictures.kept().single().path).isFile)
        // The words are in the chat now, not beside it as well.
        assertNull(state.half)

        // The chat goes on from there.
        answers += shape.reply("Sure.")
        assertNull(ask(chat, "Go on").error)
        assertEquals(listOf("Here is", "Sure."), replies(chat).map { it.text })
    }

    @Test
    fun `failed for good after a picture came, the picture and the words so far stay under the error`() = each {
        val chat = chat()
        // The body ends before the reply does, at every try.
        val cut = shape.text("Here is") + shape.picture(Base64.getEncoder().encodeToString(png(40, 40)), 1)
        repeat(10) { answers += cut }
        val state = ask(chat, "Draw a cat")
        assertTrue(state.error != null)
        val reply = replies(chat).single()
        assertEquals("Here is", reply.text)
        assertTrue(File(reply.replyPictures.kept().single().path).isFile)
        assertNull(state.half)

        answers.clear()
        answers += shape.reply("Sure.")
        assertNull(ask(chat, "Go on").error)
        assertEquals(listOf("Here is", "Sure."), replies(chat).map { it.text })
    }

    @Test
    fun `stopped before a picture came, the words stay a half-written reply`() = each {
        val chat = chat()
        answers += Hanging(shape.text("Here is"))
        graph.runner.send(chat, "Draw a cat")
        graph.runner.states.first { it[chat]?.streamingText == "Here is" }
        graph.runner.cancel(chat)
        assertEquals("Here is", over(chat).half?.text)
        assertTrue(replies(chat).isEmpty())
    }

    @Test
    fun `deleting the chat removes its pictures, and a fork keeps them until it goes`() = each {
        val chat = chat()
        answers += shape.reply("One", png(12, 12))
        ask(chat, "Draw a cat")
        val other = chat()
        answers += shape.reply("Two", png(13, 13))
        ask(other, "Draw a dog")
        assertEquals(2, files().size)

        val fork = graph.conversations.fork(chat, replies(chat).single().id, inclusive = true)!!
        graph.conversations.delete(chat)
        graph.connectorImages.awaitSweeps()
        assertEquals(2, files().size, "the fork still shows it")
        graph.conversations.delete(fork.id)
        graph.connectorImages.awaitSweeps()
        assertEquals(listOf(other), files().map { it.parentFile.name })
    }

    private companion object {
        val PROVIDER = ScriptedProvider.config.id

        /** Decodes with the desktop's own reader; "prepares" as the picture's bytes, since what is kept of a PNG is its own. */
        val decoder = object : PictureDecoder {
            override fun size(bytes: ByteArray): Pair<Int, Int>? = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
                val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
                reader.input = input
                runCatching { reader.getWidth(0) to reader.getHeight(0) }.getOrNull()
            }

            override fun prepare(bytes: ByteArray, mimeType: String): PreparedImage {
                val image = checkNotNull(ImageIO.read(ByteArrayInputStream(bytes)))
                return PreparedImage(ByteArray(1), "image/jpeg", 1, 1, image.width, image.height)
            }
        }

        fun png(w: Int, h: Int): ByteArray {
            val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            for (x in 0 until w) for (y in 0 until h) image.setRGB(x, y, x * 31 + y * 7)
            return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        }

        fun pixels(png: ByteArray): IntArray = ImageIO.read(ByteArrayInputStream(png)).let { it.getRGB(0, 0, it.width, it.height, null, 0, it.width) }
    }
}

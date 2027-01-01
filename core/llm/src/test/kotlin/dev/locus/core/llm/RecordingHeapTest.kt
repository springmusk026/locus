package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AudioInfo
import dev.locus.core.model.AudioType
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The largest recording a request takes goes out in a Java process of its own with [HEAP_MB] MB: a quarter of the 256 MB a
 * large app gets at the least on a phone, where a long chat may be open beside it (`LongChatHeapTest`). As one text in the
 * request's JSON it doesn't fit (docs/design/audio-files.md, "Memory").
 */
class RecordingHeapTest {
    @Test
    fun `the largest recording is sent within a small heap, by every format that takes sound`() {
        val options = ManagementFactory.getRuntimeMXBean().inputArguments.filterNot { arg -> NOT_PASSED.any(arg::startsWith) }
        val out = File.createTempFile("recording-heap", ".log")
        try {
            val java = listOf(File(System.getProperty("java.home"), "bin/java").path, "-Xmx${HEAP_MB}m")
            val child = ProcessBuilder(java + options + RecordingSender::class.java.name)
                .apply { environment()["CLASSPATH"] = System.getProperty("java.class.path") }
                .redirectErrorStream(true).redirectOutput(out).start()
            try {
                assertTrue(child.waitFor(MINUTES, TimeUnit.MINUTES), "not done after $MINUTES minutes")
            } finally {
                child.destroyForcibly()
            }
            assertEquals(0, child.exitValue(), out.readText().take(SHOWN))
            assertEquals(3, out.readLines().count { it.startsWith("Sent") }, out.readText().take(SHOWN))
        } finally {
            out.delete()
        }
    }

    private companion object {
        const val HEAP_MB = 64
        const val MINUTES = 2L
        const val SHOWN = 6_000
        val NOT_PASSED = listOf("-Xmx", "-Xms", "-javaagent", "-agentlib")
    }
}

/** What the test's own process runs: one request with a recording of the full size to each kind of API, its body read as a server does. */
internal object RecordingSender {
    private val configs = listOf(
        ProviderConfig("g", "Gemini", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-3-pro"),
        ProviderConfig("r", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6.3-astra"),
        ProviderConfig("o", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "google/gemini-3-pro"),
    )

    @JvmStatic
    fun main(args: Array<String>) {
        val file = File.createTempFile("lecture", ".mp3")
        try {
            file.outputStream().use { to -> repeat(MIB_PARTS) { to.write(Random.nextBytes((AudioInput.MAX_BYTES / MIB_PARTS).toInt())) } }
            val recording = Part.Attachment("lecture.mp3", "audio/mpeg", file.path, "inbox/lecture.mp3", file.length(), audio = AudioInfo(AudioType.MP3, 600_000))
            val request = ChatRequest("", listOf(Message("u", "c", Role.USER, listOf(recording, Part.Text("sum it up")), 0)), emptyList())
            for (config in configs) {
                val sent = send(config, request)
                check(sent > file.length() * 4 / 3) { "${config.name}: only $sent bytes sent" }
                println("Sent $sent bytes to ${config.name}")
            }
        } finally {
            file.delete()
        }
    }

    /** The size of the body [config]'s API gets for [request]; it answers with an error, which isn't about the sound. */
    private fun send(config: ProviderConfig, request: ChatRequest): Long = runBlocking {
        var size = 0L
        val http = HttpClient(
            MockEngine { sent ->
                size = read(sent.body)
                respondError(HttpStatusCode.Unauthorized)
            },
        )
        try {
            ChatModels.create(http, config, "k").stream(request).collect {}
        } catch (_: LlmException) {
            // The 401.
        }
        size
    }

    /** Reads [body] as a connection does, a piece at a time; returns its size. */
    private suspend fun read(body: OutgoingContent): Long = when (body) {
        is OutgoingContent.ByteArrayContent -> body.bytes().size.toLong()
        is OutgoingContent.WriteChannelContent -> coroutineScope {
            val channel = ByteChannel()
            launch {
                body.writeTo(channel)
                channel.flushAndClose()
            }
            val part = ByteArray(PART)
            var size = 0L
            while (true) size += channel.readAvailable(part, 0, part.size).takeIf { it >= 0 } ?: break
            size
        }
        else -> 0
    }

    private const val MIB_PARTS = 14
    private const val PART = 64 * 1024
}

package dev.locus.feature.chat

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.speech.OwnVoiceSpeech
import dev.locus.core.data.speech.SpeechPlayer
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.VoiceSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A very long chat is opened and its last reply read aloud by a voice of the user's own, whose sound comes in large pieces.
 *
 * As an ordinary test it does that with a short chat. With `LOCUS_SMALL_HEAP=256`, as the pre-release check `small-heap`
 * sets it, it does it with [VERY_LONG] messages in a Java process of its own that may use 256 MB, the least a large app
 * gets on a phone: it ends with OutOfMemoryError when that isn't enough. The stored chat is in that memory too, where a
 * phone has it on disk, and so is Robolectric: what passes here has room on a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LongChatHeapTest {
    @get:Rule val main = MainDispatcherRule()

    @Test
    fun `a very long chat opens and is read aloud within the heap`() {
        val inside = System.getProperty(MESSAGES)?.toInt()
        val heap = System.getenv("LOCUS_SMALL_HEAP")?.toInt()
        when {
            inside != null -> openAndRead(inside)
            heap != null -> inProcessOfItsOwn(heap)
            else -> openAndRead(SHORT)
        }
    }

    private fun openAndRead(messages: Int) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val g = TestGraph(scope)
            val chat = g.importChat(ChatImportSource.CHATGPT, "long", "A very long chat", List(messages) { text(it) })
            val vm = main.own(
                ChatViewModel(chat, g.conversations, g.settingsRepository, g.directory, g.runner, g.browser, g.workspaceRepository, g.library, g.workspace, g.onDevice, g.sentRequests, g.sideQuestions, g.changes, g.compute, g.receipts),
            )
            val shown = scope.launch { vm.uiState.collect {} }
            withTimeout(LIMIT_MS) { vm.uiState.first { it.items.size >= messages } }

            assertTrue(readAloud(g, scope, chat, text(messages - 1)) >= PIECES, "the reading ended early")
            assertEquals(messages, vm.uiState.value.items.size)
            shown.cancel()
            println("Long chat: $messages messages opened and read aloud, in ${Runtime.getRuntime().maxMemory() / MIB} MB")
        } finally {
            scope.cancel()
        }
    }

    /** Reads [reply] until [PIECES] pieces were played; returns how many were. */
    private suspend fun readAloud(g: TestGraph, scope: CoroutineScope, chat: String, reply: String): Int {
        val played = AtomicInteger()
        val player = object : SpeechPlayer {
            override suspend fun play(audio: ByteArray, rate: Float) {
                assertEquals(SOUND_BYTES, audio.size)
                played.incrementAndGet()
            }
        }
        val sound = "ID3".toByteArray().copyOf(SOUND_BYTES)
        g.http = { respond(sound) }
        g.settingsRepository.saveProvider(ProviderConfig("s", "Speech", ApiFormat.OPENAI_CHAT, "https://speech.test/v1", "m", requiresKey = false), null)
        val voice = VoiceSettings(own = OwnVoice(on = true, providerId = "s", model = "speech-1"))
        g.settingsRepository.setVoice { voice }
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, scope)
        val drafts = ChatDrafts(dir = null)
        val deletes = StagedChatDeletes(scope, g.conversations, g.runner, ChatDeleter(g.conversations, g.runner, g.browser, drafts, g.externalAgents, lock, io = g.io), drafts, g.externalAgents)
        val speech = OwnVoiceSpeech(g.settingsStore, g.access, g.providerClients, g.secrets)
        val vm = main.own(ReadAloudViewModel(ApplicationProvider.getApplicationContext<Context>(), g.conversations, { deletes }, lock, g.settingsRepository, speech, player))
        vm.reader.start(ReadingReply(chat, "last"), reply, voice)
        withTimeout(LIMIT_MS) { while (played.get() < PIECES) delay(POLL_MS) }
        return played.get()
    }

    /** This test again, in a Java process with this one's classpath and options but [heapMb] of memory. */
    private fun inProcessOfItsOwn(heapMb: Int) {
        val options = ManagementFactory.getRuntimeMXBean().inputArguments.filterNot { arg -> NOT_PASSED.any(arg::startsWith) }
        val out = File.createTempFile("long-chat", ".log")
        try {
            val java = listOf(File(System.getProperty("java.home"), "bin/java").path, "-Xmx${heapMb}m", "-D$MESSAGES=$VERY_LONG")
            val child = ProcessBuilder(java + options + listOf(JUnitCore::class.java.name, LongChatHeapTest::class.java.name))
                .apply { environment()["CLASSPATH"] = System.getProperty("java.class.path") }
                .redirectErrorStream(true).redirectOutput(out).start()
            try {
                assertTrue(child.waitFor(CHILD_MINUTES, TimeUnit.MINUTES), "not done after $CHILD_MINUTES minutes")
            } finally {
                child.destroyForcibly()
            }
            println(out.readLines().filter { it.startsWith("Long chat") }.joinToString("\n"))
            assertEquals(0, child.exitValue(), out.readText().take(SHOWN))
        } finally {
            out.delete()
        }
    }

    /** About 3,000 characters, different in each message, with the Markdown replies have. */
    private fun text(index: Int) = buildString {
        append("## Part $index\n\n")
        while (length < CHARS) append("In message $index the harbour opens at seven, **high water** is at noon, and `tide $length` says when to leave.\n\n")
    }

    private companion object {
        const val MESSAGES = "locus.longchat.messages"
        const val SHORT = 40
        const val VERY_LONG = 6_000
        const val CHARS = 3_000
        const val PIECES = 3

        /** Half a minute of uncompressed speech: 24 kHz, 16 bit. */
        const val SOUND_BYTES = 1_440_000
        const val MIB = 1_048_576L
        const val LIMIT_MS = 90_000L
        const val POLL_MS = 10L
        const val CHILD_MINUTES = 8L
        const val SHOWN = 6_000

        /** This process's own memory, its coverage agent, and debugging. */
        val NOT_PASSED = listOf("-Xmx", "-Xms", "-javaagent", "-agentlib")
    }
}

package dev.locus.feature.chat

import android.content.Context
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.speech.OwnVoiceSpeech
import dev.locus.core.data.speech.SpeechPlayer
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Conversation
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.VoiceSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.feature.chat.voice.MicTurn
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What ends a reading from outside the reader, and what the bar may call its chat. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReadAloudViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private class Phone(val graph: TestGraph, val lock: AppLock, val deletes: StagedChatDeletes, val vm: ReadAloudViewModel, val chat: String) {
        fun read(text: String = "Hello there.", voice: VoiceSettings = VoiceSettings()) {
            vm.reader.start(ReadingReply(chat, "r1"), text, voice)
        }
    }

    /** The speed of each piece the own voice began; [heard] ends one. */
    private val rates = CopyOnWriteArrayList<Float>()
    private val heard = Channel<Unit>()

    /** What [AppLock.start] follows; the class isn't on this module's compile classpath. */
    private val app: LifecycleRegistry
        get() = (Class.forName("androidx.lifecycle.ProcessLifecycleOwner").getMethod("get").invoke(null) as LifecycleOwner).lifecycle as LifecycleRegistry

    private suspend fun eventually(what: String, done: () -> Boolean) = withTimeoutOrNull(WAIT_MS) {
        while (true) {
            Snapshot.sendApplyNotifications()
            if (done()) break
            delay(POLL_MS)
        }
    } ?: error("never: $what")

    /** Gives what follows the reader time to act, when it shouldn't. */
    private suspend fun settled() = repeat(SETTLED) {
        Snapshot.sendApplyNotifications()
        delay(POLL_MS)
    }

    private fun test(block: suspend Phone.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val g = TestGraph(scope)
            val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, scope)
            val drafts = ChatDrafts(dir = null)
            val deletes = StagedChatDeletes(scope, g.conversations, g.runner, ChatDeleter(g.conversations, g.runner, g.browser, drafts, g.externalAgents, lock, io = g.io), drafts, g.externalAgents)
            val silent = object : SpeechPlayer {
                override suspend fun play(audio: ByteArray, rate: Float) {
                    rates += rate
                    heard.receive()
                }
            }
            val speech = OwnVoiceSpeech(g.settingsStore, g.access, g.providerClients, g.secrets)
            val vm = main.own(ReadAloudViewModel(ApplicationProvider.getApplicationContext<Context>(), g.conversations, { deletes }, lock, g.settingsRepository, speech, silent))
            val chat = g.conversations.create(ScriptedProvider.config.id).id
            g.conversations.rename(chat, "Trip plan")
            lock.start()
            app.handleLifecycleEvent(Lifecycle.Event.ON_START)
            lock.unlocked()
            Phone(g, lock, deletes, vm, chat).block()
        } finally {
            scope.cancel()
        }
    }

    private suspend fun Phone.reading() {
        read()
        eventually("the bar names it") { vm.chat.value?.chatId == chat }
        settled()
        assertNotNull(vm.reader.reading)
    }

    private suspend fun Phone.assertStops() {
        eventually("it stopped") { vm.reader.reading == null }
        eventually("the bar is gone") { vm.chat.value == null }
    }

    @Test
    fun `a chat that is deleted is no longer read`() = test {
        reading()
        assertEquals("Trip plan", vm.chat.value?.title)
        graph.conversations.delete(chat)
        assertStops()
    }

    @Test
    fun `nor is one whose delete can still be undone`() = test {
        reading()
        val listed = scopeCollecting()
        eventually("staged") { deletes.stage(listOf(chat), host = null).isNotEmpty() }
        assertStops()
        listed.cancel()
    }

    /** The chat list, which the staged deletes need to know what is listed. */
    private fun Phone.scopeCollecting() = CoroutineScope(Dispatchers.Default).also { it.launch { deletes.listed.collect {} } }

    @Test
    fun `locking the chat, or Locus, ends it`() = test {
        reading()
        lock.setChatLocked(chat, true)
        assertStops()

        lock.setChatLocked(chat, false)
        eventually("unlocked") { lock.status.value?.isLockedChat(chat) == false }
        lock.setEnabled(true)
        eventually("the lock is on") { lock.status.value?.enabled == true }
        reading()
        app.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        settled()
        assertNotNull(vm.reader.reading, "it goes on while Locus is away")
        app.handleLifecycleEvent(Lifecycle.Event.ON_START)
        assertStops()
    }

    @Test
    fun `an open locked chat can be read, unnamed, until its session ends`() = test {
        lock.setChatLocked(chat, true)
        eventually("locked") { lock.status.value?.isLockedChat(chat) == true }
        reading()
        assertNull(vm.chat.value?.title)
        app.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        app.handleLifecycleEvent(Lifecycle.Event.ON_START)
        assertStops()
    }

    @Test
    fun `dictation stops it`() = test {
        reading()
        MicTurn.take {}
        try {
            eventually("it stopped") { vm.reader.reading == null }
        } finally {
            MicTurn.release()
        }
    }

    @Test
    fun `the bar's speed is the one in Settings`() = test {
        vm.setSpeed(1.5f)
        eventually("saved") { vm.voice.value.rate == 1.5f }
        assertEquals(1.5f, graph.settingsRepository.current().voice.speechRate)
    }

    /** The own voice reads a long reply: one piece plays and the next is fetched. Returns how many were asked for. */
    private suspend fun Phone.ownVoiceReads(): () -> Int {
        val asked = AtomicInteger()
        graph.http = {
            if ("speech" in it.url.encodedPath) asked.incrementAndGet()
            respond("ID3 sound")
        }
        graph.settingsRepository.saveProvider(ProviderConfig("s", "Speech", ApiFormat.OPENAI_CHAT, "https://speech.test/v1", "m", requiresKey = false), null)
        graph.settingsRepository.setVoice { VoiceSettings(own = OwnVoice(on = true, providerId = "s", model = "speech-1")) }
        read(LONG, graph.settingsRepository.current().voice)
        eventually("it plays, and the next is fetched") { rates.size == 1 && asked.get() == 2 }
        settled()
        return asked::get
    }

    @Test
    fun `the own voice switched off in Settings gets nothing more`() = test {
        val asked = ownVoiceReads()
        graph.settingsRepository.setVoice { it.copy(own = it.own.copy(on = false)) }
        settled()
        heard.trySend(Unit)
        settled()
        assertEquals(2, asked())
        assertEquals(1, rates.size)
        assertNotNull(vm.reader.reading, "the phone's voice reads on")
    }

    @Test
    fun `nor does it once the chat moves to a model on this phone`() = test {
        val asked = ownVoiceReads()
        graph.settingsRepository.saveProvider(ProviderConfig("local", "This phone", ApiFormat.ON_DEVICE, "", "m", requiresKey = false), null)
        graph.conversations.setProvider(chat, "local")
        settled()
        heard.trySend(Unit)
        settled()
        assertEquals(2, asked())
        assertEquals(1, rates.size)
    }

    @Test
    fun `a speed set in the bar is the own voice's next piece's`() = test {
        ownVoiceReads()
        vm.setSpeed(1.5f)
        eventually("saved") { vm.voice.value.rate == 1.5f }
        settled()
        heard.send(Unit)
        eventually("the next piece") { rates.size == 2 }
        assertEquals(listOf(1f, 1.5f), rates)
    }

    @Test
    fun `a coding agent's replies have the plain setting, a chat on this phone's model never the own voice`() {
        val voice = VoiceSettings(own = OwnVoice(on = true, providerId = "s", model = "speech-1"))
        val phone = AppSettings(providers = listOf(ProviderConfig("local", "This phone", ApiFormat.ON_DEVICE, "", "m")), voice = voice)
        val chat = Conversation("c", "t", "local", "", 0, 0)
        assertEquals(VoiceSettings(), replyVoice(phone, chat))
        assertEquals(voice, replyVoice(phone, chat.copy(providerId = null, agentType = Conversation.EXTERNAL_AGENT, hidden = true)))
    }

    private companion object {
        const val POLL_MS = 5L
        const val SETTLED = 40
        const val WAIT_MS = 30_000L
        val LONG = "ABCD".map { it + "bcd ".repeat(36) + "ends." }.joinToString("\n\n")
    }
}

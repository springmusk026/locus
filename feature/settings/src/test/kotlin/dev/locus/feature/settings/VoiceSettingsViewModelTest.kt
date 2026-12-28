package dev.locus.feature.settings

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.RetirementNotices
import dev.locus.core.data.speech.OwnVoiceSpeech
import dev.locus.core.data.speech.SpeechPlayer
import dev.locus.core.llm.SpeechProblem
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Settings → Voice → "Play a sample": what each outcome shows, and that a change or leaving ends it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceSettingsViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val audio = shadowOf(context.getSystemService(AudioManager::class.java))

    private val provider = ProviderConfig("s", "Speech", ApiFormat.OPENAI_CHAT, "https://speech.example/v1", "m", requiresKey = false)
    private val playing = CompletableDeferred<Unit>()
    private val silenced = CompletableDeferred<Unit>()
    private var endless = false
    private val player = object : SpeechPlayer {
        override suspend fun play(audio: ByteArray, rate: Float) {
            if (!endless) return
            playing.complete(Unit)
            try { awaitCancellation() } finally { silenced.complete(Unit) }
        }
    }

    private fun test(block: suspend (TestGraph, VoiceSettingsViewModel) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val host = ViewModelHost()
        try {
            val g = TestGraph(scope)
            g.settingsRepository.saveProvider(provider, null)
            g.settingsRepository.setVoice { it.copy(own = OwnVoice(on = true, providerId = "s", model = "speech-1")) }
            g.http = { respond("ID3 sound") }
            block(g, host.add(VoiceSettingsViewModel(context, g.settingsRepository, OwnVoiceSpeech(g.settingsStore, g.access, g.providerClients, g.secrets), player, RetirementNotices(null) { Instant.parse("2026-12-25T00:00:00Z").toEpochMilli() })))
        } finally {
            host.clear()
            scope.cancel()
        }
    }

    private suspend fun VoiceSettingsViewModel.sampleWhen(done: (VoiceSample) -> Boolean) = withTimeout(30_000) { sample.first(done) }

    @Test
    fun `a sample that plays says so, and a refusal shows the provider's words`() = test { g, vm ->
        vm.playSample("Hello.")
        assertEquals(VoiceSample.Played, vm.sampleWhen { it != VoiceSample.Playing })
        g.http = { respond("""{"error":{"message":"no such voice"}}""", HttpStatusCode.BadRequest) }
        vm.playSample("Hello.")
        val failed = vm.sampleWhen { it != VoiceSample.Playing } as VoiceSample.Failed
        assertEquals(SpeechProblem.REFUSED, failed.problem)
        assertTrue("no such voice" in failed.detail.orEmpty())
        g.http = { respond("{}", HttpStatusCode.Unauthorized) }
        vm.playSample("Hello.")
        assertEquals(VoiceSample.Failed(SpeechProblem.KEY, null), vm.sampleWhen { it != VoiceSample.Playing })
    }

    @Test
    fun `OpenAI's own speech model warns, the same name on the user's server doesn't, nor with the phone's voice`() = test { g, vm ->
        g.settingsRepository.saveProvider(provider.copy(id = "o", name = "OpenAI", baseUrl = "https://api.openai.com/v1"), null)
        val s = g.settingsRepository
        suspend fun warned(own: OwnVoice) = ownVoiceRetirement(own, s.current().providers, Instant.parse("2026-12-25T00:00:00Z")) != null
        for (id in listOf("tts-1", "tts-1-hd", "gpt-4o-mini-tts", "gpt-4o-mini-tts-2025-03-20", "gpt-4o-mini-tts-2025-12-15")) {
            assertTrue(warned(OwnVoice(on = true, providerId = "o", model = id)), id)
            assertFalse(warned(OwnVoice(on = true, providerId = "s", model = id)), id)
            assertFalse(warned(OwnVoice(on = false, providerId = "o", model = id)), id)
        }
        vm.update { it.copy(own = OwnVoice(on = true, providerId = "o", model = "tts-1")) }
        assertEquals("2027-01-06", withTimeout(30_000) { vm.retirement.first { it != null } }?.retirement?.day.toString())
        vm.update { it.copy(own = it.own.copy(on = false)) }
        withTimeout(30_000) { vm.retirement.first { it == null } }
    }

    @Test
    fun `it has the sound only while it plays, and a call ends it`() = test { _, vm ->
        vm.playSample("Hello.")
        vm.sampleWhen { it == VoiceSample.Played }
        assertNotNull(audio.lastAudioFocusRequest)
        assertNotNull(audio.lastAbandonedAudioFocusRequest)
        endless = true
        vm.playSample("Hello.")
        withTimeout(30_000) { playing.await() }
        audio.lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        withTimeout(30_000) { silenced.await() }
        assertEquals(VoiceSample.Idle, vm.sample.value)
    }

    @Test
    fun `stopping or changing the voice ends the sample`() = test { g, vm ->
        endless = true
        vm.playSample("Hello.")
        withTimeout(30_000) { playing.await() }
        vm.update { it.copy(own = it.own.copy(voice = "nova")) }
        assertEquals(VoiceSample.Idle, vm.sample.value)
        withTimeout(30_000) { silenced.await() }
        assertEquals("nova", withTimeout(30_000) { g.settingsRepository.settings.first { it.voice.own.voice == "nova" } }.voice.own.voice)
    }
}

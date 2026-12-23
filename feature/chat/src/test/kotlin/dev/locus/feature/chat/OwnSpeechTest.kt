package dev.locus.feature.chat

import dev.locus.core.data.speech.SpeechPlayer
import dev.locus.core.llm.SpeechException
import dev.locus.core.llm.SpeechProblem
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.voice.OwnMouth
import dev.locus.feature.chat.voice.VoiceMouth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The user's own voice (docs/design/voice-mode.md, "Your own voice") against a fake server and a fake player. */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnSpeechTest {
    private val log = mutableListOf<String>()
    private val problems = mutableListOf<SpeechProblem>()
    private val rates = mutableListOf<Float>()

    /** What the server does with the piece starting with a word; audio otherwise. */
    private val answers = mutableMapOf<String, suspend () -> Unit>()
    private var playing: CompletableDeferred<Unit>? = null

    /** When set, a piece plays until it is completed. */
    private var hold = false
    private var unplayable = false

    private val player = object : SpeechPlayer {
        override suspend fun play(audio: ByteArray, rate: Float) {
            if (unplayable) throw SpeechException(SpeechProblem.NOT_AUDIO)
            val name = audio.decodeToString()
            log += "play $name"
            rates += rate
            try {
                if (hold) CompletableDeferred<Unit>().also { playing = it }.await()
                log += "played $name"
            } catch (e: kotlinx.coroutines.CancellationException) {
                log += "silent $name"
                throw e
            }
        }
    }
    private val asked = mutableListOf<String>()
    private val own = OwnSpeech({ _, text ->
        val name = text.substringBefore(' ')
        asked += text
        log += "fetch $name"
        answers[name]?.invoke()
        name.encodeToByteArray()
    }, player) { problems += it }.apply { settings = VoiceSettings(speechRate = 1.5f, own = VOICE) }

    private fun piece(name: String) = "$name " + "word ".repeat(30).trim() + "."
    private val text = listOf("One", "Two", "Three").joinToString(" ") { piece(it) }

    @Test
    fun `pieces play in order, the next one fetched while one plays, and no further ahead`() = runTest {
        hold = true
        val job = launch { assertNull(own.say(text, "a secret")) }
        runCurrent()
        assertEquals(listOf("fetch One", "play One", "fetch Two"), log)
        playing!!.complete(Unit)
        runCurrent()
        assertEquals(listOf("played One", "play Two", "fetch Three"), log.drop(3))
        playing!!.complete(Unit)
        runCurrent()
        playing!!.complete(Unit)
        job.join()
        assertEquals(listOf("played Two", "play Three", "played Three"), log.drop(6))
        assertEquals(listOf(1.5f, 1.5f, 1.5f), rates)
        assertTrue(problems.isEmpty())
    }

    @Test
    fun `no piece is longer than 200 characters, Chinese cut at its sentences`() = runTest {
        own.say(text + " " + "很长的一句话".repeat(12) + "。" + "另外的一句话".repeat(25) + "。", "a secret")
        assertTrue(asked.all { it.length <= 200 }, asked.map { it.length }.toString())
        assertTrue(asked.any { it.endsWith("很长的一句话。") })
    }

    @Test
    fun `credentials are gone before the text is sent, also where a cut would split them`() = runTest {
        own.say("x".repeat(170) + " the password is hunter2 and postgresql://admin:Tr0ub4dor9@db.internal/prod.", "a secret")
        assertFalse(asked.any { "hunter2" in it || "Tr0ub4dor9" in it }, asked.toString())
        assertTrue(asked.any { "a secret" in it })
    }

    @Test
    fun `cancelling while fetching, playing or fetching ahead ends all of it`() = runTest {
        answers["One"] = { awaitCancellation() }
        val fetching = launch { own.say(text, "a secret") }
        runCurrent()
        fetching.cancel()
        runCurrent()
        assertEquals(listOf("fetch One"), log)

        answers.clear()
        log.clear()
        hold = true
        answers["Two"] = { try { awaitCancellation() } finally { log += "dropped Two" } }
        val reading = launch { own.say(text, "a secret") }
        runCurrent()
        reading.cancel()
        runCurrent()
        assertEquals(setOf("fetch One", "play One", "fetch Two", "silent One", "dropped Two"), log.toSet())
        assertTrue(problems.isEmpty())
    }

    @Test
    fun `each failure hands over from the piece that failed`() = runTest {
        for (problem in SpeechProblem.entries) {
            own.settings = VoiceSettings()
            own.settings = VoiceSettings(own = VOICE)
            log.clear()
            answers["Two"] = { throw SpeechException(problem) }
            assertEquals("${piece("Two")} ${piece("Three")}", own.say(text, "a secret"), problem.name)
            assertEquals(listOf("fetch One", "play One", "fetch Two", "played One").sorted(), log.sorted())
            assertEquals(problem.passing, own.on, "$problem: ask again next time?")
        }
        assertEquals(SpeechProblem.entries.toList(), problems)
    }

    @Test
    fun `audio the phone can't play hands over at once, and the piece fetched ahead is dropped`() = runTest {
        unplayable = true
        assertEquals(text, own.say(text, "a secret"))
        assertEquals(listOf(SpeechProblem.NOT_AUDIO), problems)
        assertFalse(own.on)
    }

    @Test
    fun `a failure is told once, until the voice is changed`() = runTest {
        answers["One"] = { throw SpeechException(SpeechProblem.NETWORK) }
        repeat(3) { own.say(text, "a secret") }
        assertEquals(1, problems.size)
        // The speed isn't the voice.
        own.settings = own.settings.copy(speechRate = 1f)
        own.say(text, "a secret")
        assertEquals(1, problems.size)
        own.settings = own.settings.copy(own = VOICE.copy(voice = "other"))
        own.say(text, "a secret")
        assertEquals(2, problems.size)
    }

    // Voice mode's mouth over it.

    private val phone = object : VoiceMouth {
        override fun speak(text: String, id: Int) { log += "phone $id ${text.substringBefore(' ')}" }
        override fun stop() { log += "phone stop" }
    }
    private fun TestScope.mouth() = OwnMouth(phone, own, this, "a secret") { log += "spoken $it" }

    @Test
    fun `voice mode is told when the own voice is done, never within speak`() = runTest {
        mouth().speak(piece("One"), 1)
        assertEquals(listOf("phone stop"), log)
        runCurrent()
        assertEquals(listOf("fetch One", "play One", "played One", "spoken 1"), log.drop(1))
    }

    @Test
    fun `stopping voice mode's voice ends it, and no fallback speaks after`() = runTest {
        hold = true
        val mouth = mouth()
        mouth.speak(text, 1)
        runCurrent()
        mouth.stop()
        // At once, not at the next dispatch: the player's cancellation runs in cancel().
        log.clear()
        runCurrent()
        assertFalse(log.any { it.startsWith("play") || it.startsWith("phone") || it.startsWith("spoken") }, log.toString())
    }

    @Test
    fun `the phone's voice goes on after a failure, and speaks alone when the own voice is off`() = runTest {
        answers["Two"] = { throw SpeechException(SpeechProblem.KEY) }
        val mouth = mouth()
        mouth.speak(text, 1)
        runCurrent()
        assertEquals("phone 1 Two", log.last())
        log.clear()
        // A refused key isn't tried again.
        mouth.speak(text, 2)
        assertEquals(listOf("phone 2 One"), log)
        own.settings = VoiceSettings()
        mouth.speak(text, 3)
        assertEquals("phone 3 One", log.last())
        assertFalse(log.any { it.startsWith("fetch") })
    }

    private companion object {
        val VOICE = OwnVoice(on = true, providerId = "s", model = "speech-1", voice = "nova")
    }
}

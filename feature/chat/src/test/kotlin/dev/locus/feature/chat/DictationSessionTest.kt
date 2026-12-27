package dev.locus.feature.chat

import androidx.compose.ui.text.TextRange
import dev.locus.feature.chat.voice.HearError
import dev.locus.feature.chat.voice.VoiceFix
import dev.locus.feature.chat.voice.VoiceWords
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** [Dictation] on a clock that only moves when told, with a recognizer that does what the test says. */
class DictationSessionTest {
    private var clock = 0L
    private val box = mutableListOf<String>()
    private var otherScreen = false
    private var opened = 0

    private class Mic : DictationMic {
        var listens = 0
        var stops = 0
        var held = false
        var onTake: () -> Unit = {}
        override var inCall = false
        override fun listen() = listen(patient = false)
        override fun listen(patient: Boolean) {
            assertTrue(patient)
            assertTrue(held)
            listens++
        }
        override fun stop() { stops++ }
        override fun cancel() = Unit
        override fun take() {
            held = true
            onTake()
        }
        override fun release() { held = false }
    }

    private val mic = Mic()
    private val words = VoiceWords()
    private val dictation = Dictation(mic, { clock }, words, "interrupted", { box += it }) { otherScreen.also { if (it) opened++ } }
    private val ears = dictation.listener

    private val partial get() = assertIs<DictationState.Listening>(dictation.state.value).partial

    private fun passes(ms: Long) = repeat((ms / Dictation.TICK_MS).toInt()) {
        clock += Dictation.TICK_MS
        dictation.tick()
    }

    private fun assertOff(state: DictationState = DictationState.Off) {
        assertEquals(state, dictation.state.value)
        assertFalse(mic.held)
    }

    @Test
    fun `a pause ends the recognizer's session, not dictation`() {
        dictation.start()
        ears.heardPartial("call")
        ears.heardPartial("call mum")
        assertEquals("call mum", partial)
        assertTrue(box.isEmpty())
        ears.heard("Call mum")
        assertEquals("", partial)
        assertEquals(2, mic.listens)
        passes(5_000)
        ears.heard("and dad")
        assertEquals(listOf("Call mum", "and dad"), box)
        assertEquals(3, mic.listens)
        assertTrue(dictation.on)
    }

    @Test
    fun `the parts of one long session go into the box one by one`() {
        dictation.start()
        ears.heardPartial("buy milk")
        ears.heardSegment("Buy milk")
        ears.heardPartial("and eggs")
        ears.heardSegment("and eggs")
        assertEquals(listOf("Buy milk", "and eggs"), box)
        assertEquals(1, mic.listens)
        ears.heardPartial("and tea")
        ears.heardEnd()
        assertEquals(listOf("Buy milk", "and eggs", "and tea"), box)
        assertEquals(2, mic.listens)
    }

    @Test
    fun `a recognizer that repeats its earlier parts adds only what is new`() {
        dictation.start()
        ears.heardSegment("Please call my mother.")
        ears.heardPartial("please call my mother and ask")
        assertEquals("and ask", partial)
        ears.heard("Please call my mother, and ask her.")
        assertEquals(listOf("Please call my mother.", "and ask her."), box)
        // Said twice in a new session, it is the user's own.
        ears.heard("Please call my mother.")
        assertEquals("Please call my mother.", box.last())
    }

    @Test
    fun `the user's own repetition stays, in a session that gives its words in parts`() {
        dictation.start()
        ears.heardSegment("Thank you very much")
        ears.heardPartial("thank")
        ears.heardPartial("thank you very much for")
        assertEquals("thank you very much for", partial)
        ears.heardSegment("Thank you very much for coming")
        assertEquals(listOf("Thank you very much", "Thank you very much for coming"), box)
        dictation.finish()
        box.clear()

        dictation.start()
        ears.heardSegment("Please call me tomorrow")
        listOf("Please", "Please call me", "Please call me tomorrow").forEach(ears::heardPartial)
        ears.heardSegment("Please call me tomorrow")
        // No partial before it: a part is a part.
        ears.heardSegment("Please call me tomorrow")
        assertEquals(List(3) { "Please call me tomorrow" }, box)
        // The last one, after Stop.
        ears.heardPartial("Please call")
        dictation.stop()
        ears.heard("Please call me tomorrow")
        assertEquals(List(4) { "Please call me tomorrow" }, box)
        assertOff()
    }

    @Test
    fun `a result with the whole session adds only what the parts didn't have`() {
        dictation.start()
        ears.heardSegment("Please call my mother.")
        ears.heardPartial("and ask")
        ears.heard("Please call my mother, and ask her.")
        assertEquals(listOf("Please call my mother.", "and ask her."), box)
        dictation.finish()
        box.clear()

        dictation.start()
        ears.heardSegment("Please call my mother.")
        dictation.stop()
        ears.heard("Please call my mother.")
        assertEquals(listOf("Please call my mother."), box)
        assertOff()
    }

    @Test
    fun `a part that turns out to say nothing new clears what was shown`() {
        dictation.start()
        ears.heardSegment("Please call my mother.")
        ears.heardPartial("please call my mother and")
        assertEquals("and", partial)
        ears.heardSegment("Please call my mother.")
        assertEquals("", partial)
        assertEquals(listOf("Please call my mother."), box)
    }

    @Test
    fun `words shown and then not matched are kept, and it listens again`() {
        dictation.start()
        ears.heardPartial("water the beds")
        ears.hearFailed(HearError.NoSpeech)
        assertEquals(listOf("water the beds"), box)
        assertEquals("", partial)
        assertEquals(1, mic.listens)
        passes(500)
        assertEquals(2, mic.listens)
    }

    @Test
    fun `Stop waits for the last words, but not for ever`() {
        dictation.start()
        ears.heardPartial("the last wor")
        dictation.stop()
        assertEquals(1, mic.stops)
        assertTrue(assertIs<DictationState.Listening>(dictation.state.value).finishing)
        ears.heard("the last words")
        assertEquals(listOf("the last words"), box)
        assertOff()
        assertEquals(1, mic.listens)

        dictation.start()
        ears.heardPartial("no answer")
        dictation.stop()
        passes(3_000)
        assertEquals("no answer", box.last())
        assertOff()

        dictation.start()
        ears.heardPartial("twice")
        dictation.stop()
        dictation.stop()
        assertEquals("twice", box.last())
        assertOff()
    }

    @Test
    fun `what comes after the end isn't written twice`() {
        dictation.start()
        ears.heardPartial("send this")
        dictation.finish()
        ears.heard("send this")
        ears.heardPartial("more")
        assertEquals(listOf("send this"), box)
        assertOff()
    }

    @Test
    fun `a minute without a word turns the microphone off`() {
        dictation.start()
        ears.heard("hello")
        repeat(100) {
            passes(500)
            ears.hearFailed(HearError.NoSpeech)
        }
        assertTrue(dictation.on)
        passes(Dictation.SILENCE_MS)
        assertOff(DictationState.Stopped(words.pausedSilence))
        assertEquals(listOf("hello"), box)
    }

    @Test
    fun `a call ends it, the recognizer's own sound doesn't`() {
        dictation.start()
        dictation.focusLost(transient = true)
        assertTrue(dictation.on)
        ears.heardPartial("as I was")
        passes(3_000)
        dictation.focusLost(transient = true)
        assertOff(DictationState.Stopped("interrupted"))
        assertEquals(listOf("as I was"), box)

        // Answered in the first moment of a session: seen by the phone's own state.
        dictation.start()
        mic.inCall = true
        passes(250)
        assertOff(DictationState.Stopped("interrupted"))
    }

    @Test
    fun `during a call the microphone isn't opened`() {
        mic.inCall = true
        dictation.start()
        assertOff(DictationState.Stopped("interrupted"))
        mic.inCall = false
        mic.onTake = { dictation.focusLost(transient = false) }
        dictation.start()
        assertOff(DictationState.Stopped("interrupted"))
        assertEquals(0, mic.listens)
    }

    @Test
    fun `a microphone another app holds is said, with the words kept`() {
        dictation.start()
        ears.heardPartial("half a")
        ears.hearFailed(HearError.Failed(words.noMicrophone))
        assertOff(DictationState.Stopped(words.noMicrophone))
        assertEquals(listOf("half a"), box)
    }

    @Test
    fun `a busy recognizer is asked again, a few times`() {
        dictation.start()
        repeat(Dictation.MOST_FAILURES) {
            ears.hearFailed(HearError.Busy)
            passes(500)
        }
        assertEquals(1 + Dictation.MOST_FAILURES, mic.listens)
        ears.hearFailed(HearError.Busy)
        assertOff(DictationState.Stopped(words.recognizerBusy))
    }

    @Test
    fun `a phone where nothing listens in place opens its own screen`() {
        val none = HearError.Failed(words.noRecognizer, VoiceFix.SPEECH_SETTINGS)
        dictation.start()
        ears.hearFailed(none)
        assertOff(DictationState.Stopped(words.noRecognizer, VoiceFix.SPEECH_SETTINGS))
        otherScreen = true
        dictation.start()
        ears.hearFailed(none)
        assertOff()
        assertEquals(1, opened)
        // A lost connection passes: the screen stays closed.
        dictation.start()
        ears.hearFailed(HearError.Failed(words.needsConnection))
        assertOff(DictationState.Stopped(words.needsConnection))
        assertEquals(1, opened)
    }

    @Test
    fun `dictated words get the spaces they need and replace nothing`() {
        fun put(text: String, words: String, selection: TextRange = TextRange(text.length)): String {
            val (at, piece) = dictatedPiece(text, selection, words)
            return text.substring(0, at) + piece + text.substring(at)
        }
        assertEquals("hello", put("", "hello"))
        assertEquals("Hi there", put("Hi", "there"))
        assertEquals("Hi there", put("Hi ", "there"))
        assertEquals("a\nb", put("a\n", "b"))
        assertEquals("Call mum today", put("Call today", "mum", TextRange(5)))
        assertEquals("Call mum today", put("Call today", "mum", TextRange(4)))
        assertEquals("Call mum, then", put("Call, then", "mum", TextRange(4)))
        // The selected word stays.
        assertEquals("Call today mum", put("Call today", "mum", TextRange(5, 10)))
        assertEquals("你好世界", put("你好", "世界"))
        assertEquals("مرحبا بك", put("مرحبا", "بك"))
    }
}

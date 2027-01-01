package dev.locus.feature.chat

import dev.locus.core.llm.AudioInput
import dev.locus.core.llm.CatalogModel
import dev.locus.core.llm.CatalogProvider
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.llm.ModelRequirements
import dev.locus.core.llm.RejectedFields
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AudioHold
import dev.locus.core.model.AudioInfo
import dev.locus.core.model.AudioType
import dev.locus.core.model.Message
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.ModelRef
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the composer says about a waiting recording, and the warning before a model that can't listen gets one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RecordingNoticeTest {
    private val openAi = chatProvider(ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6.3-astra"))
    private val claude = chatProvider(ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"))
    private val local = chatProvider(ProviderConfig("l", "Home server", ApiFormat.OPENAI_CHAT, "http://192.168.1.5:8080/v1", "mystery"))
    private val picker = ModelPickerData(
        catalog = ModelCatalogIndex(mapOf("openai" to CatalogProvider("https://api.openai.com/v1", mapOf("gpt-6.3-astra" to CatalogModel(audio = true, price = ModelPrice(8.0, 40.0)))))),
    )

    private fun recording(type: AudioType = AudioType.MP3, minutes: Int? = 10, size: Long = 9_000) =
        Part.Attachment("a.${type.format}", type.mimeType, "/x/a", "inbox/a", size, audio = AudioInfo(type, minutes?.let { it * 60_000L }))

    private fun notice(p: ChatProvider, vararg a: Part.Attachment) = recordingNotice(a.toList(), p, p.model, picker)

    private fun words(n: RecordingNotice?) = recordingWords(testResources, assertNotNull(n), "14 MB")

    @Test
    fun `it says who gets the recording, how long it is and about what it costs`() {
        val goes = notice(openAi, recording()) as RecordingNotice.Goes
        // Ten minutes at 600 tokens a minute, at twice 8 dollars a million.
        assertEquals(0.096, goes.usd!!, 1e-9)
        assertEquals("OpenAI gets what you attached as sound: 10m 00s · ≈$0.10 the first time it listens", words(goes))
        assertEquals("OpenAI gets what you attached as sound.", words(notice(openAi, recording(minutes = null))))
        assertNull(notice(openAi, Part.Attachment("a.pdf", "application/pdf", "/x/a", "inbox/a", 1)))
    }

    @Test
    fun `sound's own price is used where the catalogue has one`() {
        val own = picker.copy(catalog = ModelCatalogIndex(mapOf("openai" to CatalogProvider("https://api.openai.com/v1", mapOf("gpt-6.3-astra" to CatalogModel(audio = true, price = ModelPrice(8.0, 40.0, inputAudio = 32.0)))))))
        assertEquals(0.192, (recordingNotice(listOf(recording()), openAi, openAi.model, own) as RecordingNotice.Goes).usd!!, 1e-9)
    }

    @Test
    fun `a model nobody knows about is tried, and it says so`() {
        val goes = notice(local, recording()) as RecordingNotice.Goes
        assertTrue(goes.unsure)
        assertTrue("doesn't know if" in words(goes), words(goes))
    }

    @Test
    fun `it says why the sound stays`() {
        fun why(p: ChatProvider, vararg a: Part.Attachment) = (notice(p, *a) as RecordingNotice.Stays).why
        assertEquals(AudioHold.MODEL, why(claude, recording()))
        assertEquals(AudioHold.TYPE, why(openAi, recording(AudioType.FLAC)))
        assertEquals(AudioHold.LENGTH, why(openAi, recording(minutes = 21)))
        val half = AudioInput.MAX_BYTES / 2 + 1
        assertEquals(AudioHold.SIZE, why(openAi, recording(size = half), recording(size = half)))
        // A call recorder's AMR: no provider takes it.
        assertEquals(AudioHold.TYPE, why(openAi, Part.Attachment("call.amr", "audio/amr", "/x/a", "inbox/a", 9)))
        assertTrue("up to 20m 00s" in words(notice(openAi, recording(minutes = 21))))
    }

    @Test
    fun `after the provider refused one, it says the sound stays and why, and offers another model`() {
        val config = ProviderConfig("l", "Home server", ApiFormat.OPENAI_CHAT, "http://192.168.1.5:8080/v1", "mystery")
        RejectedFields.reject(config, RejectedFields.Field.AUDIO, "mp3")
        try {
            assertEquals("Mystery refused a recording like this a short while ago. It gets the file without the sound.", words(notice(local, recording())))
            assertTrue(notice(local, recording(AudioType.WAV)) is RecordingNotice.Goes)
            val caps = capabilitiesOf(local, local.model, emptyMap(), picker.catalog).forRecordings(listOf(recording()), local, local.model)
            assertNotNull(sendWarning(ModelRequirements(audio = true), caps, "mystery", emptyList()))
        } finally {
            RejectedFields.clear()
        }
    }

    @Test
    fun `a comparison counts a recording for the model that gets it`() {
        val needs = chatNeeds(emptyList()).withComposer(listOf(recording()), chosenEffort = null)
        fun estimate(other: ChatProvider) = compareEstimate(listOf(openAi, claude, local), picker.copy(needs = needs), "", ModelRef("a", claude.model), ModelRef(other.id, other.model))
        assertEquals(50, estimate(claude).promptTokens)
        // Ten minutes at 32 tokens a second.
        assertEquals(50 + 19_200, estimate(openAi).promptTokens)
    }

    @Test
    fun `only a waiting recording needs a model that listens`() {
        val sent = listOf(Message("u", "c", Role.USER, listOf(recording()), 0))
        assertFalse(chatNeeds(sent).audio)
        assertTrue(chatNeeds(sent).withComposer(listOf(recording()), chosenEffort = null).audio)
    }

    @Test
    fun `the warning offers a model that can hear this recording, not just any`() {
        val needs = ModelRequirements(audio = true)
        fun caps(p: ChatProvider, pending: List<Part.Attachment>) = capabilitiesOf(p, p.model, emptyMap(), picker.catalog).forRecordings(pending, p, p.model)
        fun warning(pending: List<Part.Attachment>) =
            sendWarning(needs, caps(claude, pending), "claude-opus-5-5", listOf(Triple(ModelRef("o", openAi.model), "GPT-6.3 Astra", caps(openAi, pending))))
        val offered = assertNotNull(warning(listOf(recording())))
        assertEquals(ModelRef("o", "gpt-6.3-astra"), offered.suggestion)
        assertEquals("It would get the recording as a file, without the sound. GPT-6.3 Astra can listen to it.", offered.body(testResources))
        val none = assertNotNull(warning(listOf(recording(minutes = 30))))
        assertNull(none.suggestion)
        assertEquals("It would get the recording as a file, without the sound. Choose a model that can listen.", none.body(testResources))
        assertEquals("can't listen to recordings", lacksInWords(testResources, "can't listen to recordings"))
    }
}

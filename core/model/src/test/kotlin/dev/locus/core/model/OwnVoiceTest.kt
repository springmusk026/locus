package dev.locus.core.model

import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Where the user's own voice may be used (docs/design/voice-mode.md, "Your own voice"). */
class OwnVoiceTest {
    private val settings = VoiceSettings(speechRate = 1.5f, own = OwnVoice(on = true, providerId = "s", model = "speech-1"))
    private val cloud = ProviderConfig("s", "Speech", ApiFormat.OPENAI_CHAT, "https://speech.example/v1", "m")

    @Test
    fun `a chat on a model on this phone keeps its replies there, and so does one whose provider isn't known`() {
        assertEquals(settings, settings.forChat(cloud))
        assertEquals(settings.copy(own = OwnVoice()), settings.forChat(cloud.copy(format = ApiFormat.ON_DEVICE)))
        assertEquals(settings.copy(own = OwnVoice()), settings.forChat(null))
    }

    @Test
    fun `it's off by default, as is listening in Locus's language, and in settings saved before they existed`() {
        val old = Json.decodeFromString<VoiceSettings>("""{"speechRate":1.25}""")
        assertFalse(old.own.on)
        assertFalse(old.listenInAppLanguage)
    }
}

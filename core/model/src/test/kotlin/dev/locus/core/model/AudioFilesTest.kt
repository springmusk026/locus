package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** Which attached files are recordings, and how one is stored with its message. */
class AudioFilesTest {
    private val json = Json { encodeDefaults = false }

    @Test
    fun `a recording is known by its type, or by its name when the type says nothing`() {
        assertEquals(AudioType.MP3, AudioType.of("audio/mpeg", "lecture"))
        assertEquals(AudioType.M4A, AudioType.of("audio/x-m4a", "Recording 3.m4a"))
        assertEquals(AudioType.WAV, AudioType.of("audio/x-wav; rate=16000", "a.wav"))
        // WhatsApp's voice notes.
        assertEquals(AudioType.OGG, AudioType.of("audio/ogg; codecs=opus", "PTT-20270101.opus"))
        assertEquals(AudioType.OGG, AudioType.of("application/octet-stream", "PTT-20270101.OPUS"))
        assertEquals(AudioType.M4A, AudioType.of("audio/something-new", "a.m4a"))
    }

    @Test
    fun `a video, a picture or a kind no provider takes isn't one`() {
        assertNull(AudioType.of("video/webm", "a.webm"))
        assertNull(AudioType.of("image/png", "cover.mp3"))
        assertNull(AudioType.of("audio/amr", "call.amr"))
        assertNull(AudioType.of("text/plain", "notes.txt"))
    }

    @Test
    fun `a file's stored form is what it was, and a request's own hold is never stored`() {
        val file = Part.Attachment("a.pdf", "application/pdf", "/x/a.pdf", "inbox/a.pdf", 3)
        assertFalse("audio" in json.encodeToString(Part.serializer(), file))
        val sound = Part.Attachment("a.mp3", "audio/mpeg", "/x/a.mp3", "inbox/a.mp3", 3, audio = AudioInfo(AudioType.MP3, 61_000))
        val stored = json.encodeToString(Part.serializer(), sound.copy(audio = sound.audio?.copy(heldBack = AudioHold.MODEL)))
        assertEquals(sound, json.decodeFromString(Part.serializer(), stored))
    }
}

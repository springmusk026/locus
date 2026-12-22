package dev.locus.feature.chat

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A coding agent's paths said as file names in voice mode ([SpeechPaths], [SpeechText.forAgentVoice]). */
class SpeechPathsTest {

    @Test
    fun `a path is said as its file name, without its line`() {
        assertEquals("Foo.kt", SpeechPaths.shorten("feature/chat/src/Foo.kt:12"))
        assertEquals("Foo.kt", SpeechPaths.shorten("Foo.kt:12:3"))
        assertEquals("See build.gradle.kts.", SpeechPaths.shorten("See /workspace/app/build.gradle.kts."))
        assertEquals("gradlew", SpeechPaths.shorten("./gradlew"))
        assertEquals("x.ts", SpeechPaths.shorten("../lib/x.ts"))
        assertEquals("todo.md", SpeechPaths.shorten("~/notes/todo.md"))
        assertEquals("c", SpeechPaths.shorten("a/b/c"))
        assertEquals("Main.kt", SpeechPaths.shorten("src/Main.kt"))
        assertEquals("(see Main.kt), then", SpeechPaths.shorten("(see app/src/Main.kt:4), then"))
        assertEquals("main", SpeechPaths.shorten("src/main/"))
    }

    @Test
    fun `words that only look like paths stay as they are`() {
        for (text in listOf("and/or", "24/7", "km/h", "1/2/2025", "12/05", "src/main", "github.com/foo/bar", "https://example.com/a/b", "e.g.", "10:30", "3.5", "/", "TCP/IP")) {
            assertEquals(text, SpeechPaths.shorten(text), text)
        }
        assertEquals("Read it and/or skim it, 24/7.", SpeechPaths.shorten("Read it and/or skim it, 24/7."))
    }

    @Test
    fun `a long reply full of slashes doesn't stall it`() {
        val text = "a/".repeat(50_000) + " " + "x".repeat(50_000) + ":1"
        val started = System.nanoTime()
        val out = SpeechPaths.shorten(text)
        assertTrue(System.nanoTime() - started < 2_000_000_000L, "took too long")
        assertTrue(out.length < text.length)
    }

    @Test
    fun `an agent's reply drops code and says paths as names`() {
        val spoken = SpeechText.forAgentVoice("Changed `src/app/Main.kt:3`:\n\n```kotlin\nfun main() {}\n```")
        assertEquals("Changed Main.kt:", spoken.text)
        assertTrue(spoken.dropped)
        assertFalse(spoken.empty)
        val plain = SpeechText.forAgentVoice("All tests pass, and the build is green.")
        assertFalse(plain.dropped)
        assertEquals("All tests pass, and the build is green.", plain.text)
        // A Locus chat's reply is said as before: paths and all.
        assertEquals("Changed src/app/Main.kt:3:", SpeechText.forVoice("Changed `src/app/Main.kt:3`:\n\n```kotlin\nfun main() {}\n```"))
    }

    @Test
    fun `in an agent's speech every address is said as link`() {
        assertEquals("Pushed to link, then link and link.", SpeechPaths.forSpeech("Pushed to git@github.com:me/app.git, then ssh://box/srv/app and www.example.com/docs.", "link"))
        assertEquals("Open (link) or link", SpeechPaths.forSpeech("Open (file:///tmp/a/b.txt) or postgres://u@db:5432/app", "enlace").let { it.replace("enlace", "link") })
        // Paths are still said as file names; words that only look like addresses stay.
        assertEquals("Read Foo.kt and/or www", SpeechPaths.forSpeech("Read src/app/Foo.kt:3 and/or www", "link"))
        assertEquals("Changed Main.kt, see link.", SpeechText.forAgentVoice("Changed `src/app/Main.kt`, see git@gitlab.com:team/app.").text)
    }
}

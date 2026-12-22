package dev.locus.feature.chat

import org.junit.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * Everything Locus says aloud is cleaned in one place ([SpeechOut.say]). Fails when another main source in any module
 * mentions `synthesizeToFile`, or mentions `TextToSpeech` and has a `.speak`, `?.speak` or `::speak`. It reads text, so
 * a bare `speak(…)` inside `with(tts) { … }` would pass it.
 */
class SpeechOutOnlyTest {

    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    @Test
    fun `only SpeechOut calls TextToSpeech's speak or synthesizeToFile`() {
        val sources = root.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".gradle" && !it.name.startsWith(".") }
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") && "${File.separator}src${File.separator}main${File.separator}" in it.path }
            .toList()
        assertTrue(sources.size > 100, "found only ${sources.size} main sources under $root")
        val offenders = sources.filter { it.name != "SpeechOut.kt" }.filter { file ->
            val text = file.readText()
            SYNTHESIZE.containsMatchIn(text) || ("TextToSpeech" in text && SPEAK.containsMatchIn(text))
        }
        assertTrue(offenders.isEmpty(), "TextToSpeech is driven outside SpeechOut in: ${offenders.map { it.relativeTo(root) }}")
        assertTrue(SPEAK.containsMatchIn(File(root, "feature/chat/src/main/kotlin/dev/locus/feature/chat/SpeechOut.kt").readText()))
    }

    private companion object {
        /** A call or a reference: `engine.speak(`, `tts?.speak (`, `TextToSpeech::speak`. */
        val SPEAK = Regex("""(?:\??\.|::)speak\b""")
        val SYNTHESIZE = Regex("""synthesizeToFile""")
    }
}

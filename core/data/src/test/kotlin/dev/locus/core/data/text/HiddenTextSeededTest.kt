package dev.locus.core.data.text

import dev.locus.core.model.HiddenText
import dev.locus.core.model.SplitSecrets
import dev.locus.core.testing.SeededRule
import dev.locus.core.testing.escaped
import dev.locus.core.testing.shorterLists
import org.junit.Test
import kotlin.random.Random

/** [HiddenText] on random characters. Here and not in `:core:model` because that module's tests can't see [SeededRule]. */
class HiddenTextSeededTest {
    private fun rule(cases: Int, generate: (Random) -> List<Int>) =
        SeededRule(cases = cases, shorter = ::shorterLists, show = { escaped(text(it)) }, generate = generate)

    private fun text(codePoints: List<Int>) = buildString { codePoints.forEach(::appendCodePoint) }

    private fun Random.character(): Int = when (nextInt(7)) {
        0 -> ANY.random(this)
        1 -> INVISIBLE.random(this)
        2 -> 0xE0000 + nextInt(0x80)
        3 -> FLAG.random(this)
        4 -> HALVES.random(this)
        else -> JOINING.random(this)
    }

    private fun problem(text: String): String? {
        val once = HiddenText.clean(text)
        val twice = HiddenText.clean(once.text)
        return when {
            twice.text != once.text -> "it became ${escaped(once.text)}, and then ${escaped(twice.text)}"
            twice.removed != 0 -> "the second pass counts ${twice.removed} removed"
            !counts(text, once) -> "it says it removed ${once.removed}, and became ${escaped(once.text)}"
            SplitSecrets.visible(once.text) != SplitSecrets.visible(text) -> "it lost a character a person sees: ${escaped(once.text)}"
            ALWAYS_HIDDEN.any { it in once.text } -> "a hidden character stayed: ${escaped(once.text)}"
            else -> null
        }
    }

    /** Whether [once] says how many characters went. Halves that came together were two and are one, or gone as one. */
    private fun counts(text: String, once: HiddenText.Cleaned): Boolean {
        val gone = (text.codePoints().count() - once.text.codePoints().count()).toInt()
        val halves = text.codePoints().anyMatch { it in 0xD800..0xDFFF }
        return if (halves && gone > 0) once.removed in 1..gone else once.removed == gone
    }

    @Test
    fun `hidden characters go at once, and a second pass changes nothing`() = rule(40_000) { r -> List(r.nextInt(1, 14)) { r.character() } }
        .holds { problem(text(it)) }

    @Test
    fun `long text is cleaned too`() = rule(20) { r -> List(r.nextInt(20, 60)) { r.character() } }.holds { problem(text(it).repeat(LONG)) }

    private companion object {
        const val LONG = 5_000

        /** Whole characters of every script. */
        val ANY = (1..Character.MAX_CODE_POINT).filter { Character.isDefined(it) && Character.getType(it).toByte() != Character.SURROGATE }
        val INVISIBLE = ANY.filter(HiddenText::isInvisible)

        /** Characters joiners and selectors go with, and those themselves: letters, marks, viramas, symbols, digits, a space. */
        val JOINING = listOf(
            0x200C, 0x200D, 0x200D, 0xFE0F, 0xFE0E, 0xFE00, 0xE0100, 0x034F, 0x180B, 0x0915, 0x094D, 0x0937, 0x1039, 0x0645, 0x06CC, 0x0301, 0x0308, 0x4F8B, 0x1820,
            0x2764, 0x1F468, 0x1F469, 0x1F3FD, 0x1F1EE, 0x23, 0x31, 0x30, 0x61, 0x20, 0x0A, 0x202E, 0x2066, 0x200B,
        )

        /** The black flag, the end of a flag, and the letters of England's. */
        val FLAG = listOf(0x1F3F4, 0x1F3F4, 0xE007F, 0xE0067, 0xE0062, 0xE0065, 0xE006E)

        /** Halves (UTF-16 surrogates) of hidden characters, a flag and emoji, which may come together. */
        val HALVES = listOf(0xDB40, 0xDB40, 0xDC41, 0xDC7F, 0xDD00, 0xD83C, 0xDFF4, 0xDFFD, 0xD83D, 0xDC68, 0xDE00)
        val ALWAYS_HIDDEN = listOf("\u200B", "\u202E", "\u2066", "\u2060", "\uFEFF", "\u00AD", Character.toString(0xE0041))
    }
}

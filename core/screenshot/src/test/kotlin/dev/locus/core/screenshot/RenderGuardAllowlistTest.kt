package dev.locus.core.screenshot

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The render guard's allowlist: an exception names its rule, screenshot and control, and says why. */
class RenderGuardAllowlistTest {

    private val link = RenderGuard.Finding(A11yRules.TOUCH_TARGET, "chat-markdown_360-light", "link", control = "the docs")

    @Test
    fun `an entry allows its rule on the shots and controls it matches`() {
        val list = RenderGuardAllowlist.parse("# a comment\n\ntouch-target\tchat-markdown_*\tthe ?ocs\tInline link inside a paragraph\n")
        assertEquals("Inline link inside a paragraph", list.reasonFor(link))
        assertNull(list.reasonFor(link.copy(rule = A11yRules.UNLABELED)))
        assertNull(list.reasonFor(link.copy(shot = "chat-thread_360-light")))
        assertNull(list.reasonFor(link.copy(control = "Send")))
    }

    @Test
    fun `an entry without a reason fails`() {
        assertFailsWith<IllegalArgumentException> { RenderGuardAllowlist.parse("touch-target\tchat-*\t*\t \n") }
        assertFailsWith<IllegalArgumentException> { RenderGuardAllowlist.parse("touch-target\tchat-*\t*\n") }
    }

    @Test
    fun `the checked-in list reads`() {
        // Throws on a line without a reason; every entry it has must name a rule the guard knows.
        val rules = setOf(A11yRules.TOUCH_TARGET, A11yRules.UNLABELED, A11yRules.DUPLICATE_BOUNDS, "text-contrast", "raw-identifier", "cut-title")
        val text = checkNotNull(javaClass.classLoader?.getResource(RenderGuardAllowlist.RESOURCE)).readText()
        RenderGuardAllowlist.parse(text)
        val named = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringBefore('\t') }
        assertTrue(named.all { it in rules }, "unknown rules in the allowlist: ${named - rules}")
    }
}

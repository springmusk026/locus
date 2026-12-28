package dev.locus.core.browser

import dev.locus.core.model.SiteLogin
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What counts as a code, and each condition for offering a field for one, alone. */
class CodeRulesTest {
    private val site = "https://accounts.example.com"
    private val field = LoginForm.Field("e3", "code", "text", true, true, 0, listOf("$site/verify"), maxLength = -1, takesCode = true)
    private fun form(vararg fields: LoginForm.Field = arrayOf(field)) = LoginForm(true, site, fields.toList(), true, "doc1")
    private fun offered(form: LoginForm?) = CodeRules.field(form, site) != null

    @Test
    fun `a code is 4 to 10 letters or digits, without blanks and dashes`() {
        assertEquals("123456", CodeRules.clean(" 123 456\n"))
        assertEquals("G482913", CodeRules.clean("G-482913"))
        assertEquals("123456", CodeRules.clean("123\u2013456"))
        assertEquals("1234", CodeRules.clean("1234"))
        assertEquals("ABCDE12345", CodeRules.clean("ABCDE-12345"))
        assertEquals("123456", CodeRules.clean("١٢٣٤٥٦"), "digits of another script")
        listOf(
            "", "   ", "123", "12345678901", "12.34.56", "1234'); alert(1)", "123456\u202E", "123456\u0000", "123456\u200B",
            "pässw", "１２３４５６\uD83D\uDE00", "1234;5678", "a".repeat(5_000), "- ".repeat(30) + "1234",
        ).forEach { assertNull(CodeRules.clean(it), it.take(20)) }
    }

    @Test
    fun `an offer takes nothing that isn't a code or is longer than the field`() {
        val offer = CodeOffer(site, "e3", "doc1", maxLength = 6)
        assertFalse(offer.give("123"))
        assertFalse(offer.give("1234567"))
        assertFalse(offer.answer.isCompleted, "a refused text ends nothing")
        assertTrue(offer.give("123 456"))
        assertFalse("123456" in offer.toString() || "123456" in offer.answer.getCompleted().toString())
        assertTrue(CodeOffer(site, "e3", "doc1", maxLength = -1).give("1234567890"))
    }

    @Test
    fun `one visible code field in the top document of the page is offered`() = assertEquals(field, CodeRules.field(form(), site))

    @Test
    fun `a page whose answer isn't the helper's gets no field`() {
        assertFalse(offered(null))
        assertFalse(offered(form().copy(verified = false)))
        assertFalse(offered(form().copy(doc = null)))
    }

    @Test
    fun `a frame, or another origin than the browser's own record, gets no field`() {
        assertFalse(offered(form().copy(top = false)))
        assertFalse(offered(form().copy(origin = "https://evil.example")))
        assertFalse(offered(form(field.copy(topDocument = false))))
    }

    @Test
    fun `none or two code fields, or a hidden one, get no field`() {
        assertFalse(offered(form(field.copy(kind = "username"))))
        assertFalse(offered(form(field, field.copy(ref = "e4"))))
        assertFalse(offered(form(field.copy(visible = false))))
    }

    @Test
    fun `a password or new password anywhere on the page, also hidden, gets no field`() {
        listOf("password", "new-password").forEach { kind ->
            assertFalse(offered(form(field, field.copy(ref = "e4", kind = kind))))
            assertFalse(offered(form(field, field.copy(ref = "e4", kind = kind, visible = false, topDocument = false))))
        }
    }

    @Test
    fun `a field that takes no whole code gets no field, also when the page didn't say`() {
        assertFalse(offered(form(field.copy(takesCode = false))))
        assertFalse(offered(form(field.copy(takesCode = null))))
        assertFalse(offered(form(field.copy(maxLength = null))))
    }

    @Test
    fun `a form that submits to another site gets no field`() {
        assertFalse(offered(form(field.copy(actions = listOf("https://evil.example/x")))))
        assertFalse(offered(form(field.copy(actions = listOf("$site/verify", "https://evil.example/x")))))
        assertTrue(offered(form(field.copy(actions = emptyList()))))
    }

    @Test
    fun `only https or the phone's loopback, at its exact origin`() {
        fun origin(url: String?) = CodeRules.origin(url, emptySet(), emptySet()) { false }
        assertEquals(site, origin("$site/login?next=1"))
        assertEquals("http://localhost:8080", origin("http://localhost:8080/x"))
        listOf(null, "", "about:blank", "http://accounts.example.com/", "file:///etc/hosts", "data:text/html,x", "javascript:1").forEach { assertNull(origin(it), it) }
    }

    @Test
    fun `a site the user never named, after outside content, gets no field`() {
        fun origin(sources: Set<String>?, named: Set<String> = emptySet(), vouched: Boolean = false) = CodeRules.origin(site, sources, named) { vouched }
        assertNull(origin(setOf("browser_open"), setOf("news.example.org")))
        assertNull(origin(null), "an unknown history counts as outside content")
        assertNotNull(origin(setOf("browser_open"), setOf("example.com")))
        assertNotNull(origin(setOf("browser_open"), vouched = true))
        assertNotNull(origin(emptySet()))
    }

    @Test
    fun `every likely way a page prints the code back is scrubbed`() {
        val s = LoginScrubber(emptyList(), listOf("ab12cd"))
        listOf("ab12cd", "AB12CD", "ab1 2cd", "AB1-2CD", "ab1\u00A02cd", "ab1\u20132cd").forEach {
            assertFalse(it in s.scrub("You typed $it."), it)
        }
        assertEquals("ab34", s.scrub("ab34"))
    }

    @Test
    fun `a code printed one character at a time is scrubbed`() {
        val s = LoginScrubber(emptyList(), listOf("918273"))
        val hidden = LoginScrubber.HIDDEN
        assertEquals("Enter code $hidden Resend", s.scrub("Enter code 9 1 8 2 7 3 Resend"))
        assertEquals("| $hidden |", s.scrub("| 9 | 1 | 8 | 2 | 7 | 3 |"))
        assertEquals("$hidden\n", s.scrub("9\n1\n8\n2\n7\n3\n"))
        assertEquals("\"$hidden\"", s.scrub("\"9\\n1\\n8\\u00a02\\n7\\n3\""))
        assertEquals("- $hidden", s.scrub("- 9\n\n- 1\n\n- 8\n\n- 2\n\n- 7\n\n- 3"))
        assertEquals("$hidden $hidden", s.scrub("٩١٨٢٧٣ 9\u200B1\u200B8\u200B2\u200B7\u200B3"))
        assertEquals("id$hidden", s.scrub("id9182735".dropLast(1)))
        listOf("call 555 9 1 8 2 7 34", "2 9 1 8 27", "918 27", "9 items, 1 left, 827 3").forEach { assertEquals(it, s.scrub(it)) }
    }

    @Test
    fun `an authenticator's code is found spread out too`() {
        val login = SiteLogin("id", "https://a.example", "me", "fake-pass-2468", totpSecret = "GEZDGNBVGY3TQOJQ")
        val code = Totp.codesAround("GEZDGNBVGY3TQOJQ", 59).first()
        assertEquals("Code ${LoginScrubber.HIDDEN}", LoginScrubber.of(listOf(login), 59).scrub("Code ${code.toList().joinToString(" ")}"))
    }

    @Test
    fun `codes are kept for ten minutes, by chat, and go with it`() {
        var now = 0L
        val given = GivenCodes { now }
        given.add("a", listOf("123456"))
        assertEquals(listOf("123456"), given.of("a"))
        assertEquals(emptyList(), given.of("b"))
        now = GivenCodes.KEEP_MS - 1
        assertEquals(listOf("123456"), given.of("a"))
        now++
        assertEquals(emptyList(), given.of("a"))
        given.add("a", listOf("654321"))
        given.forget("a")
        assertEquals(emptyList(), given.of("a"))
    }

    @Test
    fun `a message with a code in it is told from others`() {
        listOf("123456", "12 34 56", "Your code is 482913.", "it's G-482913", "code: A1B2C3", "٤٨٢٩١٣", "123-456 is the code", "KXQF-ZTPM", " BCDFGH ").forEach { assertTrue(CodeRules.looksLikeCode(it), it) }
        listOf("stop", "please continue", "try it again in 5 minutes", "yes, both of them", "STOP", "CONTINUE", "stop-it", "").forEach { assertFalse(CodeRules.looksLikeCode(it), it) }
    }

    @Test
    fun `the page's facts about a code field are read, and left out when odd`() {
        fun parse(extra: String) = LoginForm.parse(
            kotlinx.serialization.json.Json.parseToJsonElement(
                """{"top":true,"origin":"$site","fields":[{"ref":"e3","kind":"code","type":"text","visible":true,"topDocument":true,"form":0,"actions":[]$extra}]}""",
            ) as kotlinx.serialization.json.JsonObject,
            PageReply(kotlinx.serialization.json.JsonNull, true, "doc1"),
        )
        assertTrue(offered(parse(""","maxLength":6,"takesCode":true""")))
        assertFalse(offered(parse("")))
        assertFalse(offered(parse(""","maxLength":"6","takesCode":true""")))
        assertFalse(offered(parse(""","maxLength":6,"takesCode":"true"""")))
    }
}

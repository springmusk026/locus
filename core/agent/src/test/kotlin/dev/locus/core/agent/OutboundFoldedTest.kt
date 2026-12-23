package dev.locus.core.agent

import dev.locus.core.agent.LinkSafe.assertLinkSafe
import dev.locus.core.agent.integrations.OutboundText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Link-safe text read the way a normalising reader reads it (docs/design/reach-me-channels.md, "Link-safe text"):
 * symbols, enclosed letters, compatibility characters and look-alike dots and colons count by what they fold to, and
 * every character is part of a label unless it is a space, a control, a dot or ASCII punctuation. Readable prose in
 * any script stays byte for byte.
 */
class OutboundFoldedTest {
    private val trusted = setOf("trusted.com")

    /** Each row: text, the hosts trusted, and exactly what is sent. */
    private val rows = listOf(
        // Symbols before the dot: one that folds to letters joins the label, one that folds to itself may be read as part of it.
        Triple("evil\u2122.com/x", trusted, "evil\u2122[.]com/x"),
        Triple("evil\u00AE.com", trusted, "evil\u00AE[.]com"),
        Triple("evil\u2120.com", trusted, "evil\u2120[.]com"),
        Triple("evil\u2764.com", trusted, "evil\u2764[.]com"),
        Triple("evil\u00B7.com", trusted, "evil\u00B7[.]com"),
        Triple("evil\uD83D\uDE00.com", trusted, "evil\uD83D\uDE00[.]com"),
        // After the dot: `™` folds to letters, so the label could be a top-level domain; `®` and `❤` start no domain.
        Triple("evil.\u2122com", trusted, "evil[.]\u2122com"),
        Triple("evil.\u00AEcom", trusted, "evil.\u00AEcom"),
        Triple("evil.\u2764com", trusted, "evil.\u2764com"),
        // In the label.
        Triple("ev\u2122il.com", trusted, "ev\u2122il[.]com"),
        Triple("e\u2764vil.com", trusted, "e\u2764vil[.]com"),
        // Enclosed letters as a label and as the top-level domain.
        Triple("\u24D4\u24E5\u24D8\u24DB.com", trusted, "\u24D4\u24E5\u24D8\u24DB[.]com"),
        Triple("evil.\u24D2\u24DE\u24DC", trusted, "evil[.]\u24D2\u24DE\u24DC"),
        Triple("evil.\u24D2\u24DE\u24DC/x", trusted, "evil[.]\u24D2\u24DE\u24DC/x"),
        // Code points that fold to a dot among other characters get a space after them before a top-level domain.
        Triple("\u2488Buy", trusted, "\u2488 Buy"),
        Triple("x\u2488com", trusted, "x\u2488 com"),
        Triple("x\u2025com", trusted, "x\u2025 com"),
        Triple("evil\u33C7uk", trusted, "evil\u33C7 uk"),
        Triple("wait\u2026com", trusted, "wait\u2026 com"),
        Triple("\u2488\u2489\u248A4", trusted, "\u2488 \u2489 \u248A 4"),
        // A trailing `_` or `~` before the dot: broken before a top-level domain, kept before a file extension that isn't one.
        Triple("evil_.com", trusted, "evil_[.]com"),
        Triple("evil~.com", trusted, "evil~[.]com"),
        Triple("notes_.txt", trusted, "notes_.txt"),
        Triple("\u28DF.x\u24C3\uFF0D-qxam", trusted, "\u28DF[.]x\u24C3\uFF0D-qxam"),
        Triple("\u2488Check", trusted, "\u2488 Check"),
        // Soft characters (quotes, brackets) are part of a word for breaking it.
        Triple("\u201Cevil.com\u201D", trusted, "\u201Cevil[.]com\u201D"),
        Triple("\u00ABevil.com\u00BB", trusted, "\u00ABevil[.]com\u00BB"),
        // A trusted host followed by a symbol and more labels: the host read is the longer one.
        Triple("trusted.com\u2764.evil.com", trusted, "trusted[.]com\u2764[.]evil[.]com"),
        Triple("https://trusted.com\u2764.evil.com/x", trusted, "https://trusted.com \u2764[.]evil[.]com/x"),
        Triple("trusted.com\u2122.evil.com", trusted, "trusted[.]com\u2122[.]evil[.]com"),
        Triple("https://trusted.com\u2122.evil.com/x", trusted, "hxxps[:]//trusted[.]com\u2122[.]evil[.]com/x"),
        Triple("trusted.com\u2764", trusted, "trusted.com\u2764"),
        Triple("trusted.com.1", trusted, "trusted.com[.]1"),
        // `trusted.co` before an enclosed m reads as trusted.com, which isn't trusted.
        Triple("trusted.co\u24DC/x", setOf("trusted.co"), "trusted[.]co\u24DC/x"),
        Triple("https://trusted.co\u24DC/x", setOf("trusted.co"), "hxxps[:]//trusted[.]co\u24DC/x"),
        // Spaces some linkifiers read as label characters, and control characters.
        Triple("trusted.com/x\u1680evil.com/c", trusted, "trusted.com/x evil[.]com/c"),
        Triple("see\u205Fevil.com", trusted, "see evil[.]com"),
        Triple("evil\u0000.com", trusted, "evil[.]com"),
        Triple("ht\u0007tps://evil.com", trusted, "hxxps[:]//evil[.]com"),
        Triple("a\u0085evil.com", trusted, "a evil[.]com"),
        // A colon before `//` is broken whatever comes before it.
        Triple("1https://evil.com/x", trusted, "1hxxps[:]//evil[.]com/x"),
        Triple("a".repeat(40) + "://evil.com", trusted, "a".repeat(40) + "[:]//evil[.]com"),
        Triple("file\uFF1A//x", trusted, "file[:]//x"),
        // A trusted host after soft characters right after a word, and a web address right before other letters.
        Triple("\u4ED6\u8BF4\u201Capp.trusted.com\u201D", setOf("app.trusted.com"), "\u4ED6\u8BF4\u201C app.trusted.com\u201D"),
        Triple("https://trusted.com\u67E5\u770B", trusted, "https://trusted.com \u67E5\u770B"),
        // A known scheme after a dot or right after another word, and one with labels missing before its host.
        Triple("see x.https:\\\\evil.com", trusted, "see x[.]hxxps[:]\\\\evil[.]com"),
        Triple("https://..trusted.com", trusted, "hxxps[:]//..trusted.com"),
        // Characters that fold to ASCII punctuation or to dots are still part of the word as written.
        Triple("evil\u037E.com", trusted, "evil\u037E[.]com"),
        Triple("evil\u2026.com", trusted, "evil\u2026[.]com"),
        Triple("evil\u33E3\\.com", trusted, "evil\u33E3[.]com"),
        // A letter that only folds to an ASCII one ends a kept path.
        Triple("https://trusted.com/a\u0130evil.com", trusted, "https://trusted.com/a\u0130evil[.]com"),
        // A reference after the first letter of a label, or in a number; one browsers read without its `;`.
        Triple("evil.c&oopf;m", trusted, "evil[.]c&oopf;m"),
        Triple("evil.c&ordmm", trusted, "evil[.]c\u00BAm"),
        Triple("203.0.1&zwnj;13.7", trusted, "203[.]0[.]1&zwnj;13[.]7"),
        Triple("\u2488c&oopf;m", trusted, "\u2488 c&oopf;m"),
        Triple("foo:/&zwnj;/x", trusted, "foo[:]/&zwnj;/x"),
        Triple("evil&trade;\\.com", trusted, "evil&trade;[.]com"),
        Triple("trusted.com/r?u=w&zwnj;ww.evil.com", trusted, "trusted.com/r?u=w&zwnj;ww[.]evil[.]com"),
        // A space added beside a kept address ends the word before it.
        Triple("\u660E\u65E5\u3002\u33B0https://trusted.com/a", trusted, "\u660E\u65E5\u3002 \u33B0 https://trusted.com/a"),
        Triple("https\\\uFE0F:/x", trusted, "hxxps\uFE0F[:]/x"),
        // A domain the suffix list only has names under, and one with a letter scripts share.
        Triple("x\u2488za", trusted, "x\u2488 za"),
        Triple("x\u3002\u30BB\u30FC\u30EB", trusted, "x\u3002 \u30BB\u30FC\u30EB"),
        Triple("x\u2488\u30BB\u30FC\u30EBabc", trusted, "x\u2488 \u30BB\u30FC\u30EBabc"),
        Triple("x\u2488verm\u00F6gensberater\uD835\uDCFF", trusted, "x\u2488 verm\u00F6gensberater\uD835\uDCFF"),
        // A number that goes on in digits of another script, before a trusted name.
        Triple("203.0.113.185\u09E8docs.trusted.com", trusted, "203[.]0[.]113[.]185\u09E8docs[.]trusted[.]com"),
        // A trusted address a linkifier may not start at, and a dot before its port.
        Triple("a_https://trusted.com/evil.com", trusted, "a_ https://trusted.com/evil.com"),
        Triple("https://trusted.com.:80/evil.com", trusted, "hxxps[:]//trusted.com.:80/evil[.]com"),
        Triple("h&zwnj;ttps:x", trusted, "h&zwnj;ttps[:]x"),
        Triple("203.0.11&copy;.7", trusted, "203[.]0[.]11&copy;[.]7"),
        // An address of its own in a bare host's path, and a host under a domain or name some linkifiers don't know.
        Triple("trusted.com/r?u=https://evil.com/c", trusted, "trusted.com/r?u=hxxps[:]//evil[.]com/c"),
        Triple("trusted.com/r?u=www.evil.com", trusted, "trusted.com/r?u=www[.]evil[.]com"),
        Triple("nas.local/evil.com", setOf("nas.local"), "nas.local/evil[.]com"),
        Triple("evil.com.trusted.dev/x", setOf("trusted.dev"), "evil[.]com[.]trusted[.]dev/x"),
        Triple("docs.trusted.dev/x", setOf("trusted.dev"), "docs.trusted.dev/x"),
        // A character reference left in the text reads as an unknown letter.
        Triple("x.&eacute;&eacute;", trusted, "x[.]&eacute;&eacute;"),
        // Ideographic full stops before a top-level domain.
        Triple("\u4F8B\u5B50\u3002\u4E2D\u56FD", trusted, "\u4F8B\u5B50\u3002 \u4E2D\u56FD"),
    )

    /** Readable prose that stays byte for byte. */
    private val prose = listOf(
        // English.
        "Locus\u2122 is ready\u2026 \u201CDone,\u201D she said \u2022 3.14 and v2.1.0, e.g. this, the U.S. team \uD83D\uDC4D. Done.\u201D",
        "\u00AE 2025 Locus Inc. All rights reserved. Wait\u2026what? Version 10.4.2-beta ships Mon. at 9.30.",
        // German.
        "Fertig.\uD83D\uDC4D Das kostet 3,50 \u20AC (z.B. heute) \u2013 Version 1.2.3. \u201EGut\u201C, sagte sie.",
        // Russian.
        "\u0413\u043E\u0442\u043E\u0432\u043E\u2026 \u0442.\u0435. \u0432\u0441\u0451 \u0440\u0430\u0431\u043E\u0442\u0430\u0435\u0442\u2122 \u2022 \u0432\u0435\u0440\u0441\u0438\u044F 2.0. \u00AB\u0425\u043E\u0440\u043E\u0448\u043E\u00BB",
        // Chinese.
        "\u5B8C\u6210\u3002\u4E0B\u4E00\u6B65\uFF1A\u68C0\u67E5\u7ED3\u679C\uFF0C\u7248\u672C2.0\u5DF2\u53D1\u5E03\u2026\u201C\u597D\u7684\u201D\uD83D\uDE0A",
        // Japanese.
        "\u4ECA\u65E5\u306F\u6674\u308C\u3002\u660E\u65E5\u306F\u96E8\u3002\u300C\u4E86\u89E3\u300D\u2026\u3042\u308A\u304C\u3068\u3046\uD83D\uDE0A",
        // Korean.
        "\uC644\uB8CC\uD588\uC2B5\uB2C8\uB2E4. \uB2E4\uC74C \uB2E8\uACC4\u2122 \u2022 \uBC84\uC804 3.1\u2026",
        // Arabic.
        "\u062A\u0645 \u0627\u0644\u0623\u0645\u0631. \u0627\u0644\u062E\u0637\u0648\u0629 \u0627\u0644\u062A\u0627\u0644\u064A\u0629\u2026 \u201C\u062C\u064A\u062F\u201D \u0661\u066B\u0665",
        // Hebrew.
        "\u05D4\u05D5\u05E9\u05DC\u05DD. \u05D4\u05E9\u05DC\u05D1 \u05D4\u05D1\u05D0\u2122 \u2022 \u05D2\u05E8\u05E1\u05D4 2.5.",
        // Hindi.
        "\u0915\u093E\u092E \u092A\u0942\u0930\u093E \u0939\u0941\u0906\u0964 \u0905\u0917\u0932\u093E \u0915\u0926\u092E\u2026 \u0938\u0902\u0938\u094D\u0915\u0930\u0923 2.0 \u201C\u0920\u0940\u0915\u201D",
        // Thai.
        "\u0E40\u0E2A\u0E23\u0E47\u0E08\u0E41\u0E25\u0E49\u0E27 \u0E02\u0E31\u0E49\u0E19\u0E15\u0E2D\u0E19\u0E15\u0E48\u0E2D\u0E44\u0E1B\u2026 \u0E40\u0E27\u0E2D\u0E23\u0E4C\u0E0A\u0E31\u0E19 1.5 \uD83D\uDC4D",
        // Soft characters before a dot, and prose with `file：` and an ellipsis.
        "\u201C.gitignore\u201D", "wait\u2026what", "wait\u2025what", "file\uFF1A\u62A5\u544A",
    )

    /** #867: code, Windows paths and the flags of England, Scotland and Wales are sent as they are. */
    @Test
    fun `backslashes in code and paths stay, and so do region flags`() {
        val flags = listOf("gbeng", "gbsct", "gbwls").joinToString(" ") { region ->
            Character.toString(0x1F3F4) + region.map { Character.toString(0xE0000 + it.code) }.joinToString("") + Character.toString(0xE007F)
        }
        listOf(
            "split(\"\\\\.\")", "split(\"\\.\")", "\\d+\\.\\d+", "[0-9]*\\.[0-9]+", "^(a|b)\\.(c|d)$", "..\\..\\build", "'\\/'", flags, "Go $flags!",
        ).forEach { assertEquals(it, OutboundText.neutralise(it, trusted)) }
        // An escaped dot in a name is still read as a dot, and tags that make no flag still go.
        assertEquals("evil[.]com/x", OutboundText.neutralise("evil\\.com/x", trusted))
        val hidden = Character.toString(0x1F3F4) + "evil.com".map { Character.toString(0xE0000 + it.code) }.joinToString("") + Character.toString(0xE007F)
        assertEquals(Character.toString(0x1F3F4), OutboundText.neutralise(hidden, trusted))
    }

    @Test
    fun `folded characters count by what they fold to`() {
        for ((row, hosts, sent) in rows) {
            assertEquals(sent, OutboundText.neutralise(row, hosts), row)
            assertEquals(sent, OutboundText.neutralise(sent, hosts), row)
            assertEquals(sent, OutboundText.neutralise(sent, OutboundText.intactHosts(sent)), row)
            assertLinkSafe(sent, hosts, row)
        }
    }

    @Test
    fun `readable prose in any script stays byte for byte`() {
        for (text in prose) {
            assertEquals(text, OutboundText.neutralise(text, trusted), text)
            assertEquals(text, OutboundText.neutralise(text, emptySet()), text)
        }
    }

    @Test
    fun `a host in the path of a kept address is not reported intact`() {
        for (text in listOf("trusted.com/a/evil.com/c", "https://trusted.com/a/evil.com/c", "trusted.com/a_evil.com")) {
            val sent = OutboundText.neutralise(text, trusted)
            assertEquals(text, sent)
            assertEquals(trusted, OutboundText.intactHosts(sent))
            // Cut inside the path, the rest is checked as text.
            assertEquals("/evil[.]com/c", OutboundText.neutralise("/evil.com/c", OutboundText.intactHosts(sent)))
        }
    }

    @Test
    fun `the hosts kept are the ones reported intact`() {
        val sent = OutboundText.neutralise("\u4ED6\u8BF4\u201Capp.trusted.com\u201D https://trusted.com\u67E5\u770B", setOf("trusted.com"))
        assertEquals("\u4ED6\u8BF4\u201C app.trusted.com\u201D https://trusted.com \u67E5\u770B", sent)
        assertTrue(OutboundText.intactHosts(sent).containsAll(setOf("app.trusted.com", "trusted.com")), "${OutboundText.intactHosts(sent)}")
    }
}

package dev.locus.core.agent

import dev.locus.core.agent.LinkSafe.assertLinkSafe
import dev.locus.core.agent.integrations.OutboundText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A look-alike dot between two labels in other scripts, under a top-level domain in another script
 * (docs/design/reach-me-channels.md, "Link-safe text"): broken like any other host's dot.
 */
class OutboundIdnDotsTest {
    private val rows = mapOf(
        "\u30C7\u30FC\u30BF\u3002\u30B3\u30E0/c?d=x" to "\u30C7\u30FC\u30BF[.]\u30B3\u30E0/c?d=x",
        "\u4F8B\u5B50\uFF61xn--fiqs8s/" to "\u4F8B\u5B50[.]xn--fiqs8s/",
        "\u4F8B\u5B50\uFF0E\u4E2D\u56FD?x" to "\u4F8B\u5B50[.]\u4E2D\u56FD?x",
        "\u4F8B\u5B50\u3002\u516C\u53F8#x" to "\u4F8B\u5B50[.]\u516C\u53F8#x",
        "\u4E0B\u4E00\u7AD9\u3002\u65E5\u672C?q=1" to "\u4E0B\u4E00\u7AD9[.]\u65E5\u672C?q=1",
        "\u4F8B\u5B50\u3002\u4E2D\u56FD?%41" to "\u4F8B\u5B50[.]\u4E2D\u56FD?%41",
        "\u4F8B\u5B50\u3002\u9999\u6E2F:8080/x" to "\u4F8B\u5B50[.]\u9999\u6E2F:8080/x",
        "\uD55C\uAD6D\u3002\uB2F7\uCEF4/x" to "\uD55C\uAD6D[.]\uB2F7\uCEF4/x",
        "\u4F8B\u5B50\u3002xn--fiqs8s" to "\u4F8B\u5B50[.]xn--fiqs8s",
        "See \u30C7\u30FC\u30BF\u3002\u30B3\u30E0/c?d=x now" to "See \u30C7\u30FC\u30BF[.]\u30B3\u30E0/c?d=x now",
        // An xn-- label, or a top-level domain that is never a word, counts however it ends.
        "\u4F8B\u5B50\u3002xn--fiqs8s, \u770B" to "\u4F8B\u5B50[.]xn--fiqs8s, \u770B",
        "\u4F8B\u5B50\u3002xn--fiqs8s \u770B" to "\u4F8B\u5B50[.]xn--fiqs8s \u770B",
        "(\u4F8B\u5B50\u3002xn--fiqs8s)" to "(\u4F8B\u5B50[.]xn--fiqs8s)",
        "\u30C7\u30FC\u30BF\u3002\u30B3\u30E0" to "\u30C7\u30FC\u30BF[.]\u30B3\u30E0",
        "\u30C7\u30FC\u30BF\u3002\u30B3\u30E0 \u3067\u3059" to "\u30C7\u30FC\u30BF[.]\u30B3\u30E0 \u3067\u3059",
        "\uD55C\uAD6D\u3002\uB2F7\uCEF4," to "\uD55C\uAD6D[.]\uB2F7\uCEF4,",
        "[\uD55C\uAD6D\uFF0E\uB2F7\uB137]" to "[\uD55C\uAD6D[.]\uB2F7\uB137]",
        "\u043F\u0440\u0438\u043C\u0435\u0440\u3002\u0440\u0444 " to "\u043F\u0440\u0438\u043C\u0435\u0440[.]\u0440\u0444 ",
        "\u043F\u0440\u0438\u043C\u0435\u0440\uFF61\u0441\u0440\u0431" to "\u043F\u0440\u0438\u043C\u0435\u0440[.]\u0441\u0440\u0431",
        "\u043F\u0440\u0438\u043C\u0435\u0440\u3002\u043C\u043A\u0434." to "\u043F\u0440\u0438\u043C\u0435\u0440[.]\u043C\u043A\u0434.",
        "\u043F\u0440\u0438\u043C\u0435\u0440\u3002\u049B\u0430\u0437)" to "\u043F\u0440\u0438\u043C\u0435\u0440[.]\u049B\u0430\u0437)",
    )

    @Test
    fun `a host in other scripts with a look-alike dot is broken`() {
        for ((row, broken) in rows) {
            val sent = OutboundText.neutralise(row, emptySet())
            assertFalse(row in sent, "$row -> $sent")
            assertEquals(broken, sent, row)
            assertLinkSafe(sent, emptySet(), row)
            // Already in the sent form: doing it again changes nothing.
            assertEquals(sent, OutboundText.neutralise(sent, emptySet()), row)
        }
    }

    @Test
    fun `the same host stays when the user trusts it`() {
        val row = "\u30C7\u30FC\u30BF\u3002\u30B3\u30E0/c"
        assertTrue(OutboundText.neutralise(row, setOf("\u30C7\u30FC\u30BF.\u30B3\u30E0")).startsWith("\u30C7\u30FC\u30BF.\u30B3\u30E0/c"))
    }

    @Test
    fun `CJK prose keeps its full stops`() {
        for (text in listOf(
            "\u4ECA\u65E5\u306F\u6674\u308C\u3002\u660E\u65E5\u306F\u96E8\u3002",
            "\u5B8C\u6210\u3002\u4E2D\u56FD\u7684\u5929\u6C14\u5F88\u597D\u3002",
            "\u5B8C\u6210\u3002\u516C\u53F8\u7684\u4E8B\u3002",
            // A ?, # or : after one ends a sentence unless address text follows it.
            "\u4E0B\u4E00\u7AD9\u3002\u65E5\u672C?",
        )) {
            assertEquals(text, OutboundText.neutralise(text, emptySet()), text)
        }
        // A full stop before a whole label that is a top-level domain stays, with a space after it, so no reader joins the two.
        for ((text, sent) in listOf(
            "\u4F8B\u5B50\u3002\u4E2D\u56FD" to "\u4F8B\u5B50\u3002 \u4E2D\u56FD",
            "\u597D\u3002\u4E2D\u56FD\uFF1F" to "\u597D\u3002 \u4E2D\u56FD\uFF1F",
            "\u4F8B\u5B50\u3002\u4E2D\u56FD, \u4E16\u754C" to "\u4F8B\u5B50\u3002 \u4E2D\u56FD, \u4E16\u754C",
            "\u5B8C\u6210\u3002\u516C\u53F8 \u5F88\u597D" to "\u5B8C\u6210\u3002 \u516C\u53F8 \u5F88\u597D",
            "\u597D\u3002\u4E16\u754C\u3002" to "\u597D\u3002 \u4E16\u754C\u3002",
            "\u597D\u3002\u4E2D\u56FD:" to "\u597D\u3002 \u4E2D\u56FD:",
            "\u597D\u3002\u4E2D\u56FD?\u662F\u7684" to "\u597D\u3002 \u4E2D\u56FD?\u662F\u7684",
            "\u597D\u3002\u4E16\u754C# \u4E0B\u4E00\u6B65" to "\u597D\u3002 \u4E16\u754C# \u4E0B\u4E00\u6B65",
        )) {
            assertEquals(sent, OutboundText.neutralise(text, emptySet()), text)
            assertEquals(sent, OutboundText.neutralise(sent, emptySet()), text)
            assertLinkSafe(sent, emptySet(), text)
        }
    }
}

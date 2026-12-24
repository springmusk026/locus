package dev.locus.core.agent.integrations

import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase

/** The lines that say an AI agent wrote something: [email]'s may name the user; [post] (GitHub) never does. */
data class DisclosureLines(val email: String, val post: String) {
    companion object {
        /** The English lines, naming nobody. */
        val ENGLISH = DisclosureLines("Sent by an AI agent", "Posted by an AI agent on behalf of this account's owner")
    }
}

/**
 * What Locus adds to the text the agent sends to other people (docs/design/ai-marks.md): read for every card and every
 * send, null when the user turned it off. The model neither sees nor sets it.
 */
fun interface AgentDisclosure {
    suspend fun lines(): DisclosureLines?

    companion object {
        val Default = AgentDisclosure { DisclosureLines.ENGLISH }
    }
}

/** A mail's text as sent: the line first, so it can't be missed below a long mail. */
internal suspend fun AgentDisclosure.email(body: String): String = withLine(lines()?.email, body)

/**
 * A GitHub text as sent, the line in italics. First, not last: an unclosed code fence or HTML comment in [body] would
 * swallow a line after it.
 */
internal suspend fun AgentDisclosure.post(body: String): String = withLine(lines()?.post?.let { "_${it}_" }, body)

/** [body] under [line], unless it already starts with that very line (a text sent again). */
private fun withLine(line: String?, body: String): String = when {
    line == null -> body
    body.isBlank() -> line
    body.trimStart().lineSequence().first().trim() == line -> body
    else -> "$line\n\n$body"
}

/** One field of an outgoing message on its approval card. */
internal fun sentRow(label: ApprovalPhrase, value: Any, outward: Boolean = false): ApprovalPreview.Row {
    val text = value as? ApprovalLineText
    return ApprovalPreview.Row(label.english, text?.english ?: value.toString(), outward, labelText = ApprovalLineText(label), valueText = text)
}

/** The text of an outgoing message on its card, as it's sent; the start of a very long one (the card shows a few lines, Details the rest). */
internal fun sentText(text: String): ApprovalPreview.Row =
    sentRow(ApprovalPhrase.ROW_MESSAGE, if (text.length > MAX_SHOWN) text.take(MAX_SHOWN).trimEnd() + "…" else text)

private const val MAX_SHOWN = 2_000

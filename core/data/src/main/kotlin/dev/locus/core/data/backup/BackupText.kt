package dev.locus.core.data.backup

import dev.locus.core.agent.AuditRedactor
import dev.locus.core.agent.ScrubAnchors
import dev.locus.core.agent.SecretScrubber

/**
 * What a backup without keys does to the text it copies (#847): the vault's values and the credential patterns
 * [SecretScrubber] knows become `[secret]`; in a call's arguments [AuditRedactor]'s labels say what was there. Text
 * [ScrubAnchors] says can't hold any of it is left as it is, unread, which is most text. Text that is JSON stays JSON
 * of the same shape ([BackupJson]). [extra] are values to take out besides the vault's: in a chat that drafted a
 * connector, what its cleaning removed ([ConnectorProposals]).
 */
internal class BackupText(vault: Collection<String>, extra: Collection<String> = emptyList()) {
    private val known = vault + extra
    private val scrubber = SecretScrubber(known)
    private val redactor = AuditRedactor(known)
    private val anchors = ScrubAnchors(known)

    /** What connector cleaning took out of a call's arguments since the caller last emptied it ([ConnectorProposals]). */
    val removed: MutableSet<String> = linkedSetOf()

    /** Whether [text] could hold anything this takes out; when false, every function here returns it as it is. */
    fun mayHold(text: String?): Boolean = text != null && anchors.mayHold(text)

    /** Free text, or JSON in text (a tool's result, a trigger's settings), cleaned; the same instance when nothing changed. */
    fun text(value: String): String = if (mayHold(value)) BackupJson.text(value, this) else value

    /** Locus's own JSON (a trigger's settings, a transcript, agent-home's lists): its keys and structural values kept. */
    fun own(value: String): String = if (mayHold(value)) BackupJson.text(value, this, own = true) else value

    /** A call's arguments (JSON in a string), with key names taken into account; the same instance when nothing changed. */
    fun arguments(value: String): String = if (mayHold(value)) BackupJson.arguments(value, this) else value

    /** [value] through [SecretScrubber] alone: never JSON-aware, so only for text that isn't JSON. */
    fun scrub(value: String): String = if (mayHold(value)) scrubber.scrub(value) else value

    /** [value] as [AuditRedactor] shows a string in a call's arguments. */
    fun redact(value: String): String = if (mayHold(value)) redactor.text(value) else value
}

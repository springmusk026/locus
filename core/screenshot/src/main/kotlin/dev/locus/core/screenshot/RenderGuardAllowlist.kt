package dev.locus.core.screenshot

/**
 * Render-guard findings that are right as they are, each with its reason
 * (`core/screenshot/src/main/resources/render-guard-allowlist.txt`, docs/design/design-system.md,
 * "The render guard checks the pictures"). An allowed finding is still reported, but never counted
 * against the baseline. The baseline is for debt to pay off; this list is for exceptions that stay.
 *
 * Each line is `rule<TAB>screenshot glob<TAB>control glob<TAB>reason`. The screenshot glob matches the
 * shot's name and variant (`chat-markdown-*`); the control glob matches the control's text, content
 * description or test tag (`*` for any). `*` and `?` are the only wildcards. A line without a reason
 * makes the guard throw.
 */
internal class RenderGuardAllowlist(private val entries: List<Entry>) {

    internal data class Entry(val rule: String, val shot: Regex, val control: Regex, val reason: String)

    /** Why [finding] is allowed, or null when it counts. */
    fun reasonFor(finding: RenderGuard.Finding): String? =
        entries.firstOrNull { it.rule == finding.rule && it.shot.matches(finding.shot) && it.control.matches(finding.control) }?.reason

    companion object {
        const val RESOURCE = "render-guard-allowlist.txt"

        /** The checked-in list, from this module's resources. */
        val checkedIn: RenderGuardAllowlist by lazy {
            val text = RenderGuardAllowlist::class.java.classLoader?.getResource(RESOURCE)?.readText()
            checkNotNull(text) { "Render guard: $RESOURCE is missing from core/screenshot's resources" }
            parse(text)
        }

        fun parse(text: String): RenderGuardAllowlist = RenderGuardAllowlist(
            text.lineSequence().withIndex()
                .filter { (_, line) -> line.isNotBlank() && !line.trimStart().startsWith("#") }
                .map { (i, line) -> entry(i + 1, line) }
                .toList(),
        )

        private fun entry(number: Int, line: String): Entry {
            val p = line.split('\t').map { it.trim() }
            require(p.size == COLUMNS && p.all { it.isNotEmpty() }) {
                "Render guard allowlist, line $number: needs rule<TAB>screenshot glob<TAB>control glob<TAB>reason, " +
                    "every column filled in (a reason above all): \"$line\""
            }
            return Entry(p.first(), glob(p[1]), glob(p[2]), p.last())
        }

        private fun glob(pattern: String) = Regex(
            pattern.split('*').joinToString(".*") { part -> part.split('?').joinToString(".") { Regex.escape(it) } },
            RegexOption.DOT_MATCHES_ALL,
        )

        private const val COLUMNS = 4
    }
}

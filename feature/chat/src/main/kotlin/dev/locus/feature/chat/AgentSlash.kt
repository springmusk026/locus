package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.feature.chat.agents.AgentLogo
import dev.locus.feature.chat.agents.placeLine
import dev.locus.feature.chat.agents.statusLabel
import java.text.Normalizer
import java.util.Locale

/** A `/` word that picks a coding agent (docs/design/unified-agent-chats.md, "Slash commands"): `/codex`, `/agy`. */
@Immutable
internal data class AgentShortcut(val agentId: String, val word: String, val aliases: List<String> = emptyList()) {
    val words: List<String> get() = listOf(word) + aliases
}

/** What's typed picks agents: those listed, the text to keep as the draft once one is picked, and whether `/acp` itself is offered. */
internal data class AgentSlashMatch(val agents: List<AgentShortcut>, val draft: String, val acp: Boolean)

/** The agents' `/` words, and what a box's text matches. Pure. */
internal object AgentShortcuts {
    /** `/acp`: every agent (the model sheet's Coding agents, or the list of them in an agent chat). */
    const val ACP = "acp"

    /** The built-in agents' words, by the registry's id; Antigravity answers to its CLI's name too. */
    private val BUILT_IN = mapOf(
        "claude-acp" to listOf("claude"),
        "codex-acp" to listOf("codex"),
        "antigravity-acp" to listOf("agy", "antigravity"),
        "kiro" to listOf("kiro"),
        "github-copilot-cli" to listOf("copilot"),
        "opencode" to listOf("opencode"),
    )

    private val NOT_SLUG = Regex("[^a-z0-9]+")
    private val MARKS = Regex("\\p{M}+")
    private const val MAX_SLUG = 40

    /** A custom agent's word: its name, lower case, accents dropped, other characters as `-` ("My Agent!" → `my-agent`). */
    fun slug(name: String): String =
        NOT_SLUG.replace(MARKS.replace(Normalizer.normalize(name, Normalizer.Form.NFD), "").lowercase(Locale.ROOT), "-").trim('-').take(MAX_SLUG).trim('-')

    /**
     * The words that aren't free for a custom agent here: Locus's own commands, `/btw`, and the saved prompts' names
     * ([prompts], as their slugs too), so a custom agent never takes a word the user already uses.
     */
    fun reserved(prompts: List<String>, commands: Collection<String> = SlashCommand.entries.flatMap { listOf(it.word) + it.aliases }): Set<String> =
        buildSet {
            addAll(commands)
            add("btw")
            prompts.forEach { add(it.trim().lowercase(Locale.ROOT)); add(slug(it)) }
        }

    /**
     * Each agent's words: the built-ins' own, and a custom agent's [slug], dropped when it collides with a built-in
     * agent's word, `/acp`, anything in [reserved], or an earlier custom agent's.
     */
    fun of(agents: List<ExternalAgentSpec>, reserved: Set<String>): List<AgentShortcut> {
        val builtIn = agents.mapNotNull { a -> BUILT_IN[a.id]?.let { AgentShortcut(a.id, it.first(), it.drop(1)) } }
        val taken = HashSet(builtIn.flatMap { it.words } + ACP + reserved)
        val custom = agents.filter { it.custom }.mapNotNull { a ->
            slug(a.name).takeIf { it.isNotEmpty() && taken.add(it) }?.let { AgentShortcut(a.id, it) }
        }
        return builtIn + custom
    }

    private val BARE = Regex("^/(\\S{0,40})$")
    private val ACP_QUERY = Regex("^/acp[ \\t]+(\\S*)[ \\t]*(.*)$", RegexOption.DOT_MATCHES_ALL)
    private val WORD_THEN_TEXT = Regex("^/(\\S+)[ \\t]+(.*)$", RegexOption.DOT_MATCHES_ALL)

    /**
     * What [text] (the whole box) matches in [shortcuts], or null for nothing:
     * - `/co`: the agents whose word starts with it, and `/acp` when that does (a bare `/` offers `/acp` alone);
     * - `/acp cl…`: the agents whose word or [names] start with `cl`, keeping what follows as the draft;
     * - `/codex fix the build`: Codex, with "fix the build" as the draft.
     * [acpLists]: `/acp` typed whole lists every agent at once (an agent chat, which has no model sheet to open).
     * [acpFree] false: `/acp` is someone else's word here (an agent's own command), so it means nothing to Locus.
     */
    fun match(
        text: String,
        shortcuts: List<AgentShortcut>,
        names: Map<String, String> = emptyMap(),
        acpLists: Boolean = false,
        acpFree: Boolean = true,
    ): AgentSlashMatch? =
        // The three forms never overlap: a bare word has no space, the other two do.
        bare(text, shortcuts, acpLists, acpFree) ?: acpQuery(text, shortcuts, names, acpFree) ?: wordThenText(text, shortcuts)

    private fun bare(text: String, shortcuts: List<AgentShortcut>, acpLists: Boolean, acpFree: Boolean): AgentSlashMatch? =
        BARE.matchEntire(text)?.groupValues?.get(1)?.lowercase(Locale.ROOT)?.let { bareWord(it, shortcuts, acpLists, acpFree) }

    /** `/[q]` typed alone. */
    private fun bareWord(q: String, shortcuts: List<AgentShortcut>, acpLists: Boolean, acpFree: Boolean): AgentSlashMatch? {
        if (q == ACP && acpLists && acpFree) return AgentSlashMatch(shortcuts, "", acp = false).takeIf { shortcuts.isNotEmpty() }
        val agents = if (q.isEmpty()) emptyList() else shortcuts.filter { s -> s.words.any { it.startsWith(q) } }
        val acp = acpFree && ACP.startsWith(q)
        return AgentSlashMatch(agents, "", acp).takeIf { agents.isNotEmpty() || acp }
    }

    private fun acpQuery(text: String, shortcuts: List<AgentShortcut>, names: Map<String, String>, acpFree: Boolean): AgentSlashMatch? =
        ACP_QUERY.matchEntire(text)?.takeIf { acpFree }?.let { m ->
            val q = m.groupValues[1].lowercase(Locale.ROOT)
            val agents = shortcuts.filter { s -> s.words.any { it.startsWith(q) } || names[s.agentId]?.lowercase(Locale.ROOT)?.startsWith(q) == true }
            AgentSlashMatch(agents, m.groupValues[2].trim(), acp = false).takeIf { agents.isNotEmpty() }
        }

    private fun wordThenText(text: String, shortcuts: List<AgentShortcut>): AgentSlashMatch? =
        WORD_THEN_TEXT.matchEntire(text)?.let { m ->
            val word = m.groupValues[1].lowercase(Locale.ROOT)
            shortcuts.firstOrNull { word in it.words }?.let { AgentSlashMatch(listOf(it), m.groupValues[2].trim(), acp = false) }
        }
}

/** The composer's agent words and what they need: the agents' state (for each row) and what a pick does. */
@Immutable
internal class ComposerAgentSlash(
    val shortcuts: List<AgentShortcut>,
    val data: AgentPickerData,
    val temporary: Boolean,
    /** An agent's row was picked, with the text to keep as the draft. */
    val onPick: (agentId: String, draft: String) -> Unit,
    /** `/acp` was picked: the model sheet, Coding agents first. */
    val onAcp: (draft: String) -> Unit,
)

/** Rows for [match] in the `/` list: `/acp`, then each agent with its logo and state, disabled where it can't run here. */
@Composable
internal fun AgentSlashRows(match: AgentSlashMatch, slash: ComposerAgentSlash) {
    if (match.acp) {
        ListRow(
            title = stringResource(R.string.chat_command_title, AgentShortcuts.ACP),
            subtitle = stringResource(R.string.agents_slash_acp),
            subtitleMaxLines = 2,
            onClick = { slash.onAcp(match.draft) },
            enabled = !slash.temporary,
            leading = { IconTile(LocusIcons.Terminal) },
        )
    }
    val byId = slash.data.agents.associateBy { it.spec.id }
    match.agents.forEach { s ->
        val row = byId[s.agentId] ?: return@forEach
        val access = agentAccess(row, slash.data.hasMachines)
        val place = usualPlace(row, slash.data.where)
        ListRow(
            title = stringResource(R.string.chat_command_title, s.word),
            subtitle = listOf(row.spec.name, place?.takeIf { it.hostId != null }?.let { placeLine(it, slash.data.where) } ?: statusLabel(row.status).first).joinToString(" · "),
            subtitleMaxLines = 2,
            onClick = { slash.onPick(s.agentId, match.draft) },
            enabled = !slash.temporary && access.usable,
            leading = { AgentLogo(row.spec, size = IconSize.tile) },
        )
    }
}

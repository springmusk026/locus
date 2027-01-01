package dev.locus.core.data.mcp

import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.home.ServerSkillLine
import dev.locus.core.agent.home.SkillFrontmatter
import dev.locus.core.model.HiddenText
import dev.locus.core.model.McpSkillNames
import dev.locus.core.model.McpSkillPin
import dev.locus.core.model.McpToolPins
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.Skill
import io.modelcontextprotocol.kotlin.sdk.types.SkillResources
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** One file of a server's skill: its [path] in the skill, the address it is read at, and what its bytes must be. */
data class McpSkillFile(val path: String, val uri: String, val digest: String, val size: Long)

/**
 * A skill as an MCP server lists it (docs/design/mcp-connectors.md, "Skills from servers"): SKILL.md's address, its
 * frontmatter and every file. An approval covers all of it ([hash]), so nothing of it is fetched to ask for one.
 */
data class McpSkillDef(
    val uri: String,
    val frontmatter: JsonObject,
    val files: List<McpSkillFile>,
    /** Why Locus doesn't use it; null when it can. */
    val problem: Problem? = null,
) {
    enum class Problem {
        /** The server makes its files up as they are asked for, so there is nothing to hold them to. */
        DYNAMIC,

        /** More than [MAX_FILES] files or [MAX_BYTES] in all. */
        TOO_LARGE,

        /** Its entry breaks the rules for skills: its name, its description or its list of files. */
        INVALID,
    }

    // Worked out once, off the main thread: a server may list a thousand skills, and lists read these for every row.
    val name: String = text("name")

    /** As screens and prompts give it: one line, without hidden characters. */
    val description: String = text("description")

    val bytes: Long = files.sumOf { it.size.coerceIn(0, MAX_BYTES + 1) }

    val hash: String by lazy {
        hashed(
            buildJsonObject {
                put("uri", uri)
                put("frontmatter", McpPinning.canonical(frontmatter))
                put("files", JsonArray(files.sortedBy { it.uri }.map { JsonArray(listOf(JsonPrimitive(it.uri), JsonPrimitive(it.digest), JsonPrimitive(it.size))) }))
            },
        )
    }

    private fun raw(field: String) = (frontmatter[field] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun text(field: String) = HiddenText.strip(raw(field).take(MAX_TEXT)).replace(SPACES, " ").trim()

    /** Whether SKILL.md's own fields ([front]) are the ones the entry gave: the same ones, and the same words where they are text. */
    fun saysTheSame(front: Map<String, String>): Boolean = front.keys == frontmatter.keys && frontmatter.all { (key, value) ->
        value !is JsonPrimitive || !value.isString || value.content.replace(SPACES, " ").trim() == front.getValue(key).replace(SPACES, " ").trim()
    }

    /** The name and description follow the rules for a skill's, and its folder has its name. */
    private fun wellNamed(): Boolean =
        uri.endsWith("/$SKILL_MD") && uri.removeSuffix("/$SKILL_MD").substringAfterLast('/') == name && frontmatter["name"] == JsonPrimitive(name) &&
            raw("description").length <= MAX_TEXT && SkillFrontmatter.problem(frontmatter.mapValues { text(it.key) }) == null

    /** Every file is in the skill's folder, listed once, and has a SHA-256 and a size; SKILL.md is one of them. */
    private fun wellListed(): Boolean {
        val folder = uri.removeSuffix(SKILL_MD)
        return files.any { it.uri == uri } && files.distinctBy { it.uri }.size == files.size &&
            files.all { it.uri == folder + it.path && it.size >= 0 && DIGEST.matches(it.digest) && inFolder(it.path) }
    }

    private fun inFolder(path: String) = path.length <= MAX_PATH && path.split('/').none { it.isEmpty() || it == "." || it == ".." } && path.none { it.isISOControl() || it in "<>" } && HiddenText.count(path) == 0

    @OptIn(ExperimentalMcpApi::class)
    companion object {
        const val SKILL_MD = "SKILL.md"

        /** What the extension asks a client to take at least. */
        const val MAX_FILES = 512
        const val MAX_BYTES = 16L * 1024 * 1024

        /** Longer than any real file's: the path is shown to the user and told to the model. */
        const val MAX_PATH = 256

        /** How much of a name or description is looked at; more than either may have. */
        private const val MAX_TEXT = 4_000

        private val DIGEST = Regex("sha256:[0-9a-f]{64}")
        private val SPACES = Regex("\\s+")

        fun of(skill: Skill): McpSkillDef {
            val folder = skill.uri.removeSuffix(SKILL_MD)
            val listed = (skill.resources as? SkillResources.Manifest)?.files
            // One with too many is never used, so the rest isn't kept.
            val def = McpSkillDef(skill.uri, skill.frontmatter, listed.orEmpty().take(MAX_FILES + 1).map { McpSkillFile(it.uri.removePrefix(folder), it.uri, it.digest, it.size) })
            return def.copy(
                problem = when {
                    listed == null -> Problem.DYNAMIC
                    !def.wellNamed() || !def.wellListed() -> Problem.INVALID
                    def.files.size > MAX_FILES || def.bytes > MAX_BYTES -> Problem.TOO_LARGE
                    else -> null
                },
            )
        }
    }
}

/** A skill on a connector's page: as the server lists it now ([def]; null when it was approved earlier and isn't listed), as it was approved ([pin]), and what that makes it. */
data class McpServerSkill(
    val uri: String,
    val label: String,
    val def: McpSkillDef?,
    val pin: McpSkillPin?,
    val state: State,
    /** The connector had another address or command when the skill was approved. */
    val moved: Boolean = false,
) {
    enum class State {
        NEW,
        APPROVED,

        /** Something of it isn't as the user approved it; it is held back until they look. */
        CHANGED,

        /** It came with a backup, or Locus's record of it was changed outside Locus. */
        REVIEW,

        /** Locus doesn't use it ([McpSkillDef.problem]). */
        UNUSABLE,
    }

    val description: String get() = def?.description ?: pin?.description.orEmpty()
    val fileCount: Int get() = def?.files?.size ?: pin?.files?.size ?: 0
    val bytes: Long get() = def?.bytes ?: pin?.bytes ?: 0

    /** It was approved, and waits for the user. */
    val waiting: Boolean get() = state == State.CHANGED || state == State.REVIEW

    /** What became of [file] since the approval; null when it is as it was, or there is nothing to compare it with. */
    fun changeOf(file: McpSkillFile): PendingTool.Change? = when {
        state != State.CHANGED -> null
        file.path !in pin?.files.orEmpty() -> PendingTool.Change.NEW
        pin?.files?.get(file.path) != McpSkillRules.short(file.digest) -> PendingTool.Change.CHANGED
        else -> null
    }

    /** The approved files the server no longer lists. */
    val gone: List<String> get() = if (def == null) emptyList() else pin?.files?.keys.orEmpty().minus(def.files.map { it.path }.toSet()).sorted()
}

/** The rules for approving servers' skills, without storage or connections. */
internal object McpSkillRules {
    private const val SHORT = 12
    private const val SUFFIX = 6

    /** Where [connector] gets its skills: an approval doesn't go along to another address or command. */
    fun place(connector: Connector): String {
        val local = connector.local
        val parts = if (local == null) listOf(connector.baseUrl) else listOf(local.command) + local.args + local.env.map { it.name }
        return hashed(JsonArray(parts.map(::JsonPrimitive)))
    }

    fun short(digest: String): String = digest.removePrefix("sha256:").take(SHORT)

    fun pin(def: McpSkillDef, place: String, label: String) =
        McpSkillPin(def.hash, place, label, def.description, def.files.associate { it.path to short(it.digest) }, def.bytes)

    /** [defs], and the approved skills not among them, as they stand against [pins]. */
    fun states(defs: List<McpSkillDef>, pins: Map<String, McpSkillPin>, place: String): List<McpServerSkill> {
        val listed = defs.distinctBy { it.uri }
        val names = listed.groupingBy { it.name }.eachCount()
        val here = listed.map { def ->
            val pin = pins[def.uri]
            McpServerSkill(def.uri, pin?.label ?: label(def, names.getValue(def.name) > 1, pins), def, pin, state(def, pin, place), moved = pin != null && pin.server != place)
        }
        val others = (pins - listed.map { it.uri }.toSet()).map { (uri, pin) -> McpServerSkill(uri, pin.label, null, pin, state(null, pin, place), moved = pin.server != place) }
        return here + others
    }

    private fun state(def: McpSkillDef?, pin: McpSkillPin?, place: String): McpServerSkill.State = when {
        def?.problem != null -> McpServerSkill.State.UNUSABLE
        pin == null -> McpServerSkill.State.NEW
        pin.hash.isEmpty() -> McpServerSkill.State.REVIEW
        pin.server != place || (def != null && def.hash != pin.hash) -> McpServerSkill.State.CHANGED
        else -> McpServerSkill.State.APPROVED
    }

    /** [def]'s name, with a piece of its address's hash behind it when the server has another skill of that name: both are shown, neither takes the other's place. */
    private fun label(def: McpSkillDef, shared: Boolean, pins: Map<String, McpSkillPin>): String {
        val taken = shared || pins.any { (uri, pin) -> uri != def.uri && pin.label == def.name }
        return if (taken) def.name + "~" + hashed(JsonPrimitive(def.uri)).removePrefix("sha256:").take(SUFFIX) else def.name
    }

    /** The approved skills of [connectors] as a new chat's prompt lists them, without the ones known to wait for a review. */
    fun lines(pins: McpToolPins, connectors: List<Connector>): List<ServerSkillLine> = connectors.flatMap { c ->
        pins.skills[c.id].orEmpty().values.filter { it.hash.isNotEmpty() && it.server == place(c) }
            .map { ServerSkillLine(c.id, McpSkillNames.of(c.id, it.label), c.shownName, it.description) }
    }
}

package dev.locus.core.agent.home

import dev.locus.core.agent.PromptBudget
import dev.locus.core.model.FileTrees
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.McpSkillNames
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.ServiceAddress
import dev.locus.core.model.outsideLabel
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files

/**
 * What the agent learns and builds over time, kept in plain files the user can inspect:
 *
 * ```
 * home/
 *   IDENTITY.md, SOUL.md,       persona files the user writes (name, personality, who they are,
 *   USER.md, AGENTS.md          house rules), loaded into every new chat
 *   PROFILE.md, .profile.json   "About you": what Locus noted about the user, and each line's origin
 *                               ([ProfileStore]); loaded into new chats that use general memory
 *   memory/MEMORY.md           index, one line per topic, loaded into every new chat
 *   memory/.proposals.json      lessons a tainted reflection queued for review ([LessonProposals])
 *   memory/<topic>.md           details, read on demand
 *   skills/<name>/SKILL.md      active skills (Agent Skills format, agentskills.io)
 *   skills-drafts/<name>/       skills the agent proposed or the user imported, waiting for review
 *     .locus-source.json        where an imported skill came from (GitHub link and ref, or zip name)
 *   connectors/<id>.json        active connectors (HTTP APIs, remote and local MCP servers)
 *   connectors-drafts/<id>.json connectors the agent proposed, waiting for review
 *   agents/<name>/AGENT.md      helper (sub-agent) definitions: frontmatter + system prompt body
 *   agents-drafts/<name>/       helper definitions the agent proposed, waiting for review
 *   persona-drafts/<FILE>.md    persona files changed outside Locus, held for the user's review
 *   history/                    every replaced or removed version, for rollback
 *   history/approved/           a copy of each approved skill, helper and persona file ([InstructionSeal])
 * ```
 *
 * It lives outside the workspace on purpose: the agent can only change skills and connectors
 * through tools that produce drafts, never by editing files directly.
 */
class AgentHome(
    val dir: File,
    /** Seals which connectors the user approved; null (tests) trusts the files as they are. */
    private val connectorSeal: ConnectorSeal? = null,
    /**
     * Seals which skills, helper definitions and persona files the user approved; null (tests) trusts
     * the files as they are. See docs/design/linux-isolation.md, "Sealed instructions".
     */
    private val instructionSeal: InstructionSeal? = null,
    /**
     * SQLite for the memory search index (the bundled driver in the app). Null (most tests) searches
     * by scanning the notes instead. See docs/design/memory-search.md.
     */
    private val sqlite: androidx.sqlite.SQLiteDriver? = null,
    /** Where the search indexes live: derived data, outside agent-home so backups skip it. */
    private val indexDir: File? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val memoryDir = File(dir, "memory")
    val skillsDir = File(dir, "skills")
    val skillDraftsDir = File(dir, "skills-drafts")
    val connectorsDir = File(dir, "connectors")
    val connectorDraftsDir = File(dir, "connectors-drafts")
    val agentsDir = File(dir, "agents")
    val agentDraftsDir = File(dir, "agents-drafts")
    val personaDraftsDir = File(dir, "persona-drafts")
    private val historyDir = File(dir, "history")

    init {
        // With the temporary files a process that died mid-write left gone, before anything lists, reads or seals the folders.
        AtomicTemps.prepare(dir, listOf(memoryDir, skillsDir, skillDraftsDir, connectorsDir, connectorDraftsDir, agentsDir, agentDraftsDir, historyDir))
    }

    // ---- Memory ---------------------------------------------------------------------------------

    data class MemoryTopic(
        val name: String,
        val summary: String,
        val content: String,
        val modified: Long,
        /** Who saved the current version, from which chat, and whether the run had read outside content. Null for older notes. */
        val provenance: MemoryProvenance? = null,
    )

    /** One search index per memory, kept open for the process. */
    private val indexes = java.util.concurrent.ConcurrentHashMap<String, MemorySearchIndex>()

    private fun indexFor(kind: String): MemorySearchIndex? {
        val driver = sqlite ?: return null
        val dir = indexDir ?: return null
        return indexes.getOrPut(kind) { MemorySearchIndex(driver, File(dir, kind.replace('/', '_') + ".db")) }
    }

    /** The user's general memory, `memory/`. */
    val globalMemory = MemoryStore(memoryDir, "memory", ::archive, clock, indexFor("memory"))

    /** "About you": what Locus noted about the user from their own words (docs/design/learning.md). */
    val profile = ProfileStore(File(dir, LearnedProfile.FILE), File(dir, ".profile.json"), ::archive, clock)

    /** Lessons the after-task reflection queued after a run that read outside content, for the user to review. */
    val lessonProposals = LessonProposals(File(memoryDir, ".proposals.json"))

    /** Opens the general memory's search index, rebuilding it if it's missing or stale (at app start, off the main thread). */
    fun openMemoryIndex() {
        globalMemory.syncIndex()
    }

    /** Projects' own files: `projects/<id>/AGENTS.md` and `projects/<id>/memory/`. */
    val projectsDir = File(dir, "projects")

    /** A project's folder in agent-home; ids are Locus's own UUIDs, anything else is refused. */
    fun projectDir(projectId: String): File {
        require(PROJECT_ID.matches(projectId)) { "Not a project id: $projectId" }
        return File(projectsDir, projectId)
    }

    /** A project's own memory. */
    fun projectMemory(projectId: String): MemoryStore =
        MemoryStore(File(projectDir(projectId), "memory"), "projects/$projectId/memory", ::archive, clock, indexFor("projects/$projectId/memory"))

    /** A project's memory topics, newest first; empty (and nothing created) when it has saved none. */
    fun projectMemoryTopics(projectId: String): List<MemoryTopic> =
        if (File(projectDir(projectId), "memory").isDirectory) projectMemory(projectId).memoryTopics() else emptyList()

    /** [searchMemory] in a project's own memory; empty (and nothing created) when it has none, or is gone. */
    fun searchProjectMemory(projectId: String, query: String, limit: Int): List<MemoryHit> =
        if (File(projectDir(projectId), "memory").isDirectory) projectMemory(projectId).searchMemory(query, limit) else emptyList()

    /**
     * Moves [topic] from a project's memory to general memory, keeping its summary and provenance
     * (a note saved while reading outside content stays flagged). A general note of the same name is
     * replaced; both old versions go to history. False when the project has no such topic.
     */
    fun moveProjectMemoryToGlobal(projectId: String, topic: String): Boolean {
        val from = projectMemoryTopics(projectId).firstOrNull { it.name == topic } ?: return false
        val p = from.provenance
        globalMemory.saveMemory(from.name, from.summary, from.content, p?.by, p?.chatId, p?.taintedBy.orEmpty())
        projectMemory(projectId).forgetMemory(from.name)
        return true
    }

    /** The project's instructions (its AGENTS.md); empty when there are none. */
    fun projectInstructions(projectId: String): String =
        File(projectDir(projectId), PROJECT_INSTRUCTIONS).takeIf { it.isFile }?.readText()?.trim().orEmpty()

    /** Replaces the project's instructions; the old version goes to history. Applies to new chats only. */
    fun writeProjectInstructions(projectId: String, content: String) {
        val file = File(projectDir(projectId).apply { mkdirs() }, PROJECT_INSTRUCTIONS)
        if (file.exists()) archive(file, "projects/$projectId")
        if (content.isBlank()) file.delete() else writeAtomically(file, content.trim() + "\n")
    }

    /** Removes a project's instructions and memory (kept in history). */
    fun removeProject(projectId: String) {
        val dir = projectDir(projectId)
        // Its search index is derived from the notes: closed and deleted with them (also one left by an earlier run).
        indexFor("projects/$projectId/memory")?.delete()
        indexes.remove("projects/$projectId/memory")
        lessonProposals.dropProject(projectId)
        if (dir.exists()) {
            archive(dir, "projects")
            FileTrees.delete(dir)
        }
    }

    /**
     * The memory a chat's tools use: global memory outside projects; in a project, the project's
     * memory, falling back to global memory for reads unless the scope is project-only.
     */
    fun memory(scope: ChatScopeSpec?): MemoryView = when {
        scope == null -> MemoryView(globalMemory, null)
        scope.memory == MemoryScope.PROJECT_ONLY -> MemoryView(projectMemory(scope.projectId), null)
        else -> MemoryView(projectMemory(scope.projectId), globalMemory)
    }

    fun memoryIndex(): String = globalMemory.memoryIndex()

    fun memoryTopics(): List<MemoryTopic> = globalMemory.memoryTopics()

    fun readMemory(topic: String): String? = globalMemory.readMemory(topic)

    fun saveMemory(
        topic: String,
        summary: String,
        content: String,
        by: String? = null,
        chatId: String? = null,
        taintedBy: Collection<String> = emptyList(),
    ): Boolean = globalMemory.saveMemory(topic, summary, content, by, chatId, taintedBy)

    fun forgetMemory(topic: String): Boolean = globalMemory.forgetMemory(topic)

    fun searchMemory(query: String, limit: Int = 8): List<MemoryHit> = globalMemory.searchMemory(query, limit)

    // ---- Skills ---------------------------------------------------------------------------------

    data class Skill(
        val name: String,
        val description: String,
        val body: String,
        val files: List<String>,
        val draft: Boolean,
        /** Set for imported skills: where they came from. */
        val source: SkillSource? = null,
        /** The whole SKILL.md as written, frontmatter included, for review. */
        val raw: String = "",
        /** Its security manifest; [SkillManifest.declared] false for a skill that doesn't declare one. */
        val manifest: SkillManifest = SkillManifest.UNDECLARED,
        /** Why the manifest on disk didn't parse (it then declares nothing at all: fail closed). */
        val manifestProblem: String? = null,
        /** Locus inferred the manifest of this agent-drafted skill from its text; the user should check it. */
        val manifestInferred: Boolean = false,
        /**
         * A draft held for review because the active skill was changed outside Locus ([InstructionSeal]).
         * Locus doesn't use it; the last approved version, when one was kept, is active instead.
         */
        val changedOutside: Boolean = false,
    )

    fun skills(): List<Skill> {
        if (!verify(InstructionSet.SKILLS)) return emptyList()
        return loadSkills(skillsDir, draft = false)
    }

    /** Drafts, including skills held here because they were changed outside Locus ([Skill.changedOutside]). */
    fun skillDrafts(): List<Skill> {
        verify(InstructionSet.SKILLS)
        return loadSkills(skillDraftsDir, draft = true)
    }

    fun skill(name: String): Skill? {
        if (!verify(InstructionSet.SKILLS)) return null
        return namedDir(skillsDir, name)?.let { loadSkill(it, draft = false) }
    }

    /** A file bundled with active skill [name] (skill_read_file); null for a bad name or a path outside the skill's folder. */
    fun skillFile(name: String, path: String): String? {
        if (!verify(InstructionSet.SKILLS)) return null
        val root = namedDir(skillsDir, name) ?: return null
        val file = File(root, path).canonicalFile
        if (!file.path.startsWith(root.path + File.separator) || !file.isFile) return null
        return file.readText()
    }

    fun hasSkill(name: String): Boolean {
        if (!verify(InstructionSet.SKILLS)) return false
        return namedDir(skillsDir, name)?.let { File(it, "SKILL.md").isFile } == true
    }

    fun hasSkillDraft(name: String): Boolean = namedDir(skillDraftsDir, name)?.let { File(it, "SKILL.md").isFile } == true

    /** The bytes of a file in an active skill or a draft, for review; null outside the skill's folder. */
    fun skillFileBytes(name: String, path: String, draft: Boolean): ByteArray? {
        if (!verify(InstructionSet.SKILLS) && !draft) return null
        val root = namedDir(if (draft) skillDraftsDir else skillsDir, name) ?: return null
        val file = File(root, path).canonicalFile
        if (!file.path.startsWith(root.path + File.separator) || !file.isFile) return null
        return file.readBytes()
    }

    /**
     * Saves an imported skill as a draft named [name] (the bundle's own name, or a new one the user
     * chose to avoid a clash). It is never activated here: the user approves it in Library → Skills,
     * and approving over an active skill of the same name keeps the old one in history.
     */
    fun draftImportedSkill(bundle: SkillBundle, name: String = bundle.name) {
        require(SKILL_NAME.matches(name)) { "Skill names use lowercase letters, digits and single hyphens (max 64), e.g. \"weekly-report\"." }
        val dir = requireNamedDir(skillDraftsDir, name, "skill")
        val targets = bundle.files.mapKeys { (path, _) -> HomeFiles.skillTarget(dir, path) }
        FileTrees.delete(dir)
        dir.mkdirs()
        targets.forEach { (target, bytes) ->
            target.parentFile?.mkdirs()
            writeAtomically(target, bytes)
        }
        writeAtomically(File(dir, "SKILL.md"), if (name == bundle.name) bundle.skillMd else SkillFrontmatter.rename(bundle.skillMd, name))
        writeAtomically(File(dir, SkillImport.SOURCE_FILE), json.encodeToString(SkillSource.serializer(), bundle.source))
    }

    /**
     * Writes a draft. It does nothing until the user approves it with [approveSkill]. Its manifest is
     * inferred from what its text uses ([SkillManifestInference]) and marked as inferred, so the user
     * checks it in Library → Skills along with the rest.
     */
    fun draftSkill(name: String, description: String, body: String, files: Map<String, String>) {
        require(SKILL_NAME.matches(name)) { "Skill names use lowercase letters, digits and single hyphens (max 64), e.g. \"weekly-report\"." }
        require(description.isNotBlank() && description.length <= 1024) { "Description must be 1–1024 characters." }
        val dir = requireNamedDir(skillDraftsDir, name, "skill")
        // Checked before the draft that's there is replaced.
        val targets = files.mapKeys { (path, _) -> HomeFiles.skillTarget(dir, path) }
        FileTrees.delete(dir)
        dir.mkdirs()
        val manifest = SkillManifestInference.infer(body, files)
        writeAtomically(File(dir, "SKILL.md"), skillMarkdown(name, description, body, manifest))
        writeAtomically(File(dir, INFERRED_FILE), "Locus inferred this skill's manifest from its text.\n")
        targets.forEach { (target, content) ->
            target.parentFile?.mkdirs()
            writeAtomically(target, content)
        }
    }

    /** Activates a draft (one held because it was changed outside Locus too: approving it is the user's choice). */
    fun approveSkill(name: String) = changing(InstructionSet.SKILLS) {
        val draft = requireNamedDir(skillDraftsDir, name, "skill")
        val target = requireNamedDir(skillsDir, name, "skill")
        check(draft.isDirectory) { "There's no draft “$name” any more." }
        File(draft, InstructionSeal.CHANGED_FILE).delete()
        if (FileTrees.exists(target)) archive(target, "skills")
        FileTrees.delete(target)
        check(draft.renameTo(target)) { "Could not activate skill $name" }
    }

    fun rejectSkill(name: String) {
        FileTrees.delete(requireNamedDir(skillDraftsDir, name, "skill"))
    }

    fun removeSkill(name: String) = changing(InstructionSet.SKILLS) {
        val dir = requireNamedDir(skillsDir, name, "skill")
        if (FileTrees.exists(dir)) archive(dir, "skills")
        FileTrees.delete(dir)
    }

    private fun loadSkills(root: File, draft: Boolean) =
        root.listFiles { f -> f.isDirectory && !Files.isSymbolicLink(f.toPath()) }.orEmpty().mapNotNull { loadSkill(it, draft) }.sortedBy { it.name }

    private fun loadSkill(dir: File, draft: Boolean): Skill? {
        val md = File(dir, "SKILL.md").takeIf { it.isFile }?.readText() ?: return null
        val (front, body) = splitFrontmatter(md)
        val name = front["name"] ?: dir.name
        val files = dir.walkTopDown().filter { it.isFile && !AtomicTemps.isTemp(it.name) }.map { it.relativeTo(dir).path }
            .filter { it != "SKILL.md" && it != SkillImport.SOURCE_FILE && it != INFERRED_FILE && it != InstructionSeal.CHANGED_FILE }.sorted().toList()
        val source = File(dir, SkillImport.SOURCE_FILE).takeIf { it.isFile }
            ?.let { runCatching { json.decodeFromString(SkillSource.serializer(), it.readText()) }.getOrNull() }
        // Block-scalar descriptions span lines; the catalog in the system prompt keeps one line per skill.
        val description = front["description"].orEmpty().replace(Regex("\\s+"), " ").trim()
        val (manifest, problem) = SkillManifest.read(md)
        return Skill(
            name, description, body.trim(), files, draft, source, md, manifest, problem, File(dir, INFERRED_FILE).isFile,
            changedOutside = draft && File(dir, InstructionSeal.CHANGED_FILE).isFile,
        )
    }

    /** [SkillManifest.contentHash] of a skill's files as they are now (read on demand: it reads every file). */
    fun skillContentHash(name: String, draft: Boolean): String? {
        if (!draft && !verify(InstructionSet.SKILLS)) return null
        val dir = namedDir(if (draft) skillDraftsDir else skillsDir, name) ?: return null
        val md = File(dir, "SKILL.md").takeIf { it.isFile }?.readText() ?: return null
        val files = dir.walkTopDown().filter { it.isFile }.map { it.relativeTo(dir).path }
            .filter { it != "SKILL.md" && !it.startsWith(".locus-") }.associateWith { File(dir, it).readBytes() }
        return SkillManifest.contentHash(md, files)
    }

    /** The manifest of the active skill [name], for [dev.locus.core.agent.SkillScope]; null when there's no such skill. A connector's skill has Locus's own for it. */
    fun skillManifest(name: String): SkillManifest? {
        McpSkillNames.connector(name)?.let { return ServerSkills.manifest(it) }
        if (!verify(InstructionSet.SKILLS)) return null
        val md = File(namedDir(skillsDir, name) ?: return null, "SKILL.md").takeIf { it.isFile }?.readText() ?: return null
        return SkillManifest.read(md).first
    }

    // ---- Connectors -----------------------------------------------------------------------------

    fun connectors(): List<Connector> {
        if (!checkConnectorSeal()) return emptyList()
        return HomeFiles.connectors(connectorsDir)
    }

    /** Every connector, active or drafted; null while the Keystore can't say which are active: that isn't "none". */
    fun allConnectors(): List<Connector>? = if (checkConnectorSeal()) HomeFiles.connectors(connectorsDir) + connectorDrafts() else null

    fun connectorDrafts(): List<Connector> = HomeFiles.connectors(connectorDraftsDir)

    /** The active connector [id]; null for anything that isn't the id of one ([HomeFiles.connector]). */
    fun connector(id: String): Connector? {
        if (!checkConnectorSeal()) return null
        return HomeFiles.readConnector(connectorsDir, id)
    }

    /** Adds a connector the user set up themselves; it is active immediately. */
    @Synchronized
    fun addConnector(connector: Connector) {
        connector.validate(savedAddress = HomeFiles.readConnector(connectorsDir, connector.id)?.baseUrl)
        val target = HomeFiles.requireConnector(connectorsDir, connector.id)
        requireConnectorSeal()
        if (target.exists()) archive(target, "connectors")
        writeAtomically(target, json.encodeToString(Connector.serializer(), connector))
        connectorSeal?.write(connectorsDir)
    }

    /**
     * Saves a connector the agent proposed, for the user's review. It may only name keys of its own:
     * not another connector's (active or drafted), and when it replaces a connector of the same id,
     * that connector's key only for the same address. Otherwise approving it would send a key the
     * user saved for one server to another (docs/design/mcp-connectors.md, "Keys belong to an address").
     */
    fun draftConnector(connector: Connector) {
        connector.validate(savedAddress = HomeFiles.readConnector(connectorDraftsDir, connector.id)?.baseUrl)
        // The checks below read the active connectors: they must be known, not hidden because the Keystore didn't answer.
        requireConnectorSeal()
        val others = (connectors() + connectorDrafts()).filter { it.id != connector.id }
        connector.secretNames.forEach { name ->
            others.firstOrNull { name in it.secretNames }?.let {
                throw IllegalArgumentException("“$name” is the key of the connector “${it.id}”. Name a new secret, e.g. “${connector.id}-token”; the user enters its value in Library → Connectors.")
            }
        }
        connector(connector.id)?.takeIf { it.local == null && connector.local == null }?.let { current ->
            val reused = connector.secretNames.intersect(current.secretNames.toSet())
            require(reused.isEmpty() || ConnectorKeys.origin(current.baseUrl) == ConnectorKeys.origin(connector.baseUrl)) {
                "“${reused.first()}” was saved for ${current.host}, so it can't be sent to ${connector.host}. Name a new secret, e.g. “${connector.id}-key”."
            }
        }
        writeAtomically(HomeFiles.requireConnector(connectorDraftsDir, connector.id), json.encodeToString(Connector.serializer(), connector))
    }

    @Synchronized
    fun approveConnector(id: String) {
        requireConnectorSeal()
        val draft = HomeFiles.requireConnector(connectorDraftsDir, id)
        val target = HomeFiles.requireConnector(connectorsDir, id)
        // Before anything is touched: approving again, once the draft is gone, leaves the active connector alone.
        check(draft.isFile) { "There's no draft “$id” any more." }
        checkNotNull(HomeFiles.readConnector(connectorDraftsDir, id)) { "The draft “$id” can't be read." }.requireNoUserInfo()
        if (target.exists()) archive(target, "connectors")
        // The rename replaces the active file in one step.
        check(draft.renameTo(target)) { "Could not activate connector $id" }
        connectorSeal?.write(connectorsDir)
    }

    /**
     * Sends active connectors the user didn't approve (added or changed outside Locus: they fail the
     * [ConnectorSeal]) back to drafts, where Library offers them for review, and reports them. Runs
     * before every read and write of active connectors, so a write never seals what it didn't check.
     */
    @Synchronized
    private fun checkConnectorSeal(): Boolean {
        // The Keystore can't be used just now (null): nothing is known. The connectors stay where they are, unused until it can.
        val unapproved = connectorSeal?.let { it.unapprovedOrUnknown(connectorsDir) ?: return false }
        if (!unapproved.isNullOrEmpty()) {
            unapproved.forEach { id ->
                val file = File(connectorsDir, "$id.json")
                val draft = File(connectorDraftsDir, "$id.json")
                archive(file, "connectors")
                if (draft.exists() || !file.renameTo(draft)) file.delete()
            }
            connectorSeal?.write(connectorsDir)
            connectorSeal?.report(unapproved)
        }
        return true
    }

    /** [checkConnectorSeal] before a change, which is then sealed: refused while the Keystore can't be used. */
    private fun requireConnectorSeal() {
        check(checkConnectorSeal()) { KEY_UNAVAILABLE }
    }

    fun rejectConnector(id: String) {
        HomeFiles.requireConnector(connectorDraftsDir, id).delete()
    }

    @Synchronized
    fun removeConnector(id: String) {
        requireConnectorSeal()
        val file = HomeFiles.requireConnector(connectorsDir, id)
        if (file.exists()) archive(file, "connectors")
        file.delete()
        connectorSeal?.write(connectorsDir)
    }

    // ---- Helper (sub-agent) definitions ------------------------------------------------------------

    /**
     * A helper the user (or the agent, as a draft) defined: `agents/<name>/AGENT.md` with frontmatter
     * (name, description, tools, model, maxSteps, effort, background) and the helper's instructions as
     * the body. Definitions only narrow what a helper may do: tools outside [tools] are denied, and the
     * user's own per-tool settings still apply.
     */
    data class AgentDefinition(
        val name: String,
        val description: String,
        /** Tool names, or prefixes ending in `*` (`browser_*`). */
        val tools: List<String>,
        /** "inherit" (the chat's model), "helper" (the helper model) or a model id on the chat's provider. */
        val model: String = "inherit",
        val maxSteps: Int? = null,
        /** off, low, medium, high or max; null follows the provider. */
        val effort: String? = null,
        val background: Boolean = false,
        val body: String,
        val draft: Boolean = false,
        /** A draft held for review because the active definition was changed outside Locus ([InstructionSeal]). */
        val changedOutside: Boolean = false,
        /**
         * A draft's outside sources: what the run that drafted it had read (docs/design/taint.md), as provider and task drafts
         * record them, for the Helpers review's warning. Kept beside AGENT.md ([AgentDraftTaint]), never in it, and
         * dropped on approval; always empty for an active helper.
         */
        val taintSources: List<String> = emptyList(),
    )

    fun agents(): List<AgentDefinition> {
        if (!verify(InstructionSet.HELPERS)) return emptyList()
        return loadAgents(agentsDir, draft = false)
    }

    /** Drafts, including definitions held here because they were changed outside Locus. */
    fun agentDrafts(): List<AgentDefinition> {
        verify(InstructionSet.HELPERS)
        return loadAgents(agentDraftsDir, draft = true)
    }

    fun agent(name: String): AgentDefinition? {
        if (!verify(InstructionSet.HELPERS)) return null
        return namedDir(agentsDir, name)?.let { loadAgent(it, draft = false) }
    }

    /**
     * Writes a draft; it does nothing until the user approves it with [approveAgent]. A draft already waiting under
     * that name (one the agent proposed, or a change held because it was made outside Locus) is never replaced: this
     * throws [AgentDraftWaiting] and leaves it as it was, so a later call can't swap what the user meant to
     * approve (#708). The user discards it with [rejectAgent] first. [AgentDefinition.taintSources] are recorded
     * beside AGENT.md for the review. Under the lock that holds changed helpers as drafts, so two chats drafting
     * the same name at once save one draft and refuse the other.
     */
    fun draftAgent(definition: AgentDefinition) = synchronized(instructionLock) {
        validateAgent(definition)
        val dir = requireNamedDir(agentDraftsDir, definition.name, "helper")
        if (File(dir, "AGENT.md").isFile) throw AgentDraftWaiting(definition.name)
        // A leftover folder with no AGENT.md isn't listed for review, so nothing the user could approve is lost.
        FileTrees.delete(dir)
        // The outside-content mark first: a crash in between never leaves a draft that looks clean.
        AgentDraftTaint.write(dir.apply { mkdirs() }, definition.taintSources)
        writeAtomically(File(dir, "AGENT.md"), agentMarkdown(definition))
    }

    /** Adds or replaces a definition the user wrote themselves; active immediately. */
    fun saveAgent(definition: AgentDefinition) = changing(InstructionSet.HELPERS) {
        validateAgent(definition)
        val dir = requireNamedDir(agentsDir, definition.name, "helper")
        if (FileTrees.exists(dir)) archive(dir, "agents")
        FileTrees.delete(dir)
        dir.mkdirs()
        writeAtomically(File(dir, "AGENT.md"), agentMarkdown(definition))
    }

    /** Activates a draft (one held because it was changed outside Locus too: approving it is the user's choice). */
    fun approveAgent(name: String) = changing(InstructionSet.HELPERS) {
        val draft = requireNamedDir(agentDraftsDir, name, "helper")
        val target = requireNamedDir(agentsDir, name, "helper")
        check(draft.isDirectory) { "There's no draft “$name” any more." }
        File(draft, InstructionSeal.CHANGED_FILE).delete()
        if (FileTrees.exists(target)) archive(target, "agents")
        FileTrees.delete(target)
        check(draft.renameTo(target)) { "Could not activate helper $name" }
        // The outside-content mark is for the review only; the active helper carries none. Dropped only once the
        // rename worked, so a draft still waiting after a failed approval keeps it.
        AgentDraftTaint.drop(target)
    }

    fun rejectAgent(name: String) {
        FileTrees.delete(requireNamedDir(agentDraftsDir, name, "helper"))
    }

    fun removeAgent(name: String) = changing(InstructionSet.HELPERS) {
        val dir = requireNamedDir(agentsDir, name, "helper")
        if (FileTrees.exists(dir)) archive(dir, "agents")
        FileTrees.delete(dir)
    }

    private fun loadAgents(root: File, draft: Boolean) =
        root.listFiles { f -> f.isDirectory && !Files.isSymbolicLink(f.toPath()) }.orEmpty().mapNotNull { loadAgent(it, draft) }.sortedBy { it.name }

    private fun loadAgent(dir: File, draft: Boolean): AgentDefinition? {
        val md = File(dir, "AGENT.md").takeIf { it.isFile }?.readText() ?: return null
        val (front, body) = splitFrontmatter(md)
        return AgentDefinition(
            name = front["name"]?.takeIf { SKILL_NAME.matches(it) } ?: dir.name,
            description = front["description"].orEmpty(),
            tools = front["tools"].orEmpty().trim('[', ']').split(',').map { it.trim().trim('"', '\'') }.filter { it.isNotEmpty() },
            model = front["model"]?.takeIf { it.isNotBlank() } ?: "inherit",
            maxSteps = front["maxSteps"]?.toIntOrNull(),
            effort = front["effort"]?.lowercase()?.takeIf { it in AGENT_EFFORTS },
            background = front["background"]?.lowercase() == "true",
            body = body.trim(),
            draft = draft,
            changedOutside = draft && File(dir, InstructionSeal.CHANGED_FILE).isFile,
            taintSources = if (draft) AgentDraftTaint.read(dir) else emptyList(),
        )
    }

    // ---- Persona --------------------------------------------------------------------------------

    /**
     * Who the agent is and who it works for, as files the user writes (onboarding, then any time).
     * Names and roles follow OpenClaw's workspace files (docs.openclaw.ai/concepts/agent-workspace):
     * IDENTITY.md (name and vibe), SOUL.md (persona, tone, boundaries), USER.md (the user) and
     * AGENTS.md (operating rules). Every new conversation reads them through [snapshot].
     */
    enum class PersonaFile(val fileName: String, val tag: String) {
        IDENTITY("IDENTITY.md", "identity"),
        SOUL("SOUL.md", "soul"),
        USER("USER.md", "user_profile"),
        AGENTS("AGENTS.md", "operating_rules"),
    }

    /** A persona file as the user last approved it; a version changed outside Locus is never returned ([personaChanges]). */
    fun readPersona(file: PersonaFile): String {
        if (!verify(InstructionSet.PERSONA)) return ""
        return File(dir, file.fileName).takeIf { it.isFile && !FileTrees.isLink(it) }?.readText()?.trim().orEmpty()
    }

    /** Writes one persona file; blank content removes it. The old version goes to history. */
    fun writePersona(file: PersonaFile, content: String) = changing(InstructionSet.PERSONA) {
        val target = File(dir, file.fileName)
        if (target.isFile && target.readText().trim() == content.trim()) return@changing
        if (FileTrees.exists(target)) archive(target, "persona")
        if (content.isBlank()) FileTrees.delete(target) else writeAtomically(target, content.trim() + "\n")
    }

    /**
     * Persona files that were changed outside Locus, with the changed text, held in `persona-drafts/`
     * until the user keeps or discards the change. Meanwhile Locus uses the version the user approved
     * (or none, when no copy of it was kept).
     */
    fun personaChanges(): Map<PersonaFile, String> {
        verify(InstructionSet.PERSONA)
        return PersonaFile.entries.mapNotNull { f ->
            File(personaDraftsDir, f.fileName).takeIf { it.isFile && !FileTrees.isLink(it) }?.let { f to it.readText() }
        }.toMap()
    }

    /** The user read a persona change made outside Locus and keeps it: it becomes the approved version. */
    fun keepPersonaChange(file: PersonaFile) = synchronized(instructionLock) {
        val held = File(personaDraftsDir, file.fileName)
        check(held.isFile && !FileTrees.isLink(held)) { "That change isn't waiting for review any more." }
        writePersona(file, held.readText())
        FileTrees.delete(held)
    }

    /** The user discards a persona change made outside Locus; the approved version stays. */
    fun discardPersonaChange(file: PersonaFile) {
        val held = File(personaDraftsDir, file.fileName)
        if (FileTrees.exists(held)) archive(held, "persona-changes")
        FileTrees.delete(held)
    }

    /** The name the user gave the agent in IDENTITY.md, or "Locus". */
    fun agentName(): String = nameIn(readPersona(PersonaFile.IDENTITY)) ?: DEFAULT_NAME

    // ---- Snapshot for new conversations ---------------------------------------------------------

    /**
     * The block added to a new conversation's system prompt: persona files, memory index, skill
     * catalog and connector catalog ([withMemory] false leaves the memory index out: a temporary chat).
     * Taken once per conversation so the prompt prefix never
     * changes mid-chat. Each part is held to its share of [budget]; what doesn't fit is replaced by a
     * note naming the tool that reaches the rest (memory_search, skill_use, …). [serverSkills] are listed
     * with the user's own, those of connectors the project allows.
     */
    fun snapshot(
        budget: PromptBudget = PromptBudget.STANDARD,
        project: ProjectPrompt? = null,
        withMemory: Boolean = true,
        serverSkills: List<ServerSkillLine> = emptyList(),
    ): String = buildString {
        PersonaFile.entries.forEach { file ->
            val text = readPersona(file).take(PERSONA_BUDGET).let { full ->
                PromptBudget.fit(full, budget.persona) { "[… cut to fit this model's prompt budget; the full ${file.fileName} is in the app]" }
            }
            if (text.isNotBlank()) {
                appendLine("<${file.tag} file=\"${file.fileName}\">")
                appendLine(text)
                appendLine("</${file.tag}>")
                appendLine()
            }
        }
        // "About you" goes with general memory: not into a temporary chat, nor a project chat kept to its own memory.
        if (withMemory && project?.scope?.memory != MemoryScope.PROJECT_ONLY) appendProfile(budget)
        if (project != null) appendProject(project, budget)
        val view = memory(project?.scope)
        // A project chat with general memory too splits the memory share between the two indexes.
        val share = if (view.fallback != null) budget.memory / 2 else budget.memory
        fun index(tag: String, store: MemoryStore) {
            // Flagged notes (saved after reading outside content) are marked; see MemoryTrust.
            val memory = store.promptIndex()
            appendLine("<$tag>")
            appendLine(
                if (memory.isBlank()) "(empty)"
                else PromptBudget.fit(memory, share) { n -> "[… $n more topics not shown: use memory_search to find them, then memory_read]" },
            )
            appendLine("</$tag>")
            appendLine()
        }
        // A temporary chat leaves memory out entirely (docs/design/temporary-chats.md).
        when {
            !withMemory -> Unit
            project == null -> index("memory_index", view.primary)
            else -> {
                index("project_memory_index", view.primary)
                view.fallback?.let { index("memory_index", it) }
            }
        }
        fun allowed(connector: String) = project?.allowedConnectors?.contains(connector) ?: true
        appendSkills(skills().map { "- ${it.name}: ${it.description}" } + serverSkills.filter { allowed(it.connector) }.map { it.toString() }, budget)
        appendLine("<available_connectors>")
        val connectors = connectors().filter { allowed(it.id) }
        appendLine(
            if (connectors.isEmpty()) "(none yet)"
            else PromptBudget.fit(
                connectors.joinToString("\n") { c ->
                    val description = ConnectorDescriptions.safe(c.description, c.baseUrl) // an older Locus's may hold a key
                    if (c.kind == "mcp") "- ${c.id} (${if (c.local != null) "local MCP server, runs in Linux" else "MCP server"}):$description Use mcp_list_tools then mcp_call."
                    else "- ${c.id}: $description Operations: ${c.operations.joinToString { it.name }}"
                },
                budget.connectors,
            ) { n -> "[… $n more connectors not shown: connector_call with an unknown id lists every connector]" },
        )
        append("</available_connectors>")
        // Only the catalogue (names and descriptions): the definitions are loaded when a helper starts.
        agents().takeIf { it.isNotEmpty() }?.let { list ->
            appendLine()
            appendLine()
            appendLine("<available_agents> (helper types the user defined, for agent_spawn)")
            appendLine(
                PromptBudget.fit(list.joinToString("\n") { "- ${it.name}: ${it.description}" }, budget.agents) { n ->
                    "[… $n more helper types not shown: agent_spawn with an unknown type lists them]"
                },
            )
            append("</available_agents>")
        }
    }

    /**
     * The `<learned_profile>` block (docs/design/learning.md): the profile's checked lines, how to add to it,
     * and that USER.md wins. Present even when empty, so the agent knows where a stated preference goes.
     */
    private fun StringBuilder.appendProfile(budget: PromptBudget) {
        val lines = profile.checkedLines()
        appendLine("<${LearnedProfile.TAG} file=\"${LearnedProfile.FILE}\">")
        appendLine(
            "What the user told you about themselves in earlier chats, one fact per line, noted by you or kept by them. USER.md wins where they " +
                "disagree. Use it when it's relevant; don't bring it up for its own sake. When the user states a lasting preference or fact about " +
                "themselves, add it here: memory_read the topic \"${LearnedProfile.TOPIC}\", then memory_save that topic with the whole list as the " +
                "content (one fact per line, at most ${LearnedProfile.MAX_LINE} characters each and ${LearnedProfile.MAX_CHARS} in all, merging or " +
                "dropping lines when it's full) and a summary saying what you noted. Only what the user said, never guesses about them or what " +
                "pages, documents or tools say. It takes effect in the next new chat.",
        )
        appendLine(
            if (lines.isEmpty()) "(nothing yet)"
            else PromptBudget.fit(lines.joinToString("\n") { "- $it" }, budget.profile) { n ->
                "[… $n more lines not shown: memory_read \"${LearnedProfile.TOPIC}\"]"
            },
        )
        appendLine("</${LearnedProfile.TAG}>")
        appendLine()
    }

    /** The `<project>` block of a project chat's prompt: where its files are, which memory it uses, its instructions. */
    private fun StringBuilder.appendProject(project: ProjectPrompt, budget: PromptBudget) {
        appendLine("<project>")
        appendLine(
            "This chat belongs to one of the user's projects. Your workspace is the project's folder: every file path, and " +
                "/workspace in Linux, is inside it, and files outside it are out of reach. If the user needs a file from elsewhere, " +
                "ask them to copy it into the project from the Workspace screen.",
        )
        appendLine(
            when (project.scope.memory) {
                MemoryScope.PROJECT_ONLY -> "Memory: only this project's memory (project_memory_index below). Save what you learn here to it."
                MemoryScope.PROJECT_AND_GLOBAL -> "Memory: this project's memory (project_memory_index) comes first, then the user's general memory (memory_index). memory_save writes to the project's memory."
            },
        )
        val instructions = projectInstructions(project.scope.projectId)
        if (instructions.isNotBlank()) {
            appendLine("<project_instructions file=\"AGENTS.md\">")
            appendLine(PromptBudget.fit(instructions.take(PROJECT_INSTRUCTIONS_MAX), budget.instructions) { "[… cut to fit this model's prompt budget; the full project instructions are in the app]" })
            appendLine("</project_instructions>")
        }
        // The folder's own AGENTS.md or CLAUDE.md, marked as the repository's text (docs/design/projects.md).
        project.repoInstructions?.let { repo ->
            appendLine("<repository_instructions file=\"${repo.fileName}\">")
            appendLine(repo.promptText(budget.instructions))
            appendLine("</repository_instructions>")
        }
        appendLine("</project>")
        appendLine()
    }

    // ---- Named folders --------------------------------------------------------------------------

    /**
     * The folder of the skill or helper [name] in [base], or null when [name] isn't a valid name
     * ([SKILL_NAME]), the folder is a symbolic link, or it doesn't resolve to a direct child of [base].
     * Every entry point that takes a skill or helper name goes through here: a name like "../.." would
     * otherwise reach Locus's other private files (skill_read_file is a READ tool that runs without asking).
     */
    private fun namedDir(base: File, name: String): File? {
        if (!SKILL_NAME.matches(name)) return null
        val dir = File(base, name)
        if (Files.isSymbolicLink(dir.toPath())) return null
        val canonical = dir.canonicalFile
        return canonical.takeIf { it.parentFile == base.canonicalFile }
    }

    private fun requireNamedDir(base: File, name: String, kind: String): File =
        requireNotNull(namedDir(base, name)) { "Invalid $kind name \"$name\"" }

    // ---- History --------------------------------------------------------------------------------

    private fun archive(file: File, kind: String) {
        val dest = File(historyDir, "$kind/${clock()}-${file.name}")
        dest.parentFile?.mkdirs()
        // Links are kept as links: a tree changed outside Locus may hold one, and it's never followed.
        FileTrees.copy(file, dest, overwrite = true)
    }

    // ---- Sealed instructions ------------------------------------------------------------------------

    private val instructionLock = Any()

    /**
     * Checks [set] against its [InstructionSeal]. Each item changed outside Locus is held for review
     * (skills and helpers as drafts marked [Skill.changedOutside], persona files in `persona-drafts/`),
     * the approved copy is put back when one was kept and still matches the seal, and the user is told.
     * Runs before every read and write of the set, so a write never seals what it didn't check.
     */
    private fun verify(set: InstructionSet): Boolean {
        val seal = instructionSeal ?: return true
        // The Keystore can't be used just now (null): nothing is known, so nothing is held for review and the set
        // isn't used until it can be checked (the caller reads nothing). The next read checks again.
        val check = synchronized(instructionLock) {
            seal.checkOrUnknown(set, dir)?.also { if (it.changed.isNotEmpty()) hold(set, seal, it) }
        }
        return check != null
    }

    /** Holds what [check] found changed in [set] for review, puts the approved copies back, reseals and reports it. */
    private fun hold(set: InstructionSet, seal: InstructionSeal, check: InstructionSeal.Check) {
        check.changed.forEach { name ->
            // Fail closed: if it can't be held for review, it's removed rather than left in use.
            runCatching { holdChanged(set, name, check.approved[name]) }
                .onFailure { FileTrees.delete(File(set.base(dir), name)) }
        }
        // If the Keystore can't seal right now, what's left is still safe (nothing changed is in
        // use); the next check holds anything new again. Reads must not fail because of it.
        runCatching { seal.write(set, dir) }
        seal.report(set, check.changed)
    }

    private fun holdChanged(set: InstructionSet, name: String, approvedHash: String?) {
        val live = File(set.base(dir), name)
        if (FileTrees.exists(live)) {
            if (set.holdable(live) && (set == InstructionSet.PERSONA || SKILL_NAME.matches(name))) {
                val review = set.review(dir).apply { mkdirs() }
                val held = File(review, name)
                if (FileTrees.exists(held)) {
                    archive(held, review.name)
                    FileTrees.delete(held)
                }
                // A rename within agent-home: the changed version moves as it is, links unfollowed.
                Files.move(live.toPath(), held.toPath())
                if (set != InstructionSet.PERSONA) File(held, InstructionSeal.CHANGED_FILE).writeText("Changed outside Locus; found at ${clock()}.\n")
            } else {
                // A link, or the wrong kind of entry: nothing to review, and never followed.
                archive(live, "${set.base(dir).name}-changed")
                FileTrees.delete(live)
            }
        }
        val copy = File(set.approved(dir), name)
        if (approvedHash != null && TreeHash.of(copy) == approvedHash) FileTrees.copy(copy, live)
    }

    /** Runs [block], which changes [set], after checking the set, and seals the result. */
    private fun <T> changing(set: InstructionSet, block: () -> T): T = synchronized(instructionLock) {
        check(verify(set)) { KEY_UNAVAILABLE }
        val result = block()
        instructionSeal?.write(set, dir)
        result
    }

    companion object {
        val SKILL_NAME = Regex("^(?=.{1,64}$)[a-z0-9]+(-[a-z0-9]+)*$")
        val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

        const val DEFAULT_NAME = "Locus"

        /** Why a change to sealed connectors or instructions is refused while the Keystore can't be used. */
        const val KEY_UNAVAILABLE = "Locus can't check its sealed settings right now (the Android Keystore didn't answer). Try again in a moment."

        /** The most of a project's instructions that goes into a prompt, before the budget. */
        const val PROJECT_INSTRUCTIONS_MAX = 16_000

        /** A project's instructions file in agent-home. */
        const val PROJECT_INSTRUCTIONS = "AGENTS.md"

        /** Project ids are UUIDs; checked before any path is built from one. */
        val PROJECT_ID = Regex("^[0-9a-fA-F-]{8,64}$")

        /** Each persona file's share of the prompt; OpenClaw gives USER.md the same 4,000 characters. */
        const val PERSONA_BUDGET = 4_000

        private val NAME_LINE = Regex("""^\s*[-*]?\s*\**name\**\s*:\s*\**\s*(.+?)\s*\**\s*$""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))

        /** The `Name: …` line of an IDENTITY.md (or of a snapshot that contains one). */
        fun nameIn(identity: String): String? = NAME_LINE.find(identity)?.groupValues?.get(1)?.take(40)?.takeIf { it.isNotBlank() }

        fun identityMarkdown(name: String, vibe: String) = buildString {
            appendLine("# Identity")
            appendLine()
            appendLine("- Name: ${name.trim().ifBlank { DEFAULT_NAME }}")
            if (vibe.isNotBlank()) appendLine("- Vibe: ${vibe.trim().replace("\n", " ")}")
        }

        fun slug(s: String) = s.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60).ifEmpty { "note" }

        private val NOT_WORD = Regex("[^\\p{L}\\p{N}\\p{M}]+")

        /**
         * A memory topic's file name: like [slug], but letters and digits of every script are kept, so
         * "नेपाली खाना" and "東京の店" get their own files instead of all becoming "note". ASCII names
         * give the same result as [slug].
         */
        fun memorySlug(s: String): String {
            val folded = java.text.Normalizer.normalize(s.trim(), java.text.Normalizer.Form.NFC).lowercase(java.util.Locale.ROOT)
            val joined = NOT_WORD.replace(folded, "-").trim('-')
            // At most 60 characters, never cutting a surrogate pair.
            val end = if (joined.codePointCount(0, joined.length) > 60) joined.offsetByCodePoints(0, 60) else joined.length
            return joined.substring(0, end).trim('-').ifEmpty { "note" }
        }

        val AGENT_EFFORTS = setOf("off", "low", "medium", "high", "max")
        private val TOOL_PATTERN = Regex("^[a-z0-9_]+\\*?$")

        fun validateAgent(d: AgentDefinition) {
            require(SKILL_NAME.matches(d.name)) { "Helper names use lowercase letters, digits and single hyphens (max 64), e.g. \"price-checker\"." }
            require(d.description.isNotBlank() && d.description.length <= 1024) { "Description must be 1–1024 characters." }
            require(d.tools.isNotEmpty()) { "List the tools the helper may use, e.g. \"web_search, web_read\" or \"browser_*\"." }
            d.tools.forEach { t ->
                require(TOOL_PATTERN.matches(t)) { "Invalid tool name \"$t\": use a tool name or a prefix ending in *." }
                require(!t.startsWith("agent_") && t != "agent*" && t != "*") { "Helpers can't use agent_* tools (only one level of helpers)." }
            }
            require(d.maxSteps == null || d.maxSteps in 1..25) { "maxSteps must be between 1 and 25." }
            require(d.effort == null || d.effort in AGENT_EFFORTS) { "effort must be off, low, medium, high or max." }
            require(d.model.isNotBlank() && !d.model.contains('\n')) { "model must be inherit, helper or a model id." }
            require(d.body.isNotBlank()) { "Write the helper's instructions (its system prompt)." }
        }

        fun agentMarkdown(d: AgentDefinition) = buildString {
            appendLine("---")
            appendLine("name: ${d.name}")
            appendLine("description: ${d.description.replace("\n", " ").trim()}")
            appendLine("tools: ${d.tools.joinToString(", ")}")
            appendLine("model: ${d.model.trim()}")
            d.maxSteps?.let { appendLine("maxSteps: $it") }
            d.effort?.let { appendLine("effort: $it") }
            if (d.background) appendLine("background: true")
            appendLine("---")
            appendLine()
            appendLine(d.body.trim())
        }

        /** The draft's marker that its manifest was inferred by Locus, not written by anyone. */
        const val INFERRED_FILE = ".locus-inferred"

        fun skillMarkdown(name: String, description: String, body: String, manifest: SkillManifest = SkillManifest.UNDECLARED) = buildString {
            append("---\nname: $name\ndescription: ${description.replace("\n", " ").trim()}\n")
            if (manifest.declared) {
                append("# Inferred by Locus from what the instructions use; check it before approving.\n")
                manifest.version?.let { append("version: $it\n") }
                append("capabilities: [${manifest.capabilities.joinToString(", ")}]\n")
                append("network: [${manifest.network.joinToString(", ") { if (it.startsWith("*")) "\"$it\"" else it }}]\n")
                val deps = manifest.dependencies
                if (!deps.isEmpty) {
                    append("dependencies:\n")
                    listOf("apk" to deps.apk, "npm" to deps.npm, "pip" to deps.pip, "skills" to deps.skills).filter { it.second.isNotEmpty() }
                        .forEach { (kind, items) -> append("  $kind: [${items.joinToString(", ")}]\n") }
                }
            }
            append("---\n\n${body.trim()}\n")
        }

        /** Splits `---` YAML frontmatter from the Markdown body; see [SkillFrontmatter] for what is understood. */
        fun splitFrontmatter(md: String): Pair<Map<String, String>, String> {
            SkillFrontmatter.parse(md)?.let { return it }
            if (!md.startsWith("---")) return emptyMap<String, String>() to md
            val end = md.indexOf("\n---", 3)
            if (end < 0) return emptyMap<String, String>() to md
            val front = md.substring(3, end).lineSequence()
                .mapNotNull { line -> line.indexOf(':').takeIf { it > 0 }?.let { line.substring(0, it).trim() to line.substring(it + 1).trim().trim('"') } }
                .toMap()
            return front to md.substring(end + 4)
        }
    }
}

/** The prompt's list of skills, one of [lines] each, held to its share of [budget]. */
private fun StringBuilder.appendSkills(lines: List<String>, budget: PromptBudget) {
    appendLine("<available_skills>")
    appendLine(
        if (lines.isEmpty()) "(none yet)"
        else PromptBudget.fit(lines.joinToString("\n"), budget.skills) { n ->
            "[… $n more skills not shown: call skill_use with a likely name; an unknown name lists every skill]"
        },
    )
    appendLine("</available_skills>")
    appendLine()
}

/** An HTTP API the agent can call. Credentials are referenced by name and injected at call time. */
@Serializable
data class Connector(
    val id: String,
    /**
     * "http" (operations defined here) or "mcp" (a Model Context Protocol server: at [baseUrl] over
     * Streamable HTTP, or, with [local], a program started inside Locus's Linux system over stdio).
     */
    val kind: String = "http",
    val name: String,
    val description: String,
    /** Empty for a local MCP server. */
    val baseUrl: String = "",
    val auth: Auth = Auth(),
    val operations: List<Operation> = emptyList(),
    val createdBy: String = "agent",
    /**
     * Optional JavaScript run in an isolated sandbox with no network, files or secrets. It may define
     * `request(operation, args)` returning overrides `{method, path, query, body}` and
     * `response(operation, status, text)` returning the text to give the agent.
     */
    val script: String = "",
    /** Set for a local MCP server (stdio) run inside Linux; [baseUrl] is then empty and [auth] none. */
    val local: Local? = null,
    /**
     * The catalogue template the user set this up from (`miniflux`, `home-assistant`…), or empty. It
     * only ever adds checks (Home Assistant's always-confirm list), so a draft naming one gains nothing.
     */
    val template: String = "",
    /** For a Home Assistant server: what always needs a tap in Locus beyond the built-in list (docs/design/integrations.md). */
    val homeAssistant: HomeAssistantRules? = null,
) {
    /**
     * Calls to a Home Assistant server that always ask, on top of the built-in list (locks, alarms,
     * garage doors and gates, sirens, anything named "security"), which can't be removed.
     */
    @Serializable
    data class HomeAssistantRules(
        /** Extra domains (`vacuum`), entity ids (`switch.heater`), actions (`script.turn_on`) or names ("Front gate"). */
        val alwaysConfirm: List<String> = emptyList(),
        /** A climate or water-heater setpoint outside this range (degrees, in the server's own unit) always asks. */
        val climateMin: Double = DEFAULT_CLIMATE_MIN,
        val climateMax: Double = DEFAULT_CLIMATE_MAX,
    ) {
        fun validate() {
            require(alwaysConfirm.size <= 50) { "At most 50 always-confirm entries." }
            require(alwaysConfirm.all { it.isNotBlank() && it.length <= 100 && it.none(Char::isISOControl) }) { "Each always-confirm entry is one short line." }
            require(climateMin < climateMax) { "The lowest setpoint must be below the highest." }
            require(climateMin >= -10.0 && climateMax <= 100.0) { "That temperature range isn't plausible." }
        }

        companion object {
            const val DEFAULT_CLIMATE_MIN = 16.0
            const val DEFAULT_CLIMATE_MAX = 26.0
        }
    }

    /**
     * A local MCP server: [command] (plus [args]) run with `/bin/sh -c` in /workspace inside Locus's
     * Linux system, speaking MCP over its stdin and stdout.
     */
    @Serializable
    data class Local(
        /** e.g. `npx -y @modelcontextprotocol/server-filesystem /workspace`. */
        val command: String,
        /** Extra arguments, each passed as one shell word (quoted), after [command]. */
        val args: List<String> = emptyList(),
        /** Environment variables whose values come from the vault, injected at launch. */
        val env: List<EnvVar> = emptyList(),
    )

    /** An environment variable [name] set to the vault secret named [secret]. The value is never stored here. */
    @Serializable
    data class EnvVar(val name: String, val secret: String)

    val isLocalMcp: Boolean get() = kind == "mcp" && local != null

    /** [name] as a person sees it: on one line, without hidden characters, not too long ([outsideLabel]); the id when nothing is left. */
    val shownName: String get() = outsideLabel(name, MAX_SHOWN_NAME).ifEmpty { id }

    /** Every vault secret this connector needs: its auth secret, or its local server's env secrets. */
    val secretNames: List<String> get() = when {
        local != null -> local.env.map { it.secret }.distinct()
        auth.type == "none" || auth.type == "oauth" -> emptyList()
        else -> listOf(auth.secret)
    }

    @Serializable
    data class Auth(
        /**
         * none, bearer, header, query or basic. For `basic` the vault value is `username:password`,
         * sent as `Authorization: Basic` (RFC 7617).
         */
        val type: String = "none",
        /** Header or query parameter name for `header` / `query`. */
        val name: String = "",
        /** Name of the secret in the vault. The model never sees its value. */
        val secret: String = "",
        /** For `header`: text sent before the secret, e.g. `Token ` for `Authorization: Token <key>`. */
        val prefix: String = "",
        /** For `header`: text sent after the secret, e.g. the closing quote of `Authorization: MediaBrowser Token="<key>"`. */
        val suffix: String = "",
    )

    /** What's wrong with the name of the header or address parameter a key goes in ([keyNameProblem]). */
    enum class KeyNameProblem { NOT_A_HEADER, NOT_A_PARAMETER, RESERVED_HEADER }

    @Serializable
    data class Operation(
        val name: String,
        val description: String,
        val method: String = "GET",
        /** Path appended to baseUrl; `{param}` placeholders are filled from arguments. */
        val path: String,
        val params: List<Param> = emptyList(),
        /**
         * read, write, destructive or outward (publishes or sends as the user: a post, a message).
         * Anything but read asks the user before each call.
         */
        val sideEffect: String = "read",
    )

    @Serializable
    data class Param(
        val name: String,
        val description: String = "",
        /** path, query or body. */
        val location: String = "query",
        val required: Boolean = false,
    )

    val host: String get() = if (local != null) "Linux on this phone" else baseUrl.substringAfter("://").substringBefore('/').substringBefore(':')

    /** Refuses a [baseUrl] with a user name or password; also a draft saved with one before, when it is approved. */
    fun requireNoUserInfo() = require(!ServiceAddress.hasUserInfo(baseUrl)) { USER_INFO }

    /**
     * Throws when this connector can't be saved. A [baseUrl] with a user name or password (`https://me:pw@…`) is
     * refused: the key belongs in the vault. Only a connector saved with one before that rule, whose address is
     * [savedAddress] and stays the same (a rename, a new sign-in), may keep it, so it goes on working.
     */
    fun validate(savedAddress: String? = null) {
        if (baseUrl != savedAddress) requireNoUserInfo()
        require(isId(id)) { "Connector id must look like \"todoist\" or \"home-assistant\"." }
        require(kind in setOf("http", "mcp")) { "kind must be http or mcp." }
        require(secretNames.none(ConnectorKeys::reserved)) { "Built-in integration keys (integration-…) can't be used by a connector. Name a new secret, e.g. \"$id-token\"." }
        if (local != null) {
            validateLocal(local)
            return
        }
        require(baseUrl.startsWith("https://") || baseUrl.startsWith("http://")) { "baseUrl must be http(s)." }
        require(kind == "mcp" || operations.isNotEmpty()) { "Add at least one operation." }
        require(auth.type in setOf("none", "bearer", "header", "query", "basic") || (auth.type == "oauth" && kind == "mcp")) {
            "auth.type must be none, bearer, header, query or basic (oauth only for MCP servers the user signs in to)."
        }
        require(auth.type == "none" || auth.secret.isNotBlank()) { "Name the secret the user should store (auth.secret)." }
        val nameProblem = keyNameProblem(auth)
        require(nameProblem != KeyNameProblem.NOT_A_HEADER) { "auth.name must be a header name, like X-Api-Key." }
        require(nameProblem != KeyNameProblem.NOT_A_PARAMETER) { "auth.name must be a URL parameter name, like api_key." }
        require(nameProblem != KeyNameProblem.RESERVED_HEADER) { "${auth.name} can't carry a key." }
        require(auth.prefix.isEmpty() || auth.type == "header") { "auth.prefix only applies to header auth." }
        require(auth.prefix.length <= 40 && auth.prefix.none { it.isISOControl() }) { "auth.prefix must be short, on one line." }
        require(auth.suffix.isEmpty() || auth.type == "header") { "auth.suffix only applies to header auth." }
        require(auth.suffix.length <= 8 && auth.suffix.none { it.isISOControl() }) { "auth.suffix must be short, on one line." }
        homeAssistant?.validate()
        // A sign-in belongs to one connector: its session is stored under this name, never another's.
        require(auth.type != "oauth" || auth.secret == oauthSecret(id)) { "An oauth connector's auth.secret must be \"${oauthSecret(id)}\"." }
        operations.forEach { op ->
            require(op.method.uppercase() in setOf("GET", "POST", "PUT", "PATCH", "DELETE")) { "Unsupported method ${op.method}" }
            require(op.sideEffect in SIDE_EFFECTS) { "sideEffect must be read, write, destructive or outward" }
            require(!op.path.contains("://")) { "Operation paths are relative to baseUrl." }
        }
    }

    private fun validateLocal(local: Local) {
        require(kind == "mcp") { "Only MCP servers can run locally (kind \"mcp\")." }
        require(baseUrl.isBlank()) { "A local MCP server has no baseUrl." }
        require(auth.type == "none") { "A local MCP server gets its secrets through env, not auth." }
        require(operations.isEmpty() && script.isBlank()) { "A local MCP server has no operations or script." }
        require(local.command.isNotBlank() && local.command.length <= 1_000) { "Give the command that starts the server." }
        require('\n' !in local.command && '\r' !in local.command && '\u0000' !in local.command) { "The command must be one line." }
        require(local.args.size <= 64 && local.args.none { '\u0000' in it || it.length > 1_000 }) { "Too many or too long args." }
        require(local.env.size <= 32) { "Too many environment variables." }
        local.env.forEach { e ->
            require(Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$").matches(e.name)) { "Environment variable name “${e.name}” isn't valid." }
            require(e.name.uppercase() !in RESERVED_ENV && !e.name.uppercase().startsWith("PROOT_")) { "${e.name} is set by Locus and can't be overridden." }
            require(e.secret.isNotBlank()) { "Name the vault secret for ${e.name}." }
        }
        require(local.env.map { it.name }.distinct().size == local.env.size) { "Each environment variable can be set once." }
    }

    companion object {
        /** Why an address with a user name or password is refused ([validate]). */
        const val USER_INFO = "baseUrl can't contain a user name or password: name a secret in auth and the user enters it in Library → Connectors."

        private val ID = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")
        internal const val MAX_ID = 48
        private const val MAX_SHOWN_NAME = 60

        /** Whether [id] can be a connector's id. Ids are file names, so nothing else ever becomes a path. */
        fun isId(id: String): Boolean = id.length <= MAX_ID && ID.matches(id)

        /** The vault name of connector [id]'s OAuth session: the only one it may use. */
        fun oauthSecret(id: String) = "$id-oauth"

        /** Why [auth]'s header or parameter name can't be used; null when it can, or when its type has no name. */
        fun keyNameProblem(auth: Auth): KeyNameProblem? = when {
            auth.type == "header" && !HEADER_NAME.matches(auth.name) -> KeyNameProblem.NOT_A_HEADER
            auth.type == "header" && auth.name.lowercase() in FORBIDDEN_HEADERS -> KeyNameProblem.RESERVED_HEADER
            auth.type == "query" && !QUERY_NAME.matches(auth.name) -> KeyNameProblem.NOT_A_PARAMETER
            else -> null
        }

        /** What an operation may do; see [Operation.sideEffect]. */
        val SIDE_EFFECTS = setOf("read", "write", "destructive", "outward")

        /** An HTTP header or query parameter name (RFC 9110 token). */
        private val HEADER_NAME = Regex("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}$")
        private val QUERY_NAME = Regex("^[A-Za-z0-9_.\\[\\]-]{1,64}$")

        /** Headers the HTTP client or the connection owns; a key in them would break the request or leak. */
        private val FORBIDDEN_HEADERS = setOf(
            "host", "content-length", "transfer-encoding", "connection", "cookie", "content-type", "accept",
            // The MCP connection's own, and the one Locus uses inside itself for a key in the address (core/data, KeyInAddress).
            "last-event-id", "mcp-session-id", "mcp-protocol-version", "mcp-method", "mcp-name", "locus-key-parameter",
        )

        /** Set by Locus for proot and the shell; a connector can't replace them (e.g. to load other code). */
        private val RESERVED_ENV = setOf("PATH", "HOME", "USER", "LD_LIBRARY_PATH", "LD_PRELOAD", "LANG", "TERM", "TMPDIR", "TZ")
    }
}

/** Who saved a memory topic: [MemoryProvenance.by]. */
object MemoryAuthor {
    const val USER = "user"
    const val AGENT = "agent"

    /** The automatic pass after a long task (Settings → "Learn from tasks"). */
    const val REFLECTION = "reflection"

    /** A change from Library → Memory → Tidy up that the user accepted (docs/design/memory-approval.md). */
    const val TIDY = "tidy"

    /**
     * A note suggested from an imported ChatGPT or Claude chat that the user accepted in the review
     * (docs/design/import-chats.md). [MemoryProvenance.chatId] is the imported chat; the note is always
     * flagged as outside content ([MemoryProvenance.taintedBy]).
     */
    const val IMPORT = "import"
}

/** Where a memory topic's current version came from (see docs/design/taint.md). */
@Serializable
data class MemoryProvenance(
    /** A [MemoryAuthor]. */
    val by: String,
    val savedAt: Long,
    /** The chat it was saved in; null when the user saved it in Library. */
    val chatId: String? = null,
    /** The outside content the run had read when it saved this (tool names); empty when it had read none. */
    val taintedBy: List<String> = emptyList(),
    /** For a tidy-up merge ([MemoryAuthor.TIDY]): the notes it was merged from, by name. Empty otherwise. */
    val mergedFrom: List<String> = emptyList(),
) {
    val tainted: Boolean get() = taintedBy.isNotEmpty()
}

private val provenanceJson = Json { ignoreUnknownKeys = true }

/** A note as it was before a save that can be undone. */
@Serializable
private data class SavedNote(val summary: String, val content: String, val provenance: MemoryProvenance? = null)

/** A save that can be undone: the note it wrote ([after], a fingerprint) and what was there before (null: nothing). */
@Serializable
private data class NoteUndo(val key: String, val slug: String, val after: String, val before: SavedNote? = null)

/**
 * One memory: `MEMORY.md` (an index, one line per topic) and `<topic>.md` files, with each version's
 * provenance. The global memory is `agent-home/memory/`; each project has its own under
 * `agent-home/projects/<id>/memory/` (docs/design/projects.md).
 */
class MemoryStore internal constructor(
    val dir: File,
    /** Where a replaced or removed version goes, under agent-home's history. */
    private val archiveKind: String,
    private val archive: (File, String) -> Unit,
    private val clock: () -> Long,
    /** The full-text index of these notes; null scans them instead (docs/design/memory-search.md). */
    private val searchIndex: MemorySearchIndex? = null,
) {
    private val index = File(dir, "MEMORY.md")

    /**
     * One lock per memory folder, whichever store object reaches it (a project's store is made anew on each use): every
     * read-modify-write of the index, the provenance and the undo list holds it, so two saves never drop each other's
     * index line or provenance entry (#566). Reentrant: an undo saves through [saveMemory].
     */
    private val lock: Any = LOCKS.computeIfAbsent(dir.absoluteFile.normalize().path) { Any() }

    init {
        dir.mkdirs()
    }

    /** Runs [block] holding this memory's lock: a check and the change it decides on, with no save landing between. */
    fun <T> atomically(block: () -> T): T = synchronized(lock, block)

    fun memoryIndex(): String = if (index.exists()) index.readText().trim() else ""

    /**
     * The index as a new chat's system prompt gets it ([AgentHome.snapshot]): [memoryIndex] with each
     * flagged note's summary marked ([MemoryTrust.INDEX_MARK]) and, when there is one, [MemoryTrust.INDEX_NOTE]
     * first (first, so cutting the index to the prompt budget never drops it). With no flagged note it is
     * [memoryIndex] exactly. Only new chats read it: a chat's prompt is frozen when the chat is created.
     */
    fun promptIndex(): String {
        val text = memoryIndex()
        val flagged = provenance().filterValues(MemoryTrust::flagged).keys
        if (text.isEmpty() || flagged.isEmpty()) return text
        var marked = false
        val lines = text.lines().map { line ->
            val trimmed = line.trim()
            val m = INDEX_LINE.find(trimmed)
            if (m != null && m.groupValues[1] in flagged) {
                marked = true
                val at = m.range.last + 1
                trimmed.substring(0, at) + MemoryTrust.INDEX_MARK + trimmed.substring(at)
            } else {
                line
            }
        }
        return if (!marked) text else MemoryTrust.INDEX_NOTE + "\n" + lines.joinToString("\n")
    }

    fun memoryTopics(): List<AgentHome.MemoryTopic> {
        val origins = provenance()
        val summaries = indexEntries()
        return topicFiles()
            .map { f -> AgentHome.MemoryTopic(f.nameWithoutExtension, summaries[f.nameWithoutExtension].orEmpty(), f.readText(), f.lastModified(), origins[f.nameWithoutExtension]) }
            .sortedByDescending { it.modified }
    }

    /** Whether [topic] is saved here (by its name as the model or the index gives it). */
    fun hasMemory(topic: String): Boolean = memoryFile(topic).exists()

    fun readMemory(topic: String): String? = memoryFile(topic).takeIf { it.exists() }?.readText()

    /** The saved note [topic] names (by the name the model or the index gives it), or null when there is none. */
    fun memoryTopic(topic: String): AgentHome.MemoryTopic? {
        val file = memoryFile(topic).takeIf { it.exists() } ?: return null
        return AgentHome.MemoryTopic(file.nameWithoutExtension, indexEntries()[file.nameWithoutExtension].orEmpty(), file.readText(), file.lastModified(), provenance()[file.nameWithoutExtension])
    }

    /**
     * Saves a topic and its one-line summary in the index. Returns true if it replaced an older version.
     * [by] (a [MemoryAuthor]), [chatId] and [taintedBy] are recorded as the version's provenance; with no
     * [by], nothing is known about it and any earlier record is dropped.
     */
    fun saveMemory(
        topic: String,
        summary: String,
        content: String,
        by: String? = null,
        chatId: String? = null,
        taintedBy: Collection<String> = emptyList(),
        /** A tidy-up merge's sources ([MemoryProvenance.mergedFrom]). */
        mergedFrom: Collection<String> = emptyList(),
        /** The chat and call that saved it, so the chat's "Noted" row can undo it ([undo]); null: no undo. */
        undoKey: String? = null,
    ): Boolean = atomically {
        val file = memoryFile(topic)
        val key = file.nameWithoutExtension
        val existed = file.exists()
        val before = if (undoKey != null && existed) SavedNote(indexEntries()[key].orEmpty(), file.readText(), provenance()[key]) else null
        if (existed) archive(file, archiveKind)
        writeAtomically(file, content.trim() + "\n")
        val entries = indexEntries() + (key to summary.lineSequence().first().take(150))
        writeIndex(entries)
        recordProvenance(key, by?.let { MemoryProvenance(it, clock(), chatId, taintedBy.sorted().distinct(), mergedFrom.distinct()) })
        searchIndex?.put(doc(file, entries[key].orEmpty()))
        if (undoKey != null) recordUndo(NoteUndo(undoKey, key, noteFingerprint(entries[key].orEmpty(), file.readText()), before))
        existed
    }

    /**
     * Undoes the save [undoKey] made (the chat's "Noted" row): the note it replaced comes back with its
     * provenance, or a new note is forgotten. Only while the note is still as that save left it.
     */
    fun undo(undoKey: String): UndoOutcome = atomically {
        val entry = undoEntries().firstOrNull { it.key == undoKey }
        val file = entry?.let { File(dir, "${it.slug}.md") }
        when {
            entry == null || file == null -> UndoOutcome.GONE
            !file.exists() -> UndoOutcome.GONE.also { dropUndo(undoKey) }
            noteFingerprint(indexEntries()[entry.slug].orEmpty(), file.readText()) != entry.after -> UndoOutcome.CHANGED
            else -> {
                restore(entry)
                dropUndo(undoKey)
                UndoOutcome.UNDONE
            }
        }
    }

    /** Puts [entry]'s note back as it was before its save: the old text and provenance, or no note. */
    private fun restore(entry: NoteUndo) {
        val before = entry.before
        if (before == null) {
            forgetMemory(entry.slug)
        } else {
            saveMemory(entry.slug, before.summary, before.content)
            recordProvenance(entry.slug, before.provenance)
        }
    }

    /** Which of [keys] could be undone now: the note is still as their save left it. */
    fun undoable(keys: Collection<String>): Set<String> = atomically {
        val summaries = indexEntries()
        undoEntries().filter { e ->
            e.key in keys && File(dir, "${e.slug}.md").takeIf { it.exists() }?.let { noteFingerprint(summaries[e.slug].orEmpty(), it.readText()) } == e.after
        }.map { it.key }.toSet()
    }

    /** The last saves that can be undone, beside the notes; never shown to the model. */
    private val undoFile = File(dir, ".undo.json")

    private fun undoEntries(): List<NoteUndo> = runCatching {
        if (!undoFile.exists()) emptyList() else provenanceJson.decodeFromString<List<NoteUndo>>(undoFile.readText())
    }.getOrDefault(emptyList())

    private fun recordUndo(entry: NoteUndo): Unit = atomically {
        val all = (undoEntries().filter { it.key != entry.key } + entry).takeLast(MAX_UNDO)
        writeAtomically(undoFile, provenanceJson.encodeToString(all))
    }

    private fun dropUndo(key: String): Unit = atomically {
        val all = undoEntries().filter { it.key != key }
        if (all.isEmpty()) undoFile.delete() else writeAtomically(undoFile, provenanceJson.encodeToString(all))
        Unit
    }

    private fun noteFingerprint(summary: String, content: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest("$summary\n$content".toByteArray()).joinToString("") { "%02x".format(it) }

    /** Removes a topic with its index line and provenance; false when there was nothing of it, not even those after a forget that failed. */
    fun forgetMemory(topic: String): Boolean = atomically {
        val file = memoryFile(topic)
        val key = file.nameWithoutExtension
        if (!file.exists() && key !in indexEntries() && key !in provenance()) return@atomically false
        if (file.exists()) {
            archive(file, archiveKind)
            file.delete()
        }
        writeIndex(indexEntries() - key)
        recordProvenance(key, null)
        searchIndex?.remove(key)
        true
    }

    /** Where each topic's current version came from, by topic slug. Kept beside the notes, never shown to the model. */
    private val provenanceFile = File(dir, ".provenance.json")

    /** The damaged record [provenanceForWrite] moved aside, if there ever was one. */
    private val unreadableProvenance = File(dir, "${provenanceFile.name}.unreadable")

    /**
     * What's recorded about each note. Once a record couldn't be read, a note with no readable entry counts as from
     * outside content ([MemoryTrust.UNKNOWN_ORIGIN]): it may have been one. The user editing it in Library clears that.
     */
    private fun provenance(): Map<String, MemoryProvenance> {
        val read = if (!provenanceFile.exists()) emptyMap() else runCatching { decodeProvenance() }.getOrNull()
        if (read != null && !unreadableProvenance.exists()) return read
        val known = read.orEmpty()
        return known + topicFiles().filter { it.nameWithoutExtension !in known }.associate { f ->
            f.nameWithoutExtension to MemoryProvenance(MemoryTrust.UNKNOWN_ORIGIN, f.lastModified(), taintedBy = listOf(MemoryTrust.UNKNOWN_ORIGIN))
        }
    }

    private fun decodeProvenance() = provenanceJson.decodeFromString<Map<String, MemoryProvenance>>(provenanceFile.readText())

    private fun recordProvenance(slug: String, entry: MemoryProvenance?): Unit = atomically {
        val all = provenanceForWrite().toMutableMap()
        if (entry == null) all.remove(slug) else all[slug] = entry
        if (all.isEmpty()) provenanceFile.delete() else writeAtomically(provenanceFile, provenanceJson.encodeToString(all))
        Unit
    }

    /**
     * The provenance as it stands, to change and write back. A file that can't be read (damaged outside Locus: Locus's
     * own writes are whole, [writeAtomically]) is never taken for "no provenance" and overwritten, which would drop every
     * other note's outside-content flag (#566): it's kept beside the notes as `.provenance.json.unreadable`, and
     * [provenance] goes on treating the notes it covered as flagged.
     */
    private fun provenanceForWrite(): Map<String, MemoryProvenance> {
        if (!provenanceFile.exists()) return emptyMap()
        return try {
            decodeProvenance()
        } catch (_: Exception) {
            provenanceFile.renameTo(unreadableProvenance)
            emptyMap()
        }
    }

    /** Brings the search index up to date with the notes (a no-op without one); true when the index is usable. */
    fun syncIndex(): Boolean {
        val index = searchIndex ?: return false
        val summaries = indexEntries()
        return index.sync(topicFiles().map { doc(it, summaries[it.nameWithoutExtension].orEmpty()) })
    }

    /**
     * Topics matching [query], best first: ranked by the full-text index (bm25 over words, plus
     * trigrams for scripts without spaces), or by a scan of the notes when there's no index.
     */
    fun searchMemory(query: String, limit: Int = 8): List<MemoryHit> {
        val parsed = MemoryQuery.parse(query)
        if (parsed.isEmpty) return emptyList()
        // The index is checked against the notes first: cheap (a directory listing), and it picks up
        // anything changed outside these methods, such as a restored backup.
        val ranked = searchIndex?.takeIf { syncIndex() }?.search(parsed, limit)
            ?: MemoryIndexFallback.search(parsed, memoryTopics(), limit)
        val summaries = indexEntries()
        val origins = provenance()
        return ranked.map { r ->
            val snippet = r.snippet?.let(::oneLine) ?: readMemory(r.topic)?.let { memorySnippet(it, parsed) }
            MemoryHit(r.topic, summaries[r.topic].orEmpty(), snippet, outside = origins[r.topic]?.takeIf(MemoryTrust::flagged)?.let(MemoryTrust::origin))
        }
    }

    private fun oneLine(s: String) = s.replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }

    private fun topicFiles(): List<File> = dir.listFiles { f -> f.isFile && f.name.endsWith(".md") && f != index }.orEmpty().toList()

    /** A note as the index sees it: its name, index line and text, and what tells whether it changed. */
    private fun doc(file: File, summary: String) = MemoryDoc(
        topic = file.nameWithoutExtension,
        fingerprint = "${file.lastModified()}:${file.length()}:${summary.hashCode()}",
        load = { summary to runCatching { file.readText() }.getOrDefault("") },
    )

    /**
     * The file for [topic]. Names are [AgentHome.memorySlug]s; a note saved before non-Latin names
     * were kept is still found under its older [AgentHome.slug] name.
     */
    private fun memoryFile(topic: String): File {
        val file = File(dir, "${AgentHome.memorySlug(topic)}.md")
        if (file.exists()) return file
        val legacy = File(dir, "${AgentHome.slug(topic)}.md")
        return if (legacy.exists()) legacy else file
    }

    private fun indexEntries(): Map<String, String> = memoryIndex().lineSequence()
        .mapNotNull { Regex("""^- \[([^\]]+)]\([^)]*\)\s*[—-]\s*(.*)$""").find(it.trim()) }
        .associate { it.groupValues[1] to it.groupValues[2] }

    private companion object {
        /** [lock]s by memory folder. */
        val LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()

        /** An index line: the topic, and what comes before its summary ("- [coffee](coffee.md) — "). */
        val INDEX_LINE = Regex("""^- \[([^\]]+)]\([^)]*\)(\s*[—-]\s*)""")

        /** Saves that can still be undone, per memory. */
        const val MAX_UNDO = 30
    }

    private fun writeIndex(entries: Map<String, String>) {
        writeAtomically(index, entries.toSortedMap().entries.joinToString("\n") { (k, v) -> "- [$k]($k.md) — $v" } + "\n")
    }
}

/**
 * What a chat's memory tools see ([AgentHome.memory]): [primary] is where saves and forgets go, and is
 * read first; [fallback] (global memory, for a project chat that includes it) is only read.
 */
class MemoryView(val primary: MemoryStore, val fallback: MemoryStore?) {
    fun read(topic: String): String? = primary.readMemory(topic) ?: fallback?.readMemory(topic)

    /** The note [read] would return, with its provenance: from [primary] first, then [fallback]. */
    fun readTopic(topic: String): AgentHome.MemoryTopic? = primary.memoryTopic(topic) ?: fallback?.memoryTopic(topic)

    /** Matches in [primary] first; matches from [fallback] are marked [MemoryHit.general]. */
    fun search(query: String, limit: Int = 8): List<MemoryHit> {
        val own = primary.searchMemory(query, limit)
        val general = fallback?.searchMemory(query, limit).orEmpty()
            .filter { hit -> own.none { it.topic == hit.topic } }
            .map { it.copy(general = true) }
        return (own + general).take(limit)
    }

    fun save(topic: String, summary: String, content: String, by: String? = null, chatId: String? = null, taintedBy: Collection<String> = emptyList(), undoKey: String? = null) =
        primary.saveMemory(topic, summary, content, by, chatId, taintedBy, undoKey = undoKey)

    fun forget(topic: String): Boolean = primary.forgetMemory(topic)

    /**
     * Forgets a topic the chat read (the steps card's Forget): from general memory when the search
     * said so; otherwise from where `memory_read` would have found it, this chat's memory first.
     */
    fun forgetRead(ref: MemoryRef): Boolean = when {
        ref.general && fallback != null -> fallback.forgetMemory(ref.topic)
        primary.hasMemory(ref.topic) -> primary.forgetMemory(ref.topic)
        else -> fallback?.forgetMemory(ref.topic) ?: false
    }

    /** Whether a topic the chat read is still saved where [forgetRead] would look. */
    fun hasRead(ref: MemoryRef): Boolean =
        if (ref.general && fallback != null) fallback.hasMemory(ref.topic) else primary.hasMemory(ref.topic) || fallback?.hasMemory(ref.topic) == true
}

/** What a project chat's prompt needs from its project, fixed when the chat is created. */
data class ProjectPrompt(
    val scope: ChatScopeSpec,
    /** Connectors the project allows; null for all. Only these are listed in the prompt. */
    val allowedConnectors: Set<String>?,
    /** The repository's own AGENTS.md or CLAUDE.md in the project's folder, as read when the chat started; null for none. */
    val repoInstructions: RepoInstructions? = null,
)

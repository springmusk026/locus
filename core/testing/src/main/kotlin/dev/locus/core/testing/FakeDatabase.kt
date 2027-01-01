package dev.locus.core.testing

import dev.locus.core.database.AuditChatCountRow
import dev.locus.core.database.AuditCountRow
import dev.locus.core.database.FileChangeDao
import dev.locus.core.database.FileChangeEntity
import dev.locus.core.database.TurnSize
import dev.locus.core.database.AuditDao
import dev.locus.core.database.AuditEntity
import dev.locus.core.database.AuditStatRow
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.ExternalAgentChatDao
import dev.locus.core.database.ExternalAgentChatEntity
import dev.locus.core.database.ExternalAgentChatRow
import dev.locus.core.database.ImportedStamp
import dev.locus.core.database.LeafRow
import dev.locus.core.database.LinkRow
import dev.locus.core.database.MessageDao
import dev.locus.core.database.MessageEntity
import dev.locus.core.database.MessageHitRow
import dev.locus.core.database.MessageStatRow
import dev.locus.core.database.MessageUsageRow
import dev.locus.core.database.ProjectDao
import dev.locus.core.database.ProjectEntity
import dev.locus.core.database.ProposalDao
import dev.locus.core.database.ProposalEntity
import dev.locus.core.database.ReachMeOutboxDao
import dev.locus.core.database.ReachMeOutboxEntity
import dev.locus.core.database.RunChatRow
import dev.locus.core.database.ScheduledTaskDao
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.database.TriggerEventDao
import dev.locus.core.database.TriggerEventEntity
import dev.locus.core.database.TreeRow
import dev.locus.core.database.MessageViewRow
import dev.locus.core.database.TranscriptVersion
import dev.locus.core.database.UsageEventDao
import dev.locus.core.database.UsageEventEntity
import dev.locus.core.database.TaskRunDao
import dev.locus.core.database.TaskRunEntity
import dev.locus.core.database.ReceiptDao
import dev.locus.core.database.HelperUsageRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The Room DAOs in memory, following the SQL in Daos.kt: ordering, the hidden flag, the active leaf
 * with its fallback to the newest message, and cascading deletes. Full-text search isn't modelled
 * ([MessageDao.search] matches a plain substring of searchText); the FTS query itself is covered by
 * the sqlite3-based migration tests.
 */
class FakeDatabase : LocusDaos {
    /** Runs before a search looks through coding agents' transcripts: a test can hold it there. */
    var beforeTranscriptSearch: suspend () -> Unit = {}

    private data class Tables(
        val conversations: Map<String, ConversationEntity> = emptyMap(),
        val messages: List<MessageEntity> = emptyList(),
        val audit: List<AuditEntity> = emptyList(),
        val tasks: Map<String, ScheduledTaskEntity> = emptyMap(),
        val usageEvents: List<UsageEventEntity> = emptyList(),
        val fileChanges: List<FileChangeEntity> = emptyList(),
        val taskRuns: List<TaskRunEntity> = emptyList(),
        val projects: Map<String, ProjectEntity> = emptyMap(),
        val triggerEvents: List<TriggerEventEntity> = emptyList(),
        val proposals: Map<String, ProposalEntity> = emptyMap(),
        val externalChats: Map<String, ExternalAgentChatEntity> = emptyMap(),
        val outbox: Map<String, ReachMeOutboxEntity> = emptyMap(),
    )

    private val tables = MutableStateFlow(Tables())
    private var nextSeq = 1L

    private fun <T> select(query: (Tables) -> T): Flow<T> = tables.map(query).distinctUntilChanged()

    private fun write(change: (Tables) -> Tables) = synchronized(this) { tables.value = change(tables.value) }

    /** When set, [ConversationDao.deleteTemporary] fails with it before writing anything (a transaction that rolled back). */
    @Volatile var failTemporaryDelete: Exception? = null

    /** When set, [ConversationDao.upsert] fails with it: no chat can be made. */
    @Volatile var failChatUpsert: Exception? = null

    /** When set, [ConversationDao.delete] fails with it before writing anything (a delete that rolled back). */
    @Volatile var failChatDelete: Exception? = null

    /** When set, [ConversationDao.delete] completes [chatDeleteEntered] and waits for it before writing (a slow delete). */
    @Volatile var holdChatDelete: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    val chatDeleteEntered = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** Rows [ids] gone, with what ON DELETE CASCADE takes with them. */
    private fun Tables.without(ids: Set<String>) = copy(
        conversations = conversations - ids,
        messages = messages.filterNot { it.conversationId in ids },
        fileChanges = fileChanges.filterNot { it.conversationId in ids },
        taskRuns = taskRuns.filterNot { it.conversationId in ids },
        usageEvents = usageEvents.filterNot { it.conversationId in ids },
        proposals = proposals.filterValues { it.conversationId !in ids },
        externalChats = externalChats - ids,
    )

    /** [ConversationDao.tree]: [id] and the helpers under it, level by level. */
    private fun Tables.chatTree(id: String): List<String> {
        if (id !in conversations) return emptyList()
        val out = linkedSetOf(id)
        var level = setOf(id)
        while (level.isNotEmpty()) {
            level = conversations.values.filter { it.parentConversationId in level && it.id !in out }.map { it.id }.toSet()
            out += level
        }
        return out.toList()
    }

    /** [ConversationDao.orphanHelpers]. */
    private fun Tables.orphanHelpers(): List<String> =
        conversations.values.filter { it.parentConversationId != null && it.parentConversationId !in conversations }.flatMap { chatTree(it.id) }.distinct()

    /** When true, reading the task list fails (as a broken database would) from the next collection on. */
    @Volatile var failTaskReads = false

    /** How many times [MessageDao.observeVersion] ran, and how many message rows [MessageDao.viewRows] and [MessageDao.tree] returned; for read-cost tests. */
    var versionReads = 0
    var viewRowReads = 0
    var treeRowReads = 0

    /** Rows [MessageDao.usageRows] returned (roles and usage only, no content). */
    var usageRowReads = 0

    /** Which message-stats query each subscription used: "all", or "since <millis>". */
    val statsQueries: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** Collections of [ConversationDao.observeListed] running now (each one a query re-run on every write to the chats). */
    val listedCollections = java.util.concurrent.atomic.AtomicInteger()

    /** Leaf rows [MessageDao.activeLeaves] returned (each one is decoded by startup recovery). */
    var leafRowReads = 0

    /** Runs before each transcript read ([MessageDao.tree]) with its chat's id: a test holds one read here. */
    @Volatile var beforeTreeRead: suspend (String) -> Unit = {}

    /**
     * Runs before a message is added as its chat's leaf, outside the lock: a test deletes the chat here, between the
     * repository's own check and the insert.
     */
    @Volatile var beforeLeafInsert: suspend (MessageEntity) -> Unit = {}

    /** Rows for assertions. */
    val conversationRows: List<ConversationEntity> get() = tables.value.conversations.values.toList()
    val messageRows: List<MessageEntity> get() = tables.value.messages
    val auditRows: List<AuditEntity> get() = tables.value.audit
    val usageEventRows: List<UsageEventEntity> get() = tables.value.usageEvents
    val fileChangeRows: List<FileChangeEntity> get() = tables.value.fileChanges
    val taskRunRows: List<TaskRunEntity> get() = tables.value.taskRuns
    val projectRows: List<ProjectEntity> get() = tables.value.projects.values.toList()

    private fun Tables.visible() = conversations.values.filter { !it.hidden }.sortedWith(ORDER)

    /** ConversationDao.observeListed: visible chats plus external-agent chats that have their row. */
    private fun Tables.listed() = conversations.values
        .filter { !it.hidden || (it.agentType == dev.locus.core.model.Conversation.EXTERNAL_AGENT && it.id in externalChats) }
        .sortedWith(ORDER)
    private fun List<ConversationEntity>.withoutPrompts() = map { it.copy(systemPrompt = "") }

    private fun Tables.tree(id: String): List<TreeRow> {
        val leaf = conversations[id]?.activeLeafId
        return messages.filter { it.conversationId == id }.map { TreeRow(it, leaf) }
    }

    /** One proposal changed in one locked step, as the DAO's guarded updates do: 1 if [block] changed it, else 0. */
    private fun changeProposal(id: String, block: (ProposalEntity) -> ProposalEntity?): Int = synchronized(this) {
        val old = tables.value.proposals[id] ?: return 0
        val new = block(old) ?: return 0
        tables.value = tables.value.copy(proposals = tables.value.proposals + (id to new))
        1
    }

    private fun updateConversation(id: String, change: (ConversationEntity) -> ConversationEntity) = write { t ->
        val c = t.conversations[id] ?: return@write t
        t.copy(conversations = t.conversations + (id to change(c)))
    }

    override val projectDao: ProjectDao = object : ProjectDao {
        private fun Tables.sorted() = projects.values.sortedByDescending { it.updatedAt }
        override fun observeAll() = select { t -> t.sorted() }
        override suspend fun all() = tables.value.sorted()
        override fun observe(id: String) = select { t -> t.projects[id] }
        override suspend fun get(id: String) = tables.value.projects[id]
        override suspend fun upsert(project: ProjectEntity) = write { t -> t.copy(projects = t.projects + (project.id to project)) }
        override suspend fun touch(id: String, updatedAt: Long) = write { t ->
            val p = t.projects[id] ?: return@write t
            t.copy(projects = t.projects + (id to p.copy(updatedAt = updatedAt)))
        }
        override suspend fun delete(id: String) = write { t -> t.copy(projects = t.projects - id) }
    }

    override val conversationDao: ConversationDao = object : ConversationDao {
        /** ConversationDao.runChats, following RUN_CHATS, whose SQL the sqlite3 tests run for real. */
        private fun Tables.runChatRows(taskId: String): List<RunChatRow> = let { t ->
                t.conversations.values.filter { it.runOfTaskId == taskId && it.parentConversationId == null }
                    .sortedWith(compareByDescending<ConversationEntity> { it.createdAt }.thenByDescending { it.id })
                    .map { c ->
                        RunChatRow(
                            id = c.id,
                            pinned = c.pinned,
                            userMessages = t.messages.count { it.conversationId == c.id && it.role == "USER" && it.searchText != null },
                            waiting = t.proposals.values.any { it.conversationId == c.id && !it.dismissed && it.status !in setOf("DONE", "DECLINED") },
                            inFlight = t.tasks.values.any { it.runConversationId == c.id || it.lastConversationId == c.id } || t.taskRuns.any { it.conversationId == c.id && it.endedAt == null },
                        )
                    }
            }

        /** ConversationDao.stillPrunable, following RUN_CHATS_STILL_PRUNABLE. */
        private fun Tables.stillPrunable(taskId: String, ids: List<String>): List<String> = runChatRows(taskId)
            .filter { it.id in ids && !it.pinned && it.userMessages <= dev.locus.core.database.RUN_OWN_USER_MESSAGES && !it.waiting && !it.inFlight }
            .map { it.id }

        // LIST_COLUMNS: list queries read the system prompt as empty, as the real ones do.
        override fun observeAll() = select { t -> t.conversations.values.sortedWith(ORDER).withoutPrompts() }
        override fun observeVisible() = select { t -> t.visible().withoutPrompts() }
        override fun observeListed() = select { t -> t.listed().withoutPrompts() }
            .onStart { listedCollections.incrementAndGet() }
            .onCompletion { listedCollections.decrementAndGet() }
        override suspend fun children(parentId: String) =
            tables.value.conversations.values.filter { it.parentConversationId == parentId }.sortedBy { it.createdAt }
        override fun observeByParentCall(callId: String) = select { t -> t.conversations.values.firstOrNull { it.parentCallId == callId } }
        override suspend fun byParentCall(callId: String) = tables.value.conversations.values.firstOrNull { it.parentCallId == callId }
        override suspend fun helpersWithStatus(status: String) = tables.value.conversations.values.filter { it.hidden && it.agentStatus == status }
        override suspend fun temporaryChats() = tables.value.let { t ->
            t.conversations.values.filter { it.hidden && it.parentConversationId == null && it.id !in t.externalChats }
        }
        override suspend fun countChildren(parentId: String, type: String) =
            tables.value.conversations.values.count { it.parentConversationId == parentId && it.agentType == type }
        override suspend fun setAgentStatus(id: String, status: String) = updateConversation(id) { it.copy(agentStatus = status) }
        override suspend fun setPinned(id: String, pinned: Boolean) = updateConversation(id) { it.copy(pinned = pinned) }
        override fun observe(id: String) = select { t -> t.conversations[id] }
        override suspend fun get(id: String) = tables.value.conversations[id]
        override suspend fun upsert(conversation: ConversationEntity) {
            failChatUpsert?.let { throw it }
            write { t -> t.copy(conversations = t.conversations + (conversation.id to conversation)) }
        }

        override suspend fun touch(id: String, updatedAt: Long) = updateConversation(id) { it.copy(updatedAt = updatedAt) }
        override suspend fun setProvider(id: String, providerId: String) = updateConversation(id) { it.copy(providerId = providerId) }
        override suspend fun setModelOverride(id: String, model: String?) = updateConversation(id) { it.copy(modelOverride = model) }
        override suspend fun modelOverrides(providerId: String) =
            tables.value.conversations.values.filter { it.providerId == providerId }.mapNotNull { it.modelOverride?.takeIf(String::isNotEmpty) }.distinct()
        override suspend fun setEffort(id: String, effort: String?) = updateConversation(id) { it.copy(effort = effort) }
        override suspend fun keepEffort(providerId: String, orphans: Boolean, known: List<String>, effort: String): Int {
            var changed = 0
            write { t ->
                val updated = t.conversations.mapValues { (_, c) ->
                    val follows = c.providerId == providerId || (orphans && (c.providerId == null || c.providerId !in known))
                    if (c.effort == null && c.parentConversationId == null && follows && t.messages.any { it.conversationId == c.id }) {
                        changed++
                        c.copy(effort = effort)
                    } else {
                        c
                    }
                }
                t.copy(conversations = updated)
            }
            return changed
        }
        override suspend fun setPlanMode(id: String, on: Boolean) = updateConversation(id) { it.copy(planMode = on) }
        override suspend fun setChatOnly(id: String, on: Boolean) = updateConversation(id) { it.copy(chatOnly = on) }
        override suspend fun setToolDiscovery(id: String, version: String?) = updateConversation(id) { it.copy(toolDiscovery = version) }
        override suspend fun setAgentType(id: String, agentType: String?, hidden: Boolean) =
            updateConversation(id) { it.copy(agentType = agentType, hidden = hidden) }
        override suspend fun setDisabledTools(id: String, keys: String) = updateConversation(id) { it.copy(disabledTools = keys) }
        override suspend fun setProject(id: String, projectId: String?, memory: String?, systemPrompt: String, mcpFirst: String) =
            updateConversation(id) { it.copy(projectId = projectId, projectMemory = memory, systemPrompt = systemPrompt, mcpFirst = mcpFirst) }
        override suspend fun releaseProject(projectId: String) = write { t ->
            t.copy(conversations = t.conversations.mapValues { (_, c) -> if (c.projectId == projectId) c.copy(projectId = null) else c })
        }
        override suspend fun setActiveLeaf(id: String, leafId: String?) = updateConversation(id) { it.copy(activeLeafId = leafId) }
        override suspend fun rename(id: String, title: String) = updateConversation(id) { it.copy(title = title) }
        override suspend fun nameRunChat(id: String, title: String, taskId: String) = updateConversation(id) { it.copy(title = title, runOfTaskId = taskId) }
        override suspend fun detachRun(id: String): Int = synchronized(this@FakeDatabase) {
            if (tables.value.conversations[id]?.runOfTaskId == null) return 0
            updateConversation(id) { it.copy(runOfTaskId = null) }
            1
        }
        override suspend fun linkedRuns() = tables.value.conversations.values.mapNotNull { c ->
            c.runOfTaskId?.let { dev.locus.core.database.LinkedRunRow(c.id, c.title, it) }
        }
        override suspend fun detachRuns(ids: List<String>) = write { t ->
            t.copy(conversations = t.conversations.mapValues { (id, c) -> if (id in ids) c.copy(runOfTaskId = null) else c })
        }
        override suspend fun stillPrunable(taskId: String, ids: List<String>) = tables.value.stillPrunable(taskId, ids)
        // One write, as Room's @Transaction commits it.
        override suspend fun deleteRunChats(taskId: String, ids: List<String>): List<String> = synchronized(this@FakeDatabase) {
            val t = tables.value
            t.stillPrunable(taskId, ids).flatMap { t.chatTree(it) }.distinct().also { all -> tables.value = t.without(all.toSet()) }
        }
        override suspend fun runChats(taskId: String) = tables.value.runChatRows(taskId)
        override suspend fun renameIf(id: String, expected: String, title: String): Int = synchronized(this@FakeDatabase) {
            if (tables.value.conversations[id]?.title != expected) return 0
            updateConversation(id) { it.copy(title = title) }
            1
        }
        override suspend fun delete(id: String) {
            beforeChatDelete()
            write { t -> t.without(setOf(id)) }
        }

        private suspend fun beforeChatDelete() {
            holdChatDelete?.let { hold ->
                chatDeleteEntered.complete(Unit)
                hold.await()
            }
            failChatDelete?.let { throw it }
        }
        override suspend fun tree(id: String) = tables.value.chatTree(id)
        override suspend fun orphanHelpers() = tables.value.orphanHelpers()
        override suspend fun deleteAll(ids: List<String>) = write { t -> t.without(ids.toSet()) }
        override suspend fun existingIds(ids: List<String>) = tables.value.conversations.keys.filter { it in ids.toSet() }
        // One write each, as Room's @Transaction commits them.
        override suspend fun deleteTree(id: String): List<String> {
            beforeChatDelete()
            return synchronized(this@FakeDatabase) {
                tables.value.chatTree(id).also { ids -> tables.value = tables.value.without(ids.toSet()) }
            }
        }
        override suspend fun deleteOrphanHelpers(): List<String> = synchronized(this@FakeDatabase) {
            tables.value.orphanHelpers().also { ids -> tables.value = tables.value.without(ids.toSet()) }
        }
        override suspend fun keepUsage(events: List<UsageEventEntity>) = usageEventDao.insertAll(events)
        override suspend fun detachUsage(ids: List<String>) = write { t ->
            t.copy(usageEvents = t.usageEvents.map { if (it.conversationId in ids) it.copy(conversationId = null) else it })
        }
        override suspend fun forgetAudit(ids: List<String>) = write { t -> t.copy(audit = t.audit.filterNot { it.conversationId in ids }) }
        override suspend fun deleteTemporary(ids: List<String>, kept: List<UsageEventEntity>) {
            failTemporaryDelete?.let { throw it }
            write { t ->
                val gone = ids.toSet()
                t.copy(
                    usageEvents = t.usageEvents.map { if (it.conversationId in gone) it.copy(conversationId = null) else it } +
                        kept.mapIndexed { i, e -> e.copy(seq = t.usageEvents.size + i + 1L) },
                    audit = t.audit.filterNot { it.conversationId in gone },
                ).without(gone)
            }
        }
        override suspend fun importedStamps() = tables.value.conversations.values.filter { it.id.startsWith("imported-") }
            .map { ImportedStamp(it.id, it.updatedAt, it.pinned) }
        override fun observeEmptyIds() = select { t ->
            t.conversations.values.filter { c -> !c.hidden && t.messages.none { it.conversationId == c.id } }.map { it.id }
        }
    }

    // One override per query of the DAO it stands in for.
    @Suppress("TooManyFunctions")
    override val externalAgentChatDao: ExternalAgentChatDao = object : ExternalAgentChatDao {
        // As Android's own SQLite would fail on a row past its CursorWindow (the bundled driver Room uses has no such
        // limit): code that reads a transcript whole when it may be large fails here too, not only on some phones.
        override suspend fun get(id: String) = tables.value.externalChats[id]?.also { row ->
            check(row.transcript.toByteArray().size <= CURSOR_WINDOW_BYTES) { "Row too big to fit into CursorWindow" }
        }
        override suspend fun transcriptBytes(id: String) = tables.value.externalChats[id]?.transcript?.toByteArray()?.size?.toLong()
        override suspend fun transcriptPart(id: String, start: Long, count: Int): ByteArray? {
            val bytes = tables.value.externalChats[id]?.transcript?.toByteArray() ?: return null
            val from = (start - 1).toInt().coerceIn(0, bytes.size)
            return bytes.copyOfRange(from, (from + count).coerceAtMost(bytes.size))
        }
        override suspend fun head(id: String) = tables.value.externalChats[id]?.copy(transcript = "")
        override suspend fun upsert(chat: ExternalAgentChatEntity) = write { t ->
            require(t.conversations.containsKey(chat.conversationId)) { "FOREIGN KEY constraint failed: no conversation ${chat.conversationId}" }
            t.copy(externalChats = t.externalChats + (chat.conversationId to chat))
        }
        override suspend fun upsertConversation(chat: ConversationEntity) = conversationDao.upsert(chat)
        private fun update(id: String, change: (ExternalAgentChatEntity) -> ExternalAgentChatEntity) = write { t ->
            val row = t.externalChats[id] ?: return@write t
            t.copy(externalChats = t.externalChats + (id to change(row)))
        }
        override suspend fun delete(id: String) = write { t -> t.copy(externalChats = t.externalChats - id) }
        override suspend fun setSession(id: String, sessionId: String?, at: Long) = update(id) { it.copy(acpSessionId = sessionId, updatedAt = at) }
        override suspend fun setTranscript(id: String, transcript: String, at: Long) = update(id) { it.copy(transcript = transcript, updatedAt = at) }
        override suspend fun findBySession(agentId: String, hostId: String?, sessionId: String) =
            tables.value.externalChats.values.firstOrNull { it.agentId == agentId && it.hostId == hostId && it.acpSessionId == sessionId }?.conversationId
        override fun observeRows() = select { t ->
            t.externalChats.values.mapNotNull { e ->
                val c = t.conversations[e.conversationId] ?: return@mapNotNull null
                ExternalAgentChatRow(e.conversationId, c.title, c.projectId, e.agentId, e.hostId, e.updatedAt, e.cwd)
            }.sortedByDescending { it.updatedAt }
        }
        // EXTERNAL_EMPTY_IDS: no item of type "user" or "handoff" in the transcript's items (JSON1 in the real query).
        override fun observeEmptyIds() = select { t -> t.externalChats.values.filterNot { hasUserItem(it.transcript) }.map { it.conversationId } }
        // EXTERNAL_SEARCH_TEXT: SQLite's lower() changes ASCII letters only, and text outside ASCII always passes.
        override suspend fun searchText(folded: String): List<String> {
            beforeTranscriptSearch()
            return tables.value.externalChats.values
                .filter { chat -> chat.transcript.any { it.code > 127 } || folded in chat.transcript.lowercase() }
                .sortedByDescending { it.updatedAt }.map { it.conversationId }
        }
    }

    override val messageDao: MessageDao = object : MessageDao {
        // Like Room, this re-runs on every write and doesn't skip equal results (Room only knows which
        // tables changed); callers deduplicate. Counted in [versionReads].
        override fun observeVersion(conversationId: String) = tables.map { t ->
            versionReads++
            val mine = t.messages.filter { it.conversationId == conversationId }
            TranscriptVersion(mine.size, mine.maxOfOrNull { it.seq } ?: 0L, t.conversations[conversationId]?.activeLeafId)
        }
        override suspend fun viewRows(conversationId: String, after: Long, upTo: Long) =
            tables.value.messages.filter { it.conversationId == conversationId && it.seq > after && it.seq <= upTo }.map {
                MessageViewRow(
                    it.seq, it.id, it.conversationId, it.role, it.partsJson, it.createdAt, it.format, it.usageJson, it.parentId,
                    it.providerId, it.model, it.firstTokenMs, it.totalMs, it.fallbackFrom,
                )
            }.also { viewRowReads += it.size }
        // MESSAGE_USAGE_ROWS, whose SQL the sqlite3 tests run for real.
        override suspend fun usageRows(conversationId: String, after: Long, upTo: Long) =
            tables.value.messages.filter { it.conversationId == conversationId && it.seq > after && it.seq <= upTo }
                .map { MessageUsageRow(it.seq, it.role, it.usageJson, it.providerId, it.model, it.createdAt, it.totalMs) }
                .also { usageRowReads += it.size }
        override suspend fun tree(conversationId: String): List<TreeRow> {
            beforeTreeRead(conversationId)
            return tables.value.tree(conversationId).also { treeRowReads += it.size }
        }
        override suspend fun activeLeaves() = tables.value.let { t ->
            // ACTIVE_LEAVES leaves out imported archives by id prefix.
            t.visible().filterNot { it.id.startsWith(dev.locus.core.model.ImportedChats.PREFIX) }.mapNotNull { c ->
                // MessageDao.leaf: the active leaf if it's one of the chat's messages, else its newest message.
                val mine = t.messages.filter { it.conversationId == c.id }
                (mine.firstOrNull { it.id == c.activeLeafId } ?: mine.maxByOrNull { it.seq })?.let { LeafRow(c.id, it.role, it.partsJson) }
            }
        }.also { leafRowReads += it.size }
        override suspend fun insert(message: MessageEntity) = write { t ->
            require(t.conversations.containsKey(message.conversationId)) { "FOREIGN KEY constraint failed: no conversation ${message.conversationId}" }
            require(t.messages.none { it.id == message.id }) { "UNIQUE constraint failed: messages.id ${message.id}" }
            t.copy(messages = t.messages + message.copy(seq = nextSeq++))
        }
        override suspend fun insertAll(messages: List<MessageEntity>) = messages.forEach { insert(it) }
        override suspend fun upsertImportedConversation(conversation: ConversationEntity) = conversationDao.upsert(conversation)
        override suspend fun deleteImportedConversation(id: String) = conversationDao.delete(id)

        /** One write, as Room's transaction: either the whole chat is there afterwards or none of it. */
        override suspend fun saveImportedChat(conversation: ConversationEntity, messages: List<MessageEntity>, replacing: Boolean) = write { t ->
            val kept = if (replacing) t.copy(conversations = t.conversations - conversation.id, messages = t.messages.filterNot { it.conversationId == conversation.id }) else t
            val ids = kept.messages.mapTo(HashSet()) { it.id }
            messages.forEach { m ->
                require(m.conversationId == conversation.id) { "FOREIGN KEY constraint failed: no conversation ${m.conversationId}" }
                require(ids.add(m.id)) { "UNIQUE constraint failed: messages.id ${m.id}" }
            }
            kept.copy(
                conversations = kept.conversations + (conversation.id to conversation),
                messages = kept.messages + messages.map { it.copy(seq = nextSeq++) },
            )
        }
        override suspend fun leaf(conversationId: String): String? {
            val t = tables.value
            val mine = t.messages.filter { it.conversationId == conversationId }
            val active = t.conversations[conversationId]?.activeLeafId
            return mine.firstOrNull { it.id == active }?.id ?: mine.maxByOrNull { it.seq }?.id
        }
        override suspend fun search(match: String, tokens: Int, limit: Int, skip: Collection<String>): List<MessageHitRow> {
            val t = tables.value
            val words = match.split(' ').map { it.trim('"', '*') }.filter { it.isNotBlank() }
            return t.messages
                .filter { m -> m.id !in skip && t.conversations[m.conversationId]?.hidden == false && words.all { w -> m.searchText.orEmpty().contains(w, ignoreCase = true) } }
                .groupBy { it.conversationId }.values.map { it.maxBy { m -> m.seq } }
                .sortedWith(compareByDescending<MessageEntity> { it.createdAt }.thenByDescending { it.seq })
                .take(limit)
                .map { MessageHitRow(it.id, it.conversationId, it.role, it.createdAt, it.searchText.orEmpty()) }
        }
        override suspend fun links(conversationId: String) = tables.value.tree(conversationId).map { LinkRow(it.message.id, it.message.parentId, it.activeLeafId) }
        override suspend fun parentOf(id: String) = tables.value.messages.firstOrNull { it.id == id }?.parentId
        override suspend fun partsOf(id: String) = tables.value.messages.firstOrNull { it.id == id }?.partsJson
        override suspend fun partsMentioning(fragment: String) = tables.value.messages.filter { fragment in it.partsJson }.map { it.partsJson }
        override suspend fun moveLeaf(conversationId: String, leafId: String, updatedAt: Long) =
            updateConversation(conversationId) { it.copy(activeLeafId = leafId, updatedAt = updatedAt) }

        // One write, as Room's @Transaction commits it: observers never see the row added with the old leaf.
        override suspend fun insertAsLeaf(message: MessageEntity, updatedAt: Long) {
            beforeLeafInsert(message)
            write { t -> t.withLeaf(message, updatedAt) }
        }

        override suspend fun chatExists(conversationId: String) = tables.value.conversations.containsKey(conversationId)

        // One write, as the transaction: the chat can't be deleted between the check and the insert.
        override suspend fun insertAsLeafIfChat(message: MessageEntity, updatedAt: Long): Boolean {
            beforeLeafInsert(message)
            return synchronized(this@FakeDatabase) {
                val there = tables.value.conversations.containsKey(message.conversationId)
                if (there) tables.value = tables.value.withLeaf(message, updatedAt)
                there
            }
        }

        override suspend fun exists(id: String) = tables.value.messages.any { it.id == id }

        private fun Tables.withLeaf(message: MessageEntity, updatedAt: Long): Tables {
            require(conversations.containsKey(message.conversationId)) { "FOREIGN KEY constraint failed: no conversation ${message.conversationId}" }
            require(messages.none { it.id == message.id }) { "UNIQUE constraint failed: messages.id ${message.id}" }
            val c = conversations.getValue(message.conversationId)
            return copy(
                messages = messages + message.copy(seq = nextSeq++),
                conversations = conversations + (c.id to c.copy(activeLeafId = message.id, updatedAt = updatedAt)),
            )
        }
        override fun observeStats(since: Long) = select { t ->
            val byId = t.messages.associateBy { it.id }
            t.messages.filter { it.createdAt >= since && it.copiedFrom == null }
                .map { MessageStatRow(it.conversationId, it.role, it.createdAt, it.usageJson, it.parentId?.let(byId::get)?.createdAt) }
        }.also { statsQueries += "since $since" }
        // MESSAGE_STATS_ALL: the same rows with no window.
        override fun observeAllStats() = observeStats(Long.MIN_VALUE).also { statsQueries[statsQueries.lastIndex] = "all" }
    }

    override val auditDao: AuditDao = object : AuditDao {
        override fun observeRecent(limit: Int) = select { t -> t.audit.sortedByDescending { it.startedAt }.take(limit) }
        override suspend fun insert(entry: AuditEntity) = write { t -> t.copy(audit = t.audit + entry) }
        override suspend fun forCalls(conversationId: String, callIds: List<String>) =
            tables.value.audit.filter { it.conversationId == conversationId && it.callId in callIds }
        override suspend fun deleteForConversation(conversationId: String) = write { t -> t.copy(audit = t.audit.filterNot { it.conversationId == conversationId }) }
        override fun observeStats(since: Long) = select { t ->
            t.audit.filter { it.startedAt >= since }.map { AuditStatRow(it.conversationId, it.toolName, it.decision, it.isError, it.startedAt, it.finishedAt) }
        }
        override fun observeFiltered(
            since: Long, conversationId: String?, allTools: Boolean, tools: List<String>, allDecisions: Boolean, decisions: List<String>,
            onlyErrors: Boolean, pattern: String?, textTools: List<String>, limit: Int, until: Long, withHelpers: Boolean,
        ) = select { t ->
            val needle = pattern?.trim('%')
            val helpers = if (withHelpers) t.conversations.values.filter { it.parentConversationId == conversationId }.map { it.id }.toSet() else emptySet()
            t.audit.filter { e ->
                e.startedAt >= since && e.startedAt <= until && (conversationId == null || e.conversationId == conversationId || e.conversationId in helpers) &&
                    (allTools || e.toolName in tools) && (allDecisions || e.decision in decisions) && (!onlyErrors || e.isError) &&
                    (needle == null || e.toolName in textTools || needle in e.argumentsJson || needle in e.resultPreview)
            }.sortedByDescending { it.startedAt }.take(limit)
        }
        /** The text a `LIKE '%…%'` pattern looks for, with its `\` escapes undone. */
        private fun needle(pattern: String) = Regex("\\\\(.)").replace(pattern.removePrefix("%").removeSuffix("%"), "$1")

        /** [AuditDao.observeSearch] and [AuditDao.observeSearchScan]: the same rows, as the SQL's LIKE recheck decides them. */
        private fun search(
            pattern: String, textTools: List<String>, titleChats: List<String>, allChats: Boolean, chats: List<String>, since: Long, until: Long,
            allTools: Boolean, tools: List<String>, allDecisions: Boolean, decisions: List<String>, onlyErrors: Boolean, limit: Int,
        ) = select { t ->
            val text = needle(pattern)
            t.audit.filter { e ->
                e.startedAt >= since && e.startedAt <= until && (allChats || e.conversationId in chats) &&
                    (allTools || e.toolName in tools) && (allDecisions || e.decision in decisions) && (!onlyErrors || e.isError) &&
                    (e.toolName in textTools || e.conversationId in titleChats || e.argumentsJson.contains(text, ignoreCase = true) ||
                        e.resultPreview.contains(text, ignoreCase = true))
            }.sortedByDescending { it.startedAt }.take(limit)
        }
        override fun observeSearch(
            match: String, pattern: String, textTools: List<String>, titleChats: List<String>, allChats: Boolean, chats: List<String>, since: Long,
            until: Long, allTools: Boolean, tools: List<String>, allDecisions: Boolean, decisions: List<String>, onlyErrors: Boolean, limit: Int,
        ) = search(pattern, textTools, titleChats, allChats, chats, since, until, allTools, tools, allDecisions, decisions, onlyErrors, limit)
        override fun observeSearchScan(
            pattern: String, textTools: List<String>, titleChats: List<String>, allChats: Boolean, chats: List<String>, since: Long,
            until: Long, allTools: Boolean, tools: List<String>, allDecisions: Boolean, decisions: List<String>, onlyErrors: Boolean, limit: Int,
        ) = search(pattern, textTools, titleChats, allChats, chats, since, until, allTools, tools, allDecisions, decisions, onlyErrors, limit)
        override fun observeTitleMatches(pattern: String) = select { t ->
            t.conversations.values.filter { it.title.contains(needle(pattern), ignoreCase = true) }.map { it.id }.sorted()
        }
        override fun observeHelperChats(conversationId: String) = select { t ->
            t.conversations.values.filter { it.parentConversationId == conversationId }.map { it.id }.sorted()
        }
        /** The no-text browse queries: [observeFiltered] with no pattern. */
        private fun browse(
            since: Long, until: Long, conversationId: String?, withHelpers: Boolean, allTools: Boolean, tools: List<String>,
            allDecisions: Boolean, decisions: List<String>, onlyErrors: Boolean, limit: Int,
        ) = observeFiltered(since, conversationId, allTools, tools, allDecisions, decisions, onlyErrors, null, emptyList(), limit, until, withHelpers)
        override fun observeBrowse(since: Long, until: Long, allTools: Boolean, tools: List<String>, allDecisions: Boolean, decisions: List<String>, onlyErrors: Boolean, limit: Int) =
            browse(since, until, null, false, allTools, tools, allDecisions, decisions, onlyErrors, limit)
        override fun observeBrowseChat(conversationId: String, since: Long, until: Long, allTools: Boolean, tools: List<String>, allDecisions: Boolean, decisions: List<String>, onlyErrors: Boolean, limit: Int) =
            browse(since, until, conversationId, false, allTools, tools, allDecisions, decisions, onlyErrors, limit)
        override fun observeBrowseChatAndHelpers(conversationId: String, since: Long, until: Long, allTools: Boolean, tools: List<String>, allDecisions: Boolean, decisions: List<String>, onlyErrors: Boolean, limit: Int) =
            browse(since, until, conversationId, true, allTools, tools, allDecisions, decisions, onlyErrors, limit)
        override fun observeToolNames() = select { t -> t.audit.map { it.toolName }.distinct() }
        override fun observeCounts(since: Long, conversationId: String?) = select { t ->
            val rows = t.audit.filter { it.startedAt >= since && (conversationId == null || it.conversationId == conversationId) }
            AuditCountRow(rows.size, rows.count(::failed))
        }
        override fun observeCountsByChat(since: Long) = select { t ->
            t.audit.filter { it.startedAt >= since }.groupBy { it.conversationId }.map { (chat, rows) -> AuditChatCountRow(chat, rows.size, rows.count(::failed)) }
        }
        private fun failed(call: AuditEntity) = call.isError && call.decision !in setOf("USER_DENIED", "POLICY_DENIED", "REVIEWER_DENIED")
    }

    override val scheduledTaskDao: ScheduledTaskDao = object : ScheduledTaskDao {
        override fun observeAll() = select { t -> t.tasks.values.sortedByDescending { it.createdAt } }
            .onStart { if (failTaskReads) throw java.io.IOException("disk I/O error") }
        override suspend fun get(id: String) = tables.value.tasks[id]
        override suspend fun upsert(task: ScheduledTaskEntity) = write { t -> t.copy(tasks = t.tasks + (task.id to task)) }
        // Its events go with it (ON DELETE CASCADE).
        override suspend fun delete(id: String) = write { t -> t.copy(tasks = t.tasks - id, triggerEvents = t.triggerEvents.filterNot { it.taskId == id }) }

        /** Changes task [id] with [change] in one locked step, as one UPDATE would; returns the rows changed. */
        private fun update(id: String, change: (ScheduledTaskEntity) -> ScheduledTaskEntity?): Int = synchronized(this@FakeDatabase) {
            val old = tables.value.tasks[id] ?: return 0
            val new = change(old) ?: return 0
            tables.value = tables.value.copy(tasks = tables.value.tasks + (id to new))
            1
        }

        override suspend fun setDefinition(
            id: String, title: String, prompt: String, intervalMinutes: Long,
            requiresCharging: Boolean, unmeteredOnly: Boolean, batteryNotLow: Boolean,
        ) = update(id) {
            it.copy(title = title, prompt = prompt, intervalMinutes = intervalMinutes,
                requiresCharging = requiresCharging, unmeteredOnly = unmeteredOnly, batteryNotLow = batteryNotLow)
        }

        override suspend fun setEnabled(id: String, enabled: Boolean) = update(id) { it.copy(enabled = enabled) }

        override suspend fun setKeepRuns(id: String, keepRuns: Int) = update(id) { it.copy(keepRuns = keepRuns) }

        override suspend fun setTrigger(id: String, triggerJson: String?) = update(id) { it.copy(triggerJson = triggerJson, triggerStateJson = null) }

        override suspend fun setTriggerState(id: String, stateJson: String?) = update(id) { it.copy(triggerStateJson = stateJson) }

        override suspend fun markSeen(id: String) = update(id) { it.copy(lastSeenRunAt = it.lastRunAt) }

        override suspend fun markSeenForChat(conversationId: String): Int = synchronized(this@FakeDatabase) {
            val ran = tables.value.tasks.values.filter { it.lastConversationId == conversationId && it.lastRunAt != null }
            tables.value = tables.value.copy(tasks = tables.value.tasks + ran.associate { it.id to it.copy(lastSeenRunAt = it.lastRunAt) })
            ran.size
        }

        override suspend fun markAllSeen(): Int = synchronized(this@FakeDatabase) {
            val ran = tables.value.tasks.values.filter { it.lastRunAt != null }
            tables.value = tables.value.copy(tasks = tables.value.tasks + ran.associate { it.id to it.copy(lastSeenRunAt = it.lastRunAt) })
            ran.size
        }

        override suspend fun setNotify(id: String, mode: String) = update(id) { it.copy(notifyMode = mode) }

        // Following ScheduledTaskDao.setLastRun: a no-news run is marked seen, and doesn't replace an unread result.
        override suspend fun setLastRun(id: String, at: Long, conversationId: String, summary: String?, outcome: String, noNews: Boolean) {
            update(id) {
                val unread = it.lastRunAt != null && (it.lastSeenRunAt == null || it.lastSeenRunAt!! < it.lastRunAt!!)
                if (noNews && unread) return@update null
                it.copy(
                    lastRunAt = at, lastConversationId = conversationId, lastSummary = summary, lastOutcome = outcome,
                    lastNoNews = noNews, lastSeenRunAt = if (noNews) at else it.lastSeenRunAt,
                )
            }
        }

        // Following CLAIM_RUN, whose WHERE clause the sqlite3 tests run for real.
        private fun ScheduledTaskEntity.claimable(workId: String, staleBefore: Long) =
            runWorkId == null || runStartedAt == null || runStartedAt!! <= staleBefore || (runWorkId == workId && runConversationId == null)

        override suspend fun claimRunRow(id: String, workId: String, now: Long, staleBefore: Long) = update(id) { t ->
            if (t.claimable(workId, staleBefore)) t.copy(runWorkId = workId, runConversationId = null, runStartedAt = now) else null
        }

        // Room runs the interface's default in a transaction; here the lock stands in for it.
        override suspend fun claimRun(id: String, workId: String, now: Long, staleBefore: Long): ScheduledTaskEntity? = synchronized(this@FakeDatabase) {
            val before = tables.value.tasks[id] ?: return null
            if (!before.claimable(workId, staleBefore)) return null
            tables.value = tables.value.copy(tasks = tables.value.tasks + (id to before.copy(runWorkId = workId, runConversationId = null, runStartedAt = now)))
            before
        }

        override suspend fun setRunConversation(id: String, workId: String, conversationId: String) = update(id) {
            if (it.runWorkId == workId) it.copy(runConversationId = conversationId) else null
        }

        override suspend fun releaseRun(id: String, workId: String) = update(id) {
            if (it.runWorkId == workId) it.copy(runWorkId = null, runConversationId = null, runStartedAt = null) else null
        }
    }

    /** Needs you's proposals, for assertions. */
    val proposalRows: List<ProposalEntity> get() = tables.value.proposals.values.sortedBy { it.createdAt }

    /** Following the SQL in Daos.kt (CLAIM_PROPOSAL and the guarded updates), each change in one locked step. */
    override val proposalDao: ProposalDao = object : ProposalDao {
        override suspend fun insert(proposal: ProposalEntity) = write { t ->
            check(t.conversations.containsKey(proposal.conversationId)) { "FOREIGN KEY constraint failed" }
            check(proposal.id !in t.proposals) { "UNIQUE constraint failed" }
            t.copy(proposals = t.proposals + (proposal.id to proposal))
        }
        override suspend fun get(id: String) = tables.value.proposals[id]
        override fun observeOpen() = select { t ->
            t.proposals.values.filter { !it.dismissed && it.status !in setOf("DONE", "DECLINED") }
                .sortedWith(compareByDescending<ProposalEntity> { it.createdAt }.thenByDescending { it.id })
        }
        override suspend fun pendingDuplicate(conversationId: String, taskId: String?, toolName: String, argumentsJson: String, now: Long) =
            tables.value.proposals.values.firstOrNull {
                (it.conversationId == conversationId || (taskId != null && it.taskId == taskId)) &&
                    it.toolName == toolName && it.argumentsJson == argumentsJson && it.status == "PENDING" && it.expiresAt > now
            }?.id
        override suspend fun pruneSettled(before: Long): Int = synchronized(this@FakeDatabase) {
            val gone = tables.value.proposals.values.filter { it.status != "RUNNING" && it.createdAt < before }.map { it.id }.toSet()
            tables.value = tables.value.copy(proposals = tables.value.proposals - gone)
            gone.size
        }
        override suspend fun pendingCount(now: Long) = tables.value.proposals.values.count { it.status == "PENDING" && it.expiresAt > now }

        override suspend fun claim(id: String, now: Long) = changeProposal(id) { if (it.status == "PENDING" && it.expiresAt > now) it.copy(status = "RUNNING", decidedAt = now) else null }
        override suspend fun finish(id: String, status: String, outcome: String?) = changeProposal(id) { if (it.status == "RUNNING") it.copy(status = status, outcome = outcome) else null }
        override suspend fun decline(id: String, now: Long) = changeProposal(id) { if (it.status == "PENDING") it.copy(status = "DECLINED", decidedAt = now) else null }
        override suspend fun dismiss(id: String) = changeProposal(id) { it.copy(dismissed = true) }
        override suspend fun interruptRunning(outcome: String): Int = synchronized(this@FakeDatabase) {
            val running = tables.value.proposals.values.filter { it.status == "RUNNING" }
            tables.value = tables.value.copy(proposals = tables.value.proposals + running.associate { it.id to it.copy(status = "INTERRUPTED", outcome = outcome) })
            running.size
        }
    }

    /** The reach-me outbox's rows, oldest first, for assertions. */
    val outboxRows: List<ReachMeOutboxEntity> get() = tables.value.outbox.values.sortedWith(compareBy({ it.createdAt }, { it.id }))

    override val reachMeOutboxDao: ReachMeOutboxDao = object : ReachMeOutboxDao {
        private fun oldestFirst(rows: Collection<ReachMeOutboxEntity>) = rows.sortedWith(compareBy({ it.createdAt }, { it.id }))
        override suspend fun insert(rows: List<ReachMeOutboxEntity>) = write { t ->
            check(rows.none { it.id in t.outbox }) { "UNIQUE constraint failed" }
            t.copy(outbox = t.outbox + rows.associateBy { it.id })
        }
        override suspend fun update(rows: List<ReachMeOutboxEntity>) = write { t ->
            t.copy(outbox = t.outbox + rows.filter { it.id in t.outbox }.associateBy { it.id })
        }
        override suspend fun due(now: Long, staleBefore: Long) = oldestFirst(
            tables.value.outbox.values.filter {
                (it.state == ReachMeOutboxEntity.QUEUED && it.nextAttemptAt <= now) || (it.state == ReachMeOutboxEntity.SENDING && it.updatedAt <= staleBefore)
            },
        )
        override suspend fun nextDue(staleAfter: Long) = tables.value.outbox.values.mapNotNull {
            when (it.state) {
                ReachMeOutboxEntity.QUEUED -> it.nextAttemptAt
                ReachMeOutboxEntity.SENDING -> it.updatedAt + staleAfter
                else -> null
            }
        }.minOrNull()
        override suspend fun forTask(taskId: String) = oldestFirst(tables.value.outbox.values.filter { it.taskId == taskId })
        override fun observeAll() = select { t -> oldestFirst(t.outbox.values) }
        override suspend fun deleteForTask(taskId: String) = write { t -> t.copy(outbox = t.outbox.filterValues { it.taskId != taskId }) }
        override suspend fun prune(deliveredBefore: Long, gaveUpBefore: Long): Int = synchronized(this@FakeDatabase) {
            val gone = tables.value.outbox.values.filter {
                (it.state == ReachMeOutboxEntity.DELIVERED && it.updatedAt < deliveredBefore) || (it.state == ReachMeOutboxEntity.GAVE_UP && it.updatedAt < gaveUpBefore)
            }.map { it.id }.toSet()
            tables.value = tables.value.copy(outbox = tables.value.outbox - gone)
            gone.size
        }
        override suspend fun taskForChat(conversationId: String): String? {
            val t = tables.value
            return t.conversations[conversationId]?.runOfTaskId
                ?: t.tasks.values.firstOrNull { it.lastConversationId == conversationId || it.runConversationId == conversationId }?.id
        }
    }

    /** Trigger events, for assertions. */
    val triggerEventRows: List<TriggerEventEntity> get() = tables.value.triggerEvents

    override val triggerEventDao: TriggerEventDao = object : TriggerEventDao {
        override suspend fun insert(event: TriggerEventEntity) = write { t ->
            check(t.tasks.containsKey(event.taskId)) { "FOREIGN KEY constraint failed" }
            check(t.triggerEvents.none { it.id == event.id }) { "UNIQUE constraint failed" }
            t.copy(triggerEvents = t.triggerEvents + event)
        }
        override suspend fun get(id: String) = tables.value.triggerEvents.firstOrNull { it.id == id }
        private fun newestFirst(rows: List<TriggerEventEntity>) = rows.sortedWith(compareByDescending<TriggerEventEntity> { it.receivedAt }.thenByDescending { it.id })
        override fun observeForTask(taskId: String, limit: Int) = select { t -> newestFirst(t.triggerEvents.filter { it.taskId == taskId }).take(limit) }
        override suspend fun lastFiredAt(taskId: String) = tables.value.triggerEvents.filter { it.taskId == taskId && it.decision == "FIRED" }.maxOfOrNull { it.receivedAt }
        private fun change(id: String, block: (TriggerEventEntity) -> TriggerEventEntity) = write { t -> t.copy(triggerEvents = t.triggerEvents.map { if (it.id == id) block(it) else it }) }
        override suspend fun setDecision(id: String, decision: String, detail: String?) = change(id) { it.copy(decision = decision, detail = detail) }
        override suspend fun setRun(id: String, conversationId: String?, outcome: String?, detail: String?) =
            change(id) { it.copy(conversationId = conversationId, outcome = outcome, detail = detail) }
        override suspend fun cancelWaiting(taskId: String, decision: String, detail: String?): Int = synchronized(this@FakeDatabase) {
            val waiting = { e: TriggerEventEntity -> e.taskId == taskId && e.decision in setOf("FIRED", "TEST") && e.conversationId == null }
            val count = tables.value.triggerEvents.count(waiting)
            tables.value = tables.value.copy(triggerEvents = tables.value.triggerEvents.map { if (waiting(it)) it.copy(decision = decision, detail = detail) else it })
            count
        }
        override suspend fun openRun(conversationId: String) = tables.value.triggerEvents.firstOrNull { it.conversationId == conversationId && it.outcome == null }
        override suspend fun prune(taskId: String, keep: Int) = write { t ->
            val kept = newestFirst(t.triggerEvents.filter { it.taskId == taskId }).take(keep).map { it.id }.toSet()
            val waiting = { e: TriggerEventEntity -> e.decision in setOf("FIRED", "TEST") && e.outcome == null }
            t.copy(triggerEvents = t.triggerEvents.filter { it.taskId != taskId || it.id in kept || waiting(it) })
        }
    }

    override val usageEventDao: UsageEventDao = object : UsageEventDao {
        override suspend fun insert(event: UsageEventEntity) = write { t ->
            t.copy(usageEvents = t.usageEvents + event.copy(seq = t.usageEvents.size + 1L))
        }
        override fun observeSince(since: Long) = select { t -> t.usageEvents.filter { it.createdAt >= since }.sortedBy { it.seq } }
        override suspend fun insertAll(events: List<UsageEventEntity>) = write { t ->
            t.copy(usageEvents = t.usageEvents + events.mapIndexed { i, e -> e.copy(seq = t.usageEvents.size + i + 1L) })
        }
        override suspend fun detach(conversationId: String) = write { t ->
            t.copy(usageEvents = t.usageEvents.map { if (it.conversationId == conversationId) it.copy(conversationId = null) else it })
        }
    }

    private var nextChangeSeq = 1L

    override val fileChangeDao: FileChangeDao = object : FileChangeDao {
        private fun Tables.byTurn() = fileChanges.groupBy { it.turnId }

        override fun observe(conversationId: String) = select { t -> t.fileChanges.filter { it.conversationId == conversationId }.sortedBy { it.seq } }
        override suspend fun get(turnId: String, path: String) = tables.value.fileChanges.firstOrNull { it.turnId == turnId && it.path == path }
        override suspend fun bySeq(seq: Long) = tables.value.fileChanges.firstOrNull { it.seq == seq }
        override suspend fun turn(conversationId: String, turnId: String) =
            tables.value.fileChanges.filter { it.conversationId == conversationId && it.turnId == turnId }.sortedBy { it.seq }
        override suspend fun insert(change: FileChangeEntity): Long = synchronized(this@FakeDatabase) {
            val t = tables.value
            check(t.conversations.containsKey(change.conversationId)) { "FOREIGN KEY constraint failed" }
            check(t.fileChanges.none { it.turnId == change.turnId && it.path == change.path }) { "UNIQUE constraint failed" }
            val seq = nextChangeSeq++
            tables.value = t.copy(fileChanges = t.fileChanges + change.copy(seq = seq))
            seq
        }
        override suspend fun update(change: FileChangeEntity) = write { t -> t.copy(fileChanges = t.fileChanges.map { if (it.seq == change.seq) change else it }) }
        override suspend fun delete(seq: Long) = write { t -> t.copy(fileChanges = t.fileChanges.filterNot { it.seq == seq }) }
        override suspend fun markUndone(seq: Long, at: Long) = write { t -> t.copy(fileChanges = t.fileChanges.map { if (it.seq == seq) it.copy(undoneAt = at) else it }) }
        override suspend fun turnsNewestFirst(conversationId: String) =
            tables.value.fileChanges.filter { it.conversationId == conversationId }.groupBy { it.turnId }
                .entries.sortedByDescending { e -> e.value.maxOf { it.seq } }.map { it.key }
        override suspend fun turnSizesOldestFirst() = tables.value.byTurn().entries
            .sortedBy { e -> e.value.maxOf { it.seq } }
            // SQLite's LENGTH counts characters (code points), not UTF-16 units.
            .map { e -> TurnSize(e.key, e.value.sumOf { it.diff?.let { d -> d.codePointCount(0, d.length) }?.toLong() ?: 0L }) }
        override suspend fun deleteTurns(turnIds: List<String>) = write { t -> t.copy(fileChanges = t.fileChanges.filterNot { it.turnId in turnIds }) }
    }

    override val taskRunDao: TaskRunDao = object : TaskRunDao {
        override suspend fun insert(run: TaskRunEntity) = synchronized(this@FakeDatabase) {
            val t = tables.value
            check(t.conversations.containsKey(run.conversationId)) { "FOREIGN KEY constraint failed" }
            check(t.taskRuns.none { it.id == run.id }) { "UNIQUE constraint failed" }
            tables.value = t.copy(taskRuns = t.taskRuns + run)
        }
        override suspend fun finish(id: String, endedAt: Long, outcome: String, detail: String?) = write { t ->
            t.copy(taskRuns = t.taskRuns.map { if (it.id == id) it.copy(endedAt = endedAt, outcome = outcome, detail = detail) else it })
        }
        override fun observe(conversationId: String) = select { t -> t.taskRuns.filter { it.conversationId == conversationId }.sortedBy { it.startedAt } }
        override suspend fun all(conversationId: String) = tables.value.taskRuns.filter { it.conversationId == conversationId }.sortedBy { it.startedAt }
        override suspend fun open() = tables.value.taskRuns.filter { it.endedAt == null }
        override suspend fun finishTurn(id: String, endedAt: Long, outcome: String, detail: String?, cost: Double?, currency: String?) = write { t ->
            t.copy(taskRuns = t.taskRuns.map { if (it.id == id) it.copy(endedAt = endedAt, outcome = outcome, detail = detail, cost = cost, currency = currency) else it })
        }
        override fun observeAgentSpend(from: Long) = select { t ->
            t.taskRuns.filter { it.cost != null && it.startedAt >= from && it.conversationId in t.externalChats }
                .groupBy { t.externalChats.getValue(it.conversationId).agentId to it.currency }
                .map { (k, runs) -> dev.locus.core.database.AgentSpendRow(k.first, k.second, runs.sumOf { it.cost ?: 0.0 }, runs.size) }
                .sortedByDescending { it.cost }
        }
    }

    override val receiptDao: ReceiptDao = object : ReceiptDao {
        override fun observeHelperUsage(parentId: String) = select { t ->
            val helpers = t.conversations.values.filter { it.parentConversationId == parentId }.associateBy { it.id }
            t.messages.filter { it.conversationId in helpers && it.role == "ASSISTANT" }.sortedBy { it.seq }.map { m ->
                val c = helpers.getValue(m.conversationId)
                HelperUsageRow(m.conversationId, c.parentCallId, c.agentType, m.createdAt, m.usageJson, m.providerId, m.model, m.totalMs)
            }
        }
        override fun observeReplyUsage(conversationId: String) = select { t ->
            t.messages.filter { it.conversationId == conversationId && it.role == "ASSISTANT" && it.copiedFrom == null }.sortedBy { it.seq }
                .map { m -> dev.locus.core.database.ReplyUsageRow(m.id, m.createdAt, m.usageJson, m.providerId, m.model, m.fallbackFrom, m.totalMs) }
        }
        override fun observeSideUsage(conversationId: String) = select { t -> t.usageEvents.filter { it.conversationId == conversationId }.sortedBy { it.seq } }
        override fun observeAudit(conversationId: String) = select { t ->
            val helpers = t.conversations.values.filter { it.parentConversationId == conversationId }.map { it.id }.toSet()
            t.audit.filter { it.conversationId == conversationId || it.conversationId in helpers }.sortedBy { it.startedAt }
        }
    }

    private companion object {
        val ORDER = compareByDescending<ConversationEntity> { it.pinned }.thenByDescending { it.updatedAt }

        /** The most one row may take in Android's CursorWindow (`config_cursorWindowSize`, 2 MB). */
        const val CURSOR_WINDOW_BYTES = 2 * 1024 * 1024

        private fun hasUserItem(transcript: String): Boolean = runCatching {
            val items = kotlinx.serialization.json.Json.parseToJsonElement(transcript).jsonObject["items"]?.jsonArray.orEmpty()
            items.any { (it as? kotlinx.serialization.json.JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull in setOf("user", "handoff") }
        }.getOrDefault(true)
    }
}

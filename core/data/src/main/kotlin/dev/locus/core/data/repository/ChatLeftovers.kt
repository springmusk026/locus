package dev.locus.core.data.repository

import dev.locus.core.agent.Taint
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.home.MemoryReads
import dev.locus.core.agent.home.NotedSave
import dev.locus.core.agent.home.UndoOutcome
import dev.locus.core.agent.home.draftSkillName
import dev.locus.core.agent.str
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.data.tasks.FollowUpPlans
import dev.locus.core.data.tasks.TaskDraftMark
import dev.locus.core.data.tasks.TaskDraftMarks
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.database.ConversationDao
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.RanAnyway
import dev.locus.core.model.SubagentTools
import dev.locus.core.model.TaskDrafts
import dev.locus.core.model.ToolPairs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import javax.inject.Inject

/** One thing a chat made outside itself that is still there. */
data class Leftover(
    val kind: Kind,
    /** What [ChatLeftovers.remove] finds it by: a topic, a task's id, a name, a service's id, or the line itself. */
    val id: String,
    val name: String,
    /** What it says or does, as it was written: a note's summary, a task's prompt, a service's command. */
    val detail: String = "",
    /** A draft the user hasn't approved: nothing uses it yet. */
    val waiting: Boolean = false,
    /** The chat had read outside content when it made this, so someone else may have written it. */
    val readOutside: Boolean = false,
    /** For a [Kind.NOTE] in a project's own memory: the project. */
    val projectId: String? = null,
) {
    enum class Kind { NOTE, ABOUT_YOU, LESSON, TASK, FOLLOW_UP, SKILL, CONNECTOR, HELPER, SERVICE }

    val key: String get() = "$kind/${projectId.orEmpty()}/$id"
}

/**
 * What a chat and its helpers left behind (docs/design/leftovers.md): memory notes, lines about the user, tasks, a follow-up, skills,
 * connectors, helper types and services. Nothing is recorded for it. Notes and lines name their chat; the rest comes from
 * the chat's own calls, compared with what is there now, so a thing someone else made or changed since isn't claimed.
 * [remove] goes through the same deletes as Library, Tasks and Linux.
 */
class ChatLeftovers @Inject constructor(
    private val library: LibraryRepository,
    private val learning: LearningRepository,
    private val tasks: TaskRepository,
    private val marks: TaskDraftMarks,
    private val linux: LinuxEnvironment,
    private val conversations: ConversationRepository,
    private val projects: ProjectRepository,
    private val chats: ConversationDao,
    private val followUps: FollowUpPlans,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) {
    suspend fun of(conversationId: String): List<Leftover> = withContext(io) {
        val made = made(conversationId)
        val now = library.library.first()
        notes(made, now) + aboutYou(made) + tasks(made) + followUps.leftBy(made.chats) + drafts(made, now) + services(made)
    }

    /** Removes [item] of [conversationId]'s; false when it was already gone. A note goes back to what it said before the chat, where that's kept. */
    suspend fun remove(conversationId: String, item: Leftover): Boolean = withContext(io) {
        when (item.kind) {
            Leftover.Kind.NOTE -> removeNote(made(conversationId), item)
            Leftover.Kind.ABOUT_YOU -> learning.forget(item.id)
            Leftover.Kind.LESSON -> learning.dismissLesson(item.id)
            Leftover.Kind.SERVICE -> linux.stopService(item.id)
            Leftover.Kind.TASK -> true.also { tasks.delete(item.id) }
            Leftover.Kind.FOLLOW_UP -> followUps.cancel(item.id) != null
            else -> true.also { if (item.waiting) library.reject(item) else library.removeApproved(item) }
        }
    }

    /** The chat and its helpers' chats, where they work, and the calls of theirs that made something, oldest first. */
    private class Made(val chats: Set<String>, val scope: ChatScopeSpec?, val calls: List<Call>) {
        fun of(tool: String) = calls.filter { it.tool == tool }
    }

    private class Call(val chatId: String, val id: String, val tool: String, val argumentsJson: String, val result: String, val readOutside: Boolean) {
        val args: JsonObject = runCatching { Json.parseToJsonElement(argumentsJson) as JsonObject }.getOrDefault(JsonObject(emptyMap()))

        fun noted(): NotedSave? = MemoryReads.saved(tool, id, argumentsJson, result, isError = false)
    }

    private suspend fun made(conversationId: String): Made {
        val all = chats.tree(conversationId)
        return Made(all.toSet(), projects.scopeOf(conversations.get(conversationId)), all.flatMap { callsOf(it) })
    }

    private suspend fun callsOf(chatId: String): List<Call> {
        val messages = conversations.allMessages(chatId)
        val results = ToolPairs.results(messages)
        // A blocked call the user ran anyway: its own result says it was blocked, a later note what it did.
        val ranAnyway = messages.mapNotNull(RanAnyway::of).filterNot { it.isError }.associateBy { it.callId }
        return messages.flatMapIndexed { i, m ->
            m.toolCalls.mapNotNull { c ->
                val (tool, arguments) = DiscoveryTools.unwrap(c.name, c.argumentsJson)
                val answer = results[ToolPairs.key(m.id, c.id)]?.takeIf { tool in MAKERS } ?: return@mapNotNull null
                val result = (if (answer.isError) ranAnyway[c.id]?.content else answer.content) ?: return@mapNotNull null
                Call(chatId, c.id, tool, arguments, result, Taint.sourcesIn(messages.take(i)).isNotEmpty())
            }
        }
    }

    private fun notes(made: Made, now: Library): List<Leftover> {
        fun of(topics: List<AgentHome.MemoryTopic>, projectId: String?) = topics.filter { it.provenance?.chatId in made.chats }.map {
            Leftover(
                Leftover.Kind.NOTE, it.name, it.name.replace('-', ' '), it.summary,
                readOutside = it.provenance?.tainted == true, projectId = projectId,
            )
        }
        return of(now.memory, null) + now.projectMemory.flatMap { of(it.topics, it.projectId) }
    }

    /** Lines of the profile, which a run that read outside content can't write, and lessons waiting for the user, which only such a run leaves. */
    private suspend fun aboutYou(made: Made): List<Leftover> {
        val you = learning.aboutYou.first()
        return you.lines.filter { it.line.origin?.chatId in made.chats }.map { Leftover(Leftover.Kind.ABOUT_YOU, it.line.text, it.line.text) } +
            you.lessons.map { it.proposal }.filter { it.chatId in made.chats }
                .map { Leftover(Leftover.Kind.LESSON, it.id, it.topic.replace('-', ' '), it.summary, waiting = true, readOutside = it.taintedBy.isNotEmpty()) }
    }

    /** Tasks the user saved from a draft of this chat's. */
    private suspend fun tasks(made: Made): List<Leftover> {
        val drafts = made.of(TaskDrafts.TOOL).ifEmpty { return emptyList() }
        val marks = marks.marks.value
        return drafts.mapNotNull { call ->
            val saved = marks["${call.chatId}/${call.id}"] as? TaskDraftMark.Saved
            val task = saved?.let { tasks.get(it.taskId) } ?: return@mapNotNull null
            Leftover(Leftover.Kind.TASK, task.id, task.title, task.prompt, readOutside = call.readOutside)
        }.distinctBy { it.id }
    }

    /** Skills, connectors and helper types, waiting or approved, that are still what this chat's last call for them wrote. */
    private fun drafts(made: Made, now: Library): List<Leftover> {
        val skills = made.of(SKILL).associateBy { draftSkillName(it.args.str("name").orEmpty()) }.mapNotNull { (name, call) ->
            now.skills.firstOrNull { it.name == name && it.body.trim() == call.args.str("instructions").orEmpty().trim() }
                ?.let { Leftover(Leftover.Kind.SKILL, name, name, it.description, it.draft, call.readOutside) }
        }
        val helpers = made.of(SubagentTools.CREATE).associateBy { it.args.str("name").orEmpty().trim() }.mapNotNull { (name, call) ->
            now.agents.firstOrNull { it.name == name && it.body.trim() == call.args.str("instructions").orEmpty().trim() }
                ?.let { Leftover(Leftover.Kind.HELPER, name, name, it.description, it.draft, call.readOutside) }
        }
        return skills + connectors(made, now) + helpers
    }

    private fun connectors(made: Made, now: Library): List<Leftover> {
        val drafted = made.of(CONNECTOR).mapNotNull { call ->
            runCatching { AgentHome.json.decodeFromString(Connector.serializer(), call.args.str("connector_json").orEmpty()) }.getOrNull()?.let { it to call }
        }.associateBy { (connector, _) -> connector.id }
        return drafted.values.mapNotNull { (connector, call) ->
            now.connectors.firstOrNull { it.connector.reach() == connector.reach() }
                ?.let { Leftover(Leftover.Kind.CONNECTOR, connector.id, it.connector.shownName, connector.local?.command ?: connector.baseUrl, it.draft, call.readOutside) }
        }
    }

    /** Services in Linux on the phone that run this chat's command, or start again with Locus. */
    private fun services(made: Made): List<Leftover> {
        val started = made.of(SERVICE).associateBy { it.args.str("name").orEmpty() }
        if (started.isEmpty()) return emptyList()
        return linux.serviceStatusesIn(made.scope?.folder).filter { it.running || it.autostart }.mapNotNull { service ->
            started[service.name]?.takeIf { it.args.str("command") == service.command }
                ?.let { Leftover(Leftover.Kind.SERVICE, service.id, service.name, service.command, readOutside = it.readOutside) }
        }
    }

    /** Back through the chat's own saves, newest first, to the note as it was before them; what is still the chat's is deleted. */
    private suspend fun removeNote(made: Made, item: Leftover): Boolean {
        val saves = made.calls.mapNotNull { call -> call.noted()?.takeIf { !it.profile && it.topic == item.id }?.let { call.chatId to it } }
        // Only in the memory the note is in: a project's can have one of the same name.
        val memory = item.projectId?.let { ChatScopeSpec(it, folder = "", MemoryScope.PROJECT_ONLY) }
        val undone = saves.asReversed().count { (chatId, save) -> library.undoNoted(chatId, save, memory) == UndoOutcome.UNDONE }
        val left = notes(made, library.library.first()).any { it.key == item.key }
        return (left && library.forgetMemory(item.id, item.projectId)) || undone > 0
    }

    private companion object {
        const val SKILL = "skill_create"
        const val CONNECTOR = "connector_create"
        const val SERVICE = "linux_service_start"
        val MAKERS = setOf(MemoryReads.SAVE, TaskDrafts.TOOL, SKILL, CONNECTOR, SubagentTools.CREATE, SERVICE)
    }
}

/** The follow-ups of [chats] that haven't run yet. */
private fun FollowUpPlans.leftBy(chats: Set<String>): List<Leftover> = now.list.filter { it.waiting && it.conversationId in chats }
    .map { Leftover(Leftover.Kind.FOLLOW_UP, it.id, it.reason, it.check, readOutside = it.outsideSources.isNotEmpty()) }

/** What a connector is, apart from its name and key, which the user may set. */
private fun Connector.reach() = listOf(id, kind, baseUrl, local?.copy(env = emptyList()), operations, script)

private suspend fun LibraryRepository.reject(draft: Leftover) {
    when (draft.kind) {
        Leftover.Kind.SKILL -> rejectSkill(draft.id)
        Leftover.Kind.CONNECTOR -> rejectConnector(draft.id)
        else -> rejectAgent(draft.id)
    }
}

private suspend fun LibraryRepository.removeApproved(item: Leftover) {
    when (item.kind) {
        Leftover.Kind.SKILL -> removeSkill(item.id)
        Leftover.Kind.CONNECTOR -> removeConnector(item.id)
        else -> removeAgent(item.id)
    }
}

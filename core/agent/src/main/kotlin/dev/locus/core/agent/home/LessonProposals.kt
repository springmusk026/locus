package dev.locus.core.agent.home

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * A lesson the after-task reflection wanted to save after a run that read outside content
 * (docs/design/learning.md, phase 0). Nobody can approve a save there, so instead of dropping it the
 * reflection queues it here, and Library → Memory lists it for the user to keep or dismiss. Kept, it
 * is saved flagged as outside content ([taintedBy]), like any save a tainted run makes.
 */
@Serializable
data class LessonProposal(
    val id: String,
    /** The memory it goes to: null for general memory, else the project's id. */
    val projectId: String? = null,
    val topic: String,
    val summary: String,
    val content: String,
    /** It would replace a note of the same name (that note as it is when kept). */
    val replaces: Boolean = false,
    /** The chat whose task it came from. */
    val chatId: String? = null,
    /** The outside content that run had read (tool names, or "a helper's report"). */
    val taintedBy: List<String> = emptyList(),
    val createdAt: Long = 0,
)

private val proposalsJson = Json { ignoreUnknownKeys = true; prettyPrint = true }

/** The queue of [LessonProposal]s, in `memory/.proposals.json` beside general memory's notes. */
class LessonProposals internal constructor(private val file: File) {
    @Synchronized
    fun all(): List<LessonProposal> = runCatching {
        if (!file.isFile) emptyList() else proposalsJson.decodeFromString<List<LessonProposal>>(file.readText())
    }.getOrDefault(emptyList())

    /** Queues [proposal]; one for the same memory and topic replaces the older one. At most [MAX] wait, oldest dropped first. */
    @Synchronized
    fun add(proposal: LessonProposal) {
        val slug = AgentHome.memorySlug(proposal.topic)
        val rest = all().filter { it.projectId != proposal.projectId || AgentHome.memorySlug(it.topic) != slug }
        store((rest + proposal).takeLast(MAX))
    }

    /** Takes [id] off the queue and returns it; null when it was already gone. */
    @Synchronized
    fun take(id: String): LessonProposal? {
        val list = all()
        val found = list.firstOrNull { it.id == id } ?: return null
        store(list - found)
        return found
    }

    /** Forgets every proposal of [projectId]'s memory (the project was deleted). */
    @Synchronized
    fun dropProject(projectId: String) {
        val list = all()
        if (list.any { it.projectId == projectId }) store(list.filter { it.projectId != projectId })
    }

    private fun store(list: List<LessonProposal>) {
        if (list.isEmpty()) file.delete() else file.writeText(proposalsJson.encodeToString(list))
    }

    companion object {
        const val MAX = 30
    }
}

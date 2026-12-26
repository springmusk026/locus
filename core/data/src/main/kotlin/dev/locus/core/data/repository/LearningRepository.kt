package dev.locus.core.data.repository

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.LearnedProfile
import dev.locus.core.agent.home.LessonProposal
import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.agent.home.ProfileLine
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.datastore.SecretStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** One line of "About you" as Library shows it, with the chat it was noted in when that chat still exists. */
data class ProfileEntry(val line: ProfileLine, val chat: MemoryChat? = null)

/** A lesson waiting for review, with its chat (when it still exists) and its project's name (project memory). */
data class LessonEntry(val proposal: LessonProposal, val chat: MemoryChat? = null, val projectName: String? = null)

/** Library → Memory's "About you" section (docs/design/learning.md). */
data class AboutYou(
    val lines: List<ProfileEntry> = emptyList(),
    /** Characters used of [LearnedProfile.MAX_CHARS]. */
    val size: Int = 0,
    /** Learning paused: the agent saves nothing new and no reflection runs. */
    val paused: Boolean = false,
    /** Lessons from tasks that read outside content, waiting to be kept or dismissed. */
    val lessons: List<LessonEntry> = emptyList(),
) {
    val full: Boolean get() = size >= LearnedProfile.MAX_CHARS - LearnedProfile.MAX_LINE
}

/** Why a line the user typed wasn't saved. */
enum class LineRefusal { EMPTY, TOO_LONG, SECRET, FULL, GONE }

/**
 * "About you" in Library → Memory (docs/design/learning.md): the profile Locus keeps of the user (view, edit, forget,
 * keep a line changed outside Locus, forget everything), pausing learning, and lessons a tainted reflection queued.
 * Lines the user types are checked like the agent's: one fact, no secrets, within the cap.
 */
@Singleton
class LearningRepository @Inject constructor(
    private val home: AgentHome,
    private val settings: SettingsRepository,
    private val library: LibraryRepository,
    private val secrets: SecretStore,
    private val chats: dev.locus.core.database.ConversationDao,
    private val projects: dev.locus.core.database.ProjectDao,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) {
    /** The section as it is now; updates with Library (every change here refreshes it) and the pause setting. */
    val aboutYou: Flow<AboutYou> = combine(library.library, settings.settings.map { it.learningPaused }.distinctUntilChanged()) { _, paused -> paused }
        .map { paused -> load(paused) }
        .flowOn(io)

    private suspend fun load(paused: Boolean): AboutYou {
        val lines = home.profile.lines()
        val lessons = home.lessonProposals.all().asReversed()
        val titles = (lines.mapNotNull { it.origin?.chatId } + lessons.mapNotNull { it.chatId }).distinct().mapNotNull { id -> chat(id)?.let { id to it } }.toMap()
        val names = projects.all().associate { it.id to it.name.ifBlank { null } }
        return AboutYou(
            lines = lines.map { ProfileEntry(it, it.origin?.chatId?.let(titles::get)) },
            size = LearnedProfile.size(lines.map { it.text }),
            paused = paused,
            lessons = lessons.map { LessonEntry(it, it.chatId?.let(titles::get), it.projectId?.let(names::get)) },
        )
    }

    /** The chat to link to: a hidden helper chat links to the chat that started it. */
    private suspend fun chat(id: String): MemoryChat? {
        val own = chats.get(id)
        val chat = if (own?.hidden == true) own.parentConversationId?.let { chats.get(it) } else own
        return chat?.let { MemoryChat(it.id, it.title.ifBlank { "Untitled chat" }) }
    }

    /** Adds a line the user typed; null when saved, else why not. */
    suspend fun add(text: String): LineRefusal? = change(text, replacing = null) { home.profile.add(it); true }

    /**
     * The user's edit of [old] into [text]: the line becomes theirs. Keeping a line changed outside Locus is an edit to
     * the same text. Null when saved, else why not.
     */
    suspend fun edit(old: String, text: String): LineRefusal? = change(text, replacing = old) { home.profile.edit(old, it) }

    suspend fun forget(text: String): Boolean = write { home.profile.forget(text) }

    /** Forgets every line; the old profile stays in agent-home's history. */
    suspend fun forgetAll() = write { home.profile.clear() }

    suspend fun setPaused(paused: Boolean) = settings.setLearningPaused(paused)

    /**
     * Keeps a queued lesson: saved to its memory as the reflection's, flagged with what its run had read, so later
     * chats treat it as outside content (docs/design/taint.md). False when it was already gone.
     */
    suspend fun keepLesson(id: String): Boolean = write {
        val p = home.lessonProposals.all().firstOrNull { it.id == id } ?: return@write false
        val store = p.projectId?.let { runCatching { home.projectMemory(it) }.getOrNull() } ?: home.globalMemory
        store.saveMemory(p.topic, p.summary, p.content, by = MemoryAuthor.REFLECTION, chatId = p.chatId, taintedBy = p.taintedBy)
        // Off the queue only once it's saved, so one that couldn't be can be kept again.
        home.lessonProposals.take(id)
        true
    }

    suspend fun dismissLesson(id: String): Boolean = write { home.lessonProposals.take(id) != null }

    private suspend fun change(text: String, replacing: String?, apply: (String) -> Boolean): LineRefusal? {
        // One line: what the field held, its line breaks as spaces.
        val line = LearnedProfile.linesOf(text.replace('\n', ' ')).firstOrNull() ?: return LineRefusal.EMPTY
        val vault = runCatching { secrets.valuesForScrubbing() }.getOrDefault(emptyList())
        return withContext(io) {
            val others = home.profile.lines().map { it.text }.filter { it != replacing && it != line }
            when (LearnedProfile.problem(others + line, vault)) {
                null -> if (apply(line)) null else LineRefusal.GONE
                is LearnedProfile.Problem.TooLong -> LineRefusal.TOO_LONG
                is LearnedProfile.Problem.Secret -> LineRefusal.SECRET
                is LearnedProfile.Problem.Full -> LineRefusal.FULL
                LearnedProfile.Problem.Empty -> LineRefusal.EMPTY
            }
        }.also { library.refresh() }
    }

    /** Library reads the files again after [block], also when it failed part way. */
    private suspend fun <T> write(block: () -> T): T = try {
        withContext(io) { block() }
    } finally {
        library.refresh()
    }
}

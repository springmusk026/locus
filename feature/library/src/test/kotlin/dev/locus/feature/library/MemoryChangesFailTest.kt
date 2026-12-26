package dev.locus.feature.library

import dev.locus.core.agent.home.LessonProposal
import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.agent.home.MemoryTidy
import dev.locus.core.data.repository.LearningRepository
import dev.locus.core.data.repository.MemorySuggestRepository
import dev.locus.core.data.repository.MemoryTidyRepository
import dev.locus.core.data.repository.TidyFailure
import dev.locus.core.database.ProjectDao
import dev.locus.core.database.ProjectEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ChatImportSource
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Library → Memory when its files can't be written or read, and when a sheet is closed while it saves. */
class MemoryChangesFailTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun TestScope.graph() = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))

    private fun hosted(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    /** A file where [dir] was: nothing can be written in it. The returned call puts an empty folder back. */
    private fun block(dir: File): () -> Unit {
        assertTrue(dir.deleteRecursively() && dir.createNewFile())
        return { assertTrue(dir.delete() && dir.mkdirs()) }
    }

    private fun TestGraph.history() = File(home.dir, "history")
    private fun TestGraph.memory() = File(home.dir, "memory")

    /** Tidy up at its review, both notes proposed for deletion and ticked. */
    private suspend fun TestGraph.ticked(): MemoryTidyViewModel {
        home.saveMemory("coffee", "Flat white", "Flat white with oat milk.", by = MemoryAuthor.AGENT)
        home.saveMemory("trip", "Trip in May 2025", "Flights for 3 May 2025.", by = MemoryAuthor.USER)
        val ids = MemoryTidy.snapshot(listOf(MemoryTidy.Group(null, null, home.memoryTopics()))).entries.map { it.id }
        script(ScriptedProvider.text(ids.joinToString(",", """{"changes":[""", "]}") { """{"action":"delete","id":"$it","reason":"old"}""" }))
        val vm = host.add(MemoryTidyViewModel(memoryTidy))
        vm.start()
        (vm.state.first { it is TidyUiState.Review } as TidyUiState.Review).proposals.forEach { vm.toggle(it.id) }
        return vm
    }

    private suspend fun TestGraph.suggested(): MemorySuggestViewModel {
        importChat(ChatImportSource.CHATGPT, "a", "Moving to Lisbon", listOf("I'm moving to Lisbon in March.", "Congratulations!"), updatedAt = System.currentTimeMillis())
        script(ScriptedProvider.text("""{"notes":[{"chat":"c1","topic":"home","summary":"Moving to Lisbon","content":"The user is moving to Lisbon in March."}]}"""))
        val vm = host.add(MemorySuggestViewModel(memorySuggest))
        vm.open()
        vm.state.first { it is SuggestUiState.Choosing && it.plan != null }
        vm.start()
        (vm.state.first { it is SuggestUiState.Review } as SuggestUiState.Review).review.proposals.forEach { vm.toggle(it.id) }
        return vm
    }

    @Test
    fun `Tidy up that can't write keeps the ticks for another try`() = hosted {
        val g = graph()
        val vm = g.ticked()
        val ticked = (vm.state.value as TidyUiState.Review).accepted
        val restore = block(g.history())
        vm.apply()
        val failed = vm.state.first { it is TidyUiState.Review && it.saveFailed } as TidyUiState.Review
        assertEquals(ticked, failed.accepted)
        assertFalse(failed.applying)
        assertNull(vm.applied.value)
        restore()
        vm.apply()
        assertEquals(MemoryTidy.Applied(2, emptyList()), vm.applied.first { it != null })
        assertEquals(TidyUiState.Closed, vm.state.value)
    }

    @Test
    fun `Tidy up that fails at the second change counts both once it's done`() = hosted {
        val g = graph()
        val vm = g.ticked()
        val second = (vm.state.value as TidyUiState.Review).proposals[1]
        // Unreadable: a folder where the second note was.
        val note = File(g.memory(), "${second.sources.single().topic.name}.md")
        val text = note.readText()
        assertTrue(note.delete() && File(note, "in-the-way").mkdirs())
        vm.apply()
        val failed = vm.state.first { it is TidyUiState.Review && it.saveFailed } as TidyUiState.Review
        assertEquals(listOf(second), failed.proposals)
        assertEquals(setOf(second.id), failed.accepted)
        assertTrue(note.deleteRecursively())
        note.writeText(text)
        vm.apply()
        assertEquals(MemoryTidy.Applied(2, emptyList()), vm.applied.first { it != null })
        assertTrue(g.home.memoryTopics().isEmpty())
    }

    @Test
    fun `Suggest that fails after the note's file was written saves it whole on the next try`() = hosted {
        val g = graph()
        val vm = g.suggested()
        val index = File(g.memory(), "MEMORY.md").also { it.delete() }
        assertTrue(File(index, "in-the-way").mkdirs())
        vm.apply()
        vm.state.first { it is SuggestUiState.Review && it.review.saveFailed }
        assertTrue(index.deleteRecursively())
        vm.apply()
        assertEquals(MemoryTidy.Applied(1, emptyList()), vm.applied.first { it != null })
        val saved = g.home.memoryTopics().single()
        assertEquals("Moving to Lisbon", saved.summary)
        assertTrue(saved.provenance!!.tainted)
    }

    @Test
    fun `closing Tidy up while it applies still says what was applied`() = hosted {
        val g = graph()
        val vm = g.ticked()
        vm.apply()
        vm.cancel()
        assertEquals(TidyUiState.Closed, vm.state.value)
        advanceUntilIdle()
        assertEquals(MemoryTidy.Applied(2, emptyList()), vm.applied.value)
        assertEquals(TidyUiState.Closed, vm.state.value)
        assertTrue(g.home.memoryTopics().isEmpty())
    }

    @Test
    fun `closing Tidy up while it applies and fails shows the failure`() = hosted {
        val g = graph()
        val vm = g.ticked()
        block(g.history())
        vm.apply()
        vm.cancel()
        advanceUntilIdle()
        assertTrue((vm.state.value as TidyUiState.Review).saveFailed)
    }

    @Test
    fun `a Tidy up begun while the last one applies isn't closed by it`() = hosted {
        val g = graph()
        val vm = g.ticked()
        vm.apply()
        vm.cancel()
        g.script(ScriptedProvider.text("""{"changes":[]}"""))
        vm.start()
        assertNotNull(vm.applied.first { it != null })
        assertTrue(vm.state.value != TidyUiState.Closed)
    }

    @Test
    fun `Suggest that can't write keeps the ticks, and closing it while it saves still says so`() = hosted {
        val g = graph()
        val vm = g.suggested()
        val restore = block(g.memory())
        vm.apply()
        val failed = vm.state.first { it is SuggestUiState.Review && it.review.saveFailed } as SuggestUiState.Review
        assertEquals(1, failed.review.accepted.size)
        restore()
        vm.apply()
        vm.cancel()
        advanceUntilIdle()
        assertEquals(MemoryTidy.Applied(1, emptyList()), vm.applied.value)
        assertEquals(SuggestUiState.Closed, vm.state.value)
        assertEquals(listOf("home"), g.home.memoryTopics().map { it.name })
    }

    @Test
    fun `notes and chats that can't be read are an error, not a crash`() = hosted {
        val g = graph()
        val broken = object : ProjectDao by g.database.projectDao {
            override suspend fun all(): List<ProjectEntity> = throw IOException("database disk image is malformed")
        }
        val tidy = host.add(MemoryTidyViewModel(MemoryTidyRepository(g.home, g.helper, g.settingsRepository, g.access, broken, g.library, g.io)))
        tidy.start()
        assertEquals(TidyUiState.Failed(TidyFailure.ERROR), tidy.state.first { it is TidyUiState.Failed })

        g.importChat(ChatImportSource.CHATGPT, "a", "Moving to Lisbon", listOf("I'm moving.", "Congratulations!"), updatedAt = System.currentTimeMillis())
        val suggest = host.add(MemorySuggestViewModel(MemorySuggestRepository(g.home, g.helper, g.settingsRepository, g.conversations, g.memoryTidy, g.io)))
        suggest.open()
        suggest.state.first { it is SuggestUiState.Choosing && it.plan != null }
        File(g.memory(), "MEMORY.md").delete()
        File(g.memory(), "MEMORY.md/in-the-way").mkdirs()
        suggest.start()
        assertEquals(SuggestUiState.Failed(TidyFailure.ERROR), suggest.state.first { it is SuggestUiState.Failed })
    }

    @Test
    fun `About you says when a change wasn't saved, and can try again`() = hosted {
        val g = graph()
        val vm = host.add(AboutYouViewModel(LearningRepository(g.home, g.settingsRepository, g.library, g.secrets, g.database.conversationDao, g.database.projectDao, g.io)))
        g.home.lessonProposals.add(LessonProposal("a", null, "topic-a", "s", "c", false, null, listOf("fetch_url"), 1L))
        // The queue lies beside the notes: only their index can't be written.
        val index = File(g.memory(), "MEMORY.md").also { it.delete() }
        File(index, "in-the-way").mkdirs()
        vm.keepLesson("a")
        val error = vm.error.first { it != null }!!
        assertEquals(listOf("a"), g.home.lessonProposals.all().map { it.id }, "a lesson that wasn't saved still waits")
        assertTrue(index.deleteRecursively())
        error.retry!!()
        advanceUntilIdle()
        assertNull(vm.error.value)
        assertEquals(listOf("topic-a"), g.home.memoryTopics().map { it.name })
        assertTrue(g.home.lessonProposals.all().isEmpty())
    }

    @Test
    fun `a line that can't be saved keeps its sheet open`() = hosted {
        val g = graph()
        val vm = host.add(AboutYouViewModel(LearningRepository(g.home, g.settingsRepository, g.library, g.secrets, g.database.conversationDao, g.database.projectDao, g.io)))
        val moved = File(g.home.dir.parentFile, "elsewhere")
        assertTrue(g.home.dir.renameTo(moved) && g.home.dir.createNewFile())
        vm.add()
        vm.save("Prefers metric units")
        assertTrue(vm.editing.first { it?.failed == true }!!.refusal == null)
        assertTrue(g.home.dir.delete() && moved.renameTo(g.home.dir))
        vm.save("Prefers metric units")
        assertNull(vm.editing.first { it == null })
        assertEquals(listOf("Prefers metric units"), g.home.profile.lines().map { it.text })
    }
}

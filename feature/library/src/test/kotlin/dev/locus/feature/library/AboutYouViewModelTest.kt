package dev.locus.feature.library

import dev.locus.core.agent.home.LearnedProfile
import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.data.repository.LearningRepository
import dev.locus.core.data.repository.LineRefusal
import dev.locus.core.testing.MainDispatcherRule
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
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Library → Memory's About you: what each action does to the profile, the setting and the queued lessons. */
class AboutYouViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private fun TestScope.graph() = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))

    private fun TestScope.vm(g: TestGraph) =
        host.add(AboutYouViewModel(LearningRepository(g.home, g.settingsRepository, g.library, g.secrets, g.database.conversationDao, g.database.projectDao, g.io)))

    @Test
    fun `a refused line keeps the sheet open saying why, a good one closes it`() = runTest {
        try {
            val g = graph()
            val vm = vm(g)
            vm.add()
            vm.save("My PIN is 4821, OTP 482193")
            advanceUntilIdle()
            assertEquals(LineRefusal.SECRET, vm.editing.value?.refusal)
            assertTrue(g.home.profile.lines().isEmpty())

            vm.save("Prefers metric units")
            advanceUntilIdle()
            assertNull(vm.editing.value)
            assertEquals(listOf("Prefers metric units"), vm.state.first { it?.lines?.size == 1 }!!.lines.map { it.line.text })

            vm.edit("Prefers metric units")
            vm.save("Prefers metric units, but feet for altitude")
            advanceUntilIdle()
            assertNull(vm.editing.value)
            assertEquals(listOf("Prefers metric units, but feet for altitude"), g.home.profile.lines().map { it.text })
        } finally {
            host.clear()
        }
    }

    @Test
    fun `keep, forget, forget everything and the Learn switch`() = runTest {
        try {
            val g = graph()
            g.home.profile.save(listOf("Vegetarian", "Lives in Lisbon"), MemoryAuthor.AGENT, null)
            File(g.home.dir, LearnedProfile.FILE).appendText("- Allergic to peanuts\n")
            val vm = vm(g)
            assertEquals(listOf("Allergic to peanuts"), g.home.profile.uncheckedLines())

            vm.keep("Allergic to peanuts")
            advanceUntilIdle()
            assertTrue(g.home.profile.uncheckedLines().isEmpty())
            assertEquals(MemoryAuthor.USER, g.home.profile.lines().single { it.text == "Allergic to peanuts" }.origin?.by)

            vm.forget("Lives in Lisbon")
            advanceUntilIdle()
            assertEquals(listOf("Vegetarian", "Allergic to peanuts"), g.home.profile.lines().map { it.text })

            vm.setLearning(false)
            assertTrue(vm.state.first { it?.paused == true }!!.paused)
            vm.setLearning(true)
            vm.state.first { it?.paused == false }

            vm.forgetAll()
            advanceUntilIdle()
            assertTrue(g.home.profile.lines().isEmpty())
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a kept lesson goes to memory flagged, a dismissed one is gone`() = runTest {
        try {
            val g = graph()
            listOf("a", "b").forEach { id ->
                g.home.lessonProposals.add(
                    dev.locus.core.agent.home.LessonProposal(id, null, "topic-$id", "s", "c", false, null, listOf("fetch_url"), 1L),
                )
            }
            val vm = vm(g)
            vm.keepLesson("a")
            vm.dismissLesson("b")
            advanceUntilIdle()
            assertTrue(g.home.lessonProposals.all().isEmpty())
            assertEquals(listOf("topic-a"), g.home.memoryTopics().map { it.name })
            assertEquals(listOf("fetch_url"), g.home.memoryTopics().single().provenance?.taintedBy)
        } finally {
            host.clear()
        }
    }
}

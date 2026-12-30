package dev.locus.feature.library

import dev.locus.core.data.repository.Library
import dev.locus.core.designsystem.UiText
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.toList
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Library's states (loading, ready) and actions that fail: shown with a retry, never a crash. */
class LibraryViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    @Test
    fun `starts loading, then shows the library with project memory`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val project = assertNotNull(g.projects.create("Garden"))
            g.home.projectMemory(project.id).saveMemory("soil", "Soil pH", "Slightly acidic.")
            val vm = host.add(LibraryViewModel(g.library))
            assertEquals(LibraryUiState.Loading, vm.uiState.value)

            vm.uiState.launchIn(backgroundScope)
            val ready = vm.uiState.first { it is LibraryUiState.Ready } as LibraryUiState.Ready
            assertEquals("Garden", ready.library.projectMemory.single().projectName)
            assertEquals("soil", ready.library.projectMemory.single().topics.single().name)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `project memory is edited, moved and forgotten from Library`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val project = assertNotNull(g.projects.create("Garden"))
            g.home.projectMemory(project.id).saveMemory("soil", "Soil pH", "Slightly acidic.")
            g.home.projectMemory(project.id).saveMemory("beds", "Raised beds", "Three beds.")
            val vm = host.add(LibraryViewModel(g.library))
            vm.uiState.launchIn(backgroundScope)

            vm.saveMemory("soil", "Soil pH", "pH 6.2.", project.id).join()
            assertEquals("pH 6.2.\n", g.home.projectMemory(project.id).readMemory("soil"))

            vm.moveMemoryToGeneral(project.id, "soil").join()
            val moved = vm.uiState.first { (it as? LibraryUiState.Ready)?.library?.memory?.isNotEmpty() == true } as LibraryUiState.Ready
            assertEquals(listOf("soil"), moved.library.memory.map { it.name })
            assertEquals(listOf("beds"), moved.library.projectMemory.single().topics.map { it.name })

            vm.forgetMemory("beds", project.id).join()
            val gone = vm.uiState.first { (it as? LibraryUiState.Ready)?.library?.projectMemory?.isEmpty() == true } as LibraryUiState.Ready
            assertTrue(gone.library.projectMemory.isEmpty())
            assertNull(vm.error.value)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a helper draft made after reading outside content shows its sources for review, and approving drops them`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            g.home.draftAgent(
                dev.locus.core.agent.home.AgentHome.AgentDefinition(
                    "deal-finder", "Finds deals", listOf("web_search"), maxSteps = 5, body = "Find deals.", taintSources = listOf("web_read", "email_read"),
                ),
            )
            val vm = host.add(LibraryViewModel(g.library))
            vm.uiState.launchIn(backgroundScope)
            val ready = vm.uiState.first { (it as? LibraryUiState.Ready)?.library?.agents?.isNotEmpty() == true } as LibraryUiState.Ready
            val draft = ready.library.agents.single()
            assertTrue(draft.draft)
            assertEquals(listOf("email_read", "web_read"), draft.taintSources)

            vm.approveAgent("deal-finder").join()
            val approved = vm.uiState.first { (it as? LibraryUiState.Ready)?.library?.agents?.singleOrNull()?.draft == false } as LibraryUiState.Ready
            assertEquals(emptyList(), approved.library.agents.single().taintSources)
            assertNull(vm.error.value)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `an imported skill's new name is looked up again when it's saved`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val md = "---\nname: pdf-tools\ndescription: Splits PDFs.\n---\nImported."
            g.http = { request ->
                when {
                    request.url.encodedPath.endsWith("/contents/SKILL.md") -> respond(md)
                    "/contents" in request.url.encodedPath ->
                        respond("""[{"name":"SKILL.md","path":"SKILL.md","type":"file","size":${md.length},"download_url":"https://github.com/x"}]""")
                    else -> respond("[]")
                }
            }
            g.home.draftSkill("pdf-tools", "Mine", "Mine.", emptyMap())
            val vm = host.add(LibraryViewModel(g.library))
            vm.importSkillFromGitHub("https://github.com/owner/skills")
            val review = assertIs<SkillImportStatus.Review>(vm.importStatus.first { it is SkillImportStatus.Review || it is SkillImportStatus.Failed })
            assertNull(review.renameProblem("pdf-tools-2"))

            // A chat drafts a skill under that name while the review is open.
            g.home.draftSkill("pdf-tools-2", "The chat's", "From the chat.", emptyMap())
            vm.renameImport("pdf-tools-2")
            val refused = assertIs<SkillImportStatus.Review>(vm.importStatus.first { it !== review })
            assertEquals(UiText.Res(R.string.library_skills_rename_taken), refused.renameProblem("pdf-tools-2"))
            assertEquals("The chat's", g.home.skillDrafts().single { it.name == "pdf-tools-2" }.description)

            // A free name saves it, once however often Save is tapped.
            vm.renameImport("pdf-tools-3")
            vm.renameImport("pdf-tools-3")
            assertEquals(SkillImportStatus.Imported("pdf-tools-3"), vm.importStatus.first { it !== refused })
            testScheduler.advanceUntilIdle()
            assertEquals(SkillImportStatus.Imported("pdf-tools-3"), vm.importStatus.value)
            assertEquals(setOf("pdf-tools", "pdf-tools-2", "pdf-tools-3"), g.library.skillNames())
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a failed action is reported with a retry instead of crashing`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val project = assertNotNull(g.projects.create("Garden"))
            val vm = host.add(LibraryViewModel(g.library))

            // The project has no such note: the move fails.
            vm.moveMemoryToGeneral(project.id, "soil").join()
            val error = assertNotNull(vm.error.value)
            assertEquals(UiText.Res(R.string.library_error_move_memory, "soil"), error.title)
            // The data layer's reason, or our own words when it gave none: never an empty banner.
            assertTrue(error.message.let { it !is UiText.Plain || it.value.isNotBlank() }, error.message.toString())

            // Once the note is there, Try again does the same move.
            g.home.projectMemory(project.id).saveMemory("soil", "Soil pH", "Slightly acidic.")
            assertNotNull(error.retry).invoke()
            assertNull(vm.error.value)
            testScheduler.advanceUntilIdle()
            assertNull(vm.error.value)
            assertEquals("Slightly acidic.\n", g.home.readMemory("soil"))

            vm.saveMemory("x", "s", "c", projectId = "not a project").join()
            assertEquals(UiText.Res(R.string.library_error_save_memory, "x"), vm.error.value?.title)
            vm.dismissError()
            assertNull(vm.error.value)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `leaving mid-action cancels it without reporting an error`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val vm = host.add(LibraryViewModel(g.library))
            g.home.saveMemory("coffee", "How the user takes coffee", "Flat white.")

            val job = vm.forgetMemory("coffee")
            job.cancel(CancellationException("Left the screen"))
            job.join()
            assertTrue(job.isCancelled)
            assertNull(vm.error.value)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a library that can't be read shows why, and a retry shows loading first`() = runTest {
        val failed = flow<Library> { throw IOException("Disk unavailable") }.asUiStates(reloading = false).toList()
        assertEquals(listOf<LibraryUiState>(LibraryUiState.Failed(UiText.Plain("Disk unavailable"))), failed)
        val silent = flow<Library> { throw IOException() }.asUiStates(reloading = false).toList().single()
        assertEquals(LibraryUiState.Failed(UiText.Res(R.string.library_load_failed_body)), silent, "no reason given: our own words")

        val library = Library(memory = emptyList(), skills = emptyList(), connectors = emptyList())
        assertEquals(listOf(LibraryUiState.Loading, LibraryUiState.Ready(library)), flowOf(library).asUiStates(reloading = true).toList())
        assertEquals(listOf<LibraryUiState>(LibraryUiState.Ready(library)), flowOf(library).asUiStates(reloading = false).toList())
    }

    @Test
    fun `cancellation while reading isn't shown as a failure`() = runTest {
        assertFailsWith<CancellationException> {
            flow<Library> { throw CancellationException("gone") }.asUiStates(reloading = false).toList()
        }
    }

    @Test
    fun `retrying the read gets the library again`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val vm = host.add(LibraryViewModel(g.library))
            vm.uiState.launchIn(backgroundScope)
            assertIs<LibraryUiState.Ready>(vm.uiState.first { it is LibraryUiState.Ready })
            g.home.saveMemory("coffee", "How the user takes coffee", "Flat white.")
            vm.retryLoad()
            val ready = vm.uiState.first { (it as? LibraryUiState.Ready)?.library?.memory?.isNotEmpty() == true } as LibraryUiState.Ready
            assertEquals("coffee", ready.library.memory.single().name)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `cancelling a sign-in while its server is looked up leaves no error`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val asked = CompletableDeferred<Unit>()
            g.http = {
                asked.complete(Unit)
                awaitCancellation()
            }
            val vm = host.add(LibraryViewModel(g.library))
            vm.addMcpServer("Notes", "https://notes.example/mcp", null)
            asked.await()
            assertIs<SignInStatus.Working>(vm.signInStatus.value)
            vm.cancelSignIn()
            // The look runs on a real thread; its end comes back to this one.
            withContext(Dispatchers.Default) { delay(300) }
            testScheduler.advanceUntilIdle()
            assertNull(vm.signInStatus.value)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a server that can't be added says why in its form, and one that can closes it`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val vm = host.add(LibraryViewModel(g.library))
            vm.addLocalMcpServer("Broken", "", emptyList(), emptyList())
            val failed = withContext(Dispatchers.Default) { withTimeout(10_000) { merge(vm.serviceSetup.map { it.error }, vm.signInStatus).first { it != null } } }
            assertIs<UiText>(failed, "the form says it, not the page under it")
            assertFalse(vm.serviceSetup.value.adding)
            vm.addLocalMcpServer("Fetch", "uvx mcp-server-fetch", emptyList(), emptyList())
            withContext(Dispatchers.Default) { withTimeout(10_000) { vm.serviceSetup.first { it.added } } }
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a remote server that can't be reached says why in its form, or on the page once the form is closed`() = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            val answer = CompletableDeferred<Unit>()
            g.http = { answer.await(); throw IOException("No route to host") }
            val vm = host.add(LibraryViewModel(g.library))
            vm.addMcpServer("Notes", "https://notes.example/mcp", null)
            withContext(Dispatchers.Default) { withTimeout(10_000) { vm.serviceSetup.first { it.adding } } }
            vm.resetServiceSetup()
            answer.complete(Unit)
            withContext(Dispatchers.Default) { withTimeout(10_000) { vm.signInStatus.first { it is SignInStatus.Failed } } }
            assertNull(vm.serviceSetup.value.error)

            vm.addMcpServer("Notes", "https://notes.example/mcp", null)
            withContext(Dispatchers.Default) { withTimeout(10_000) { vm.serviceSetup.first { it.error != null } } }
            assertNull(vm.signInStatus.value)
        } finally {
            host.clear()
        }
    }
}

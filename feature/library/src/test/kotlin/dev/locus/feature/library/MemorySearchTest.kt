package dev.locus.feature.library

import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.data.repository.Library
import dev.locus.core.data.repository.MemoryMatches
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The search in Library → Memory (docs/design/memory-search.md, "Search in Library"). */
class MemorySearchTest {
    @get:Rule
    val main = MainDispatcherRule()
    private val host = ViewModelHost()

    private class Setup(val g: TestGraph, val vm: LibraryViewModel, val project: String) {
        val search get() = vm.memorySearch

        suspend fun found(query: String, until: (MemorySearchState.Found) -> Boolean = { true }): MemorySearchState.Found {
            search.search(query)
            return search.state.first { it is MemorySearchState.Found && it.query == query.trim() && until(it) } as MemorySearchState.Found
        }

        suspend fun library(): Library = (vm.uiState.first { it is LibraryUiState.Ready } as LibraryUiState.Ready).library
    }

    private fun searching(block: suspend TestScope.(Setup) -> Unit) = runTest {
        try {
            val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
            g.home.saveMemory("coffee-order", "Flat white with oat milk", "Flat white, no sugar.", by = MemoryAuthor.USER)
            g.home.saveMemory("groceries", "Weekly shop", "Bread, eggs and coffee beans.", by = MemoryAuthor.AGENT, taintedBy = listOf("fetch_url"))
            g.home.saveMemory("home-network", "Router and NAS", "NAS at 192.168.1.40.", by = MemoryAuthor.AGENT)
            val project = assertNotNull(g.projects.create("Garden")).id
            g.home.projectMemory(project).saveMemory("soil", "Soil pH", "Coffee grounds went in the compost.", by = MemoryAuthor.USER)
            val vm = host.add(LibraryViewModel(g.library))
            vm.uiState.launchIn(backgroundScope)
            vm.memorySearch.state.launchIn(backgroundScope)
            block(Setup(g, vm, project))
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a search finds general and project notes, best match first, with where they came from`() = searching { s ->
        val found = s.found(" coffee ").matches
        assertEquals(listOf("coffee-order", "groceries"), found.general.map { it.name })
        assertEquals(listOf("Garden" to listOf("soil")), found.projects.map { p -> p.projectName to p.topics.map { it.name } })
        assertEquals(3, found.count)
        // The rows' origin and warning lines read the same record as the full list.
        assertEquals(listOf("fetch_url"), found.general.last().provenance?.taintedBy)
        assertEquals(s.library().memory.first { it.name == "groceries" }, found.general.last())
    }

    @Test
    fun `no match is a result, and clearing the field or a single letter shows every note`() = searching { s ->
        assertEquals(0, s.found("bicycle").matches.count)
        s.search.search("")
        assertEquals(MemorySearchState.All, s.search.state.first { it !is MemorySearchState.Found })
        s.found("coffee")
        s.search.search("c")
        assertEquals(MemorySearchState.All, s.search.state.first { it !is MemorySearchState.Found })
        assertEquals("c", s.search.query.value)
    }

    @Test
    fun `a note edited, moved or forgotten during a search shows as it is now`() = searching { s ->
        s.found("coffee") { it.matches.count == 3 }
        s.vm.saveMemory("home-network", "Router and NAS", "NAS next to the coffee machine.").join()
        val edited = s.found("coffee") { it.matches.count == 4 }
        assertTrue("coffee machine" in edited.matches.general.first { it.name == "home-network" }.content)

        s.vm.saveMemory("groceries", "Weekly shop", "Bread and eggs.").join()
        s.found("coffee") { m -> m.matches.general.none { it.name == "groceries" } }

        s.vm.moveMemoryToGeneral(s.project, "soil").join()
        s.found("coffee") { m -> m.matches.projects.isEmpty() && m.matches.general.any { it.name == "soil" } }

        s.vm.forgetMemory("coffee-order").join()
        val left = s.found("coffee") { m -> m.matches.general.none { it.name == "coffee-order" } }
        assertEquals(setOf("home-network", "soil"), left.matches.general.map { it.name }.toSet())
    }

    @Test
    fun `more notes than a list shows are said to be more`() = searching { s ->
        assertFalse(s.found("coffee").matches.full)
        repeat(MemoryMatches.MAX + 5) { s.g.home.saveMemory("tea-$it", "Tea number $it", "A tea.", by = MemoryAuthor.USER) }
        s.g.library.refresh()
        val found = s.found("tea") { it.matches.count >= MemoryMatches.MAX }.matches
        assertEquals(MemoryMatches.MAX, found.general.size)
        assertTrue(found.full)
    }

    @Test
    fun `a search over a project that was deleted meanwhile brings nothing of it back`() = searching { s ->
        val before = s.library()
        val folder = java.io.File(s.g.context.filesDir, "agent-home").walkTopDown().first { it.name == "memory" && s.project in it.path }
        folder.deleteRecursively()
        assertEquals(emptyList(), s.g.library.searchMemory("coffee", before)?.projects)
        assertFalse(folder.exists())
    }

    @Test
    fun `the last results stay while the next search runs`() = searching { s ->
        val first = s.found("coffee")
        s.search.search("coffee mach")
        testScheduler.runCurrent()
        assertEquals(first, assertIs<MemorySearchState.Found>(s.search.state.value))
    }

    @Test
    fun `notes that can't be read say so, and trying again shows the results`() = searching { s ->
        var broken = true
        val library = s.library()
        val search = MemorySearch(
            find = { q, l -> if (broken) throw java.io.IOException("unreadable") else s.g.library.searchMemory(q, l) },
            library = kotlinx.coroutines.flow.flowOf(library),
            scope = backgroundScope,
        )
        search.state.launchIn(backgroundScope)
        search.search("coffee")
        assertEquals(MemorySearchState.Failed, search.state.first { it != MemorySearchState.All })
        broken = false
        search.retry()
        assertEquals(3, (search.state.first { it is MemorySearchState.Found } as MemorySearchState.Found).matches.count)
    }
}

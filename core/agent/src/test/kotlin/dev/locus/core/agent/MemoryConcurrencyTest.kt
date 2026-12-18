package dev.locus.core.agent

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.agent.home.MemoryStore
import dev.locus.core.agent.home.MemoryTidy
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Memory saves that run at once (#566): two chats of one project saving together, a Library edit landing with a chat's
 * save, and Tidy's Apply after a chat saved a note under the merge's new name. Each memory folder has one lock, whichever
 * store object reaches it, and its files are written whole.
 */
class MemoryConcurrencyTest {
    private val projectId = "0f8fad5b-d9cb-469f-a165-70867728950e"
    private val root = Files.createTempDirectory("home").toFile()

    @Test
    fun `two stores of one project memory saving at once keep both index lines`() {
        val home = AgentHome(root)
        val a = home.projectMemory(projectId)
        val b = home.projectMemory(projectId)
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val saves = (0 until 200).map { i ->
                pool.submit {
                    start.await()
                    (if (i % 2 == 0) a else b).saveMemory("note $i", "Summary $i", "Text $i", by = MemoryAuthor.AGENT, chatId = "chat-$i")
                }
            }
            start.countDown()
            saves.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        val index = home.projectMemory(projectId).memoryIndex().lines()
        assertEquals(200, index.size, "every save kept its index line")
        assertEquals(200, home.projectMemoryTopics(projectId).count { it.provenance?.by == MemoryAuthor.AGENT }, "and its provenance")
    }

    @Test
    fun `a flagged note keeps its flag while other saves run`() {
        val home = AgentHome(root)
        home.projectMemory(projectId).saveMemory("from the web", "Read online", "Text", by = MemoryAuthor.AGENT, taintedBy = listOf("web_read"))
        val pool = Executors.newFixedThreadPool(4)
        try {
            (0 until 200).map { i -> pool.submit { home.projectMemory(projectId).saveMemory("n$i", "s", "t", by = MemoryAuthor.USER) } }
                .forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(listOf("web_read"), home.projectMemoryTopics(projectId).single { it.name == "from-the-web" }.provenance?.taintedBy)
    }

    @Test
    fun `a damaged provenance file is kept aside, not overwritten as empty`() {
        val home = AgentHome(root)
        val store = home.projectMemory(projectId)
        store.saveMemory("web", "Read online", "Text", by = MemoryAuthor.AGENT, taintedBy = listOf("web_read"))
        val file = File(store.dir, ".provenance.json")
        file.writeText(file.readText().trimEnd().dropLast(2))
        store.saveMemory("other", "s", "t", by = MemoryAuthor.USER)
        assertTrue(File(store.dir, ".provenance.json.unreadable").readText().contains("web_read"))
    }

    @Test
    fun `no half-written file is ever left in the memory folder`() {
        val home = AgentHome(root)
        repeat(20) { home.saveMemory("n$it", "s", "t", by = MemoryAuthor.USER) }
        assertEquals(emptyList(), home.globalMemory.dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }.map { it.name })
        assertEquals(20, home.memoryTopics().size)
    }

    @Test
    fun `Tidy never merges over a note saved under the merge's new name since it read the notes`() {
        val home = AgentHome(root)
        home.saveMemory("coffee", "Flat white", "Flat white.", by = MemoryAuthor.AGENT)
        home.saveMemory("tea", "Green tea", "Green tea.", by = MemoryAuthor.AGENT)
        val snapshot = MemoryTidy.snapshot(listOf(MemoryTidy.Group(null, null, home.memoryTopics())))
        val ids = snapshot.entries.associate { it.topic.name to it.id }
        val answer = """{"changes":[{"action":"merge","ids":["${ids["coffee"]}","${ids["tea"]}"],"topic":"drinks","content":"Flat white; green tea."}]}"""
        val proposals = (MemoryTidy.parse(answer, snapshot) as MemoryTidy.Parsed.Proposals).proposals
        // Before Apply, a chat saves its own note called "drinks".
        home.saveMemory("drinks", "Water", "Two litres a day.", by = MemoryAuthor.AGENT)

        val applied = MemoryTidy.apply(proposals) { home.globalMemory }

        assertEquals(MemoryTidy.Applied(0, listOf("drinks")), applied)
        assertEquals("Two litres a day.", home.globalMemory.readMemory("drinks")?.trim())
        assertTrue(home.globalMemory.hasMemory("coffee") && home.globalMemory.hasMemory("tea"))
    }

    @Test
    fun `stores of the same folder share one lock`() {
        val home = AgentHome(root)
        val a: MemoryStore = home.projectMemory(projectId)
        val b: MemoryStore = home.projectMemory(projectId)
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            pool.submit { a.atomically { inside.countDown(); release.await(5, TimeUnit.SECONDS) } }
            inside.await(5, TimeUnit.SECONDS)
            val saving = Thread { b.saveMemory("late", "s", "t") }.apply { start() }
            saving.join(200)
            assertTrue(saving.isAlive, "the other store's save waits for the lock")
            release.countDown()
            saving.join(5_000)
            assertTrue(b.hasMemory("late"))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}

package dev.locus.core.data.acp

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is kept of a kept agent's run: [KeptStore] and [KeptLedger] (docs/design/external-agents.md, "Keeping the turn alive"). */
class KeptStoreTest {
    private val dir = Files.createTempDirectory("kept-store").toFile()
    private val store = KeptStore(dir)

    @After
    fun tearDown() = dev.locus.core.model.FileTrees.delete(dir).let { }

    @Test
    fun `the last two saves are there, so the transcript finds its own wherever Locus was ended`() = runBlocking {
        for (n in 1L..3L) store.save("c1", n, KeptRun("r", taken = n))
        assertNull(store.load("c1", 1))
        assertEquals(listOf(2L, 3L), listOf(2L, 3L).map { KeptStore(dir).load("c1", it)?.taken })
        store.save("c1", 0, null)
        assertNull(store.load("c1", 3))
        assertNull(store.load("../c1", 3), "never outside its folder")
    }

    @Test
    fun `a deleted chat's run goes with the temporary file beside it, and another chat's stays`() = runBlocking {
        store.save("c1", 1, KeptRun("r1"))
        store.save("c2", 1, KeptRun("r2"))
        for (name in listOf("c1.json.tmp", "c1.json.corrupt", "c2.json.tmp")) File(dir, name).writeText("a run")
        assertTrue(store.forget("c1"))
        assertEquals(setOf("c2.json", "c2.json.tmp"), dir.list()!!.toSet())
        assertEquals("r2", store.load("c2", 1)?.run)
    }

    @Test
    fun `a run to stop later is kept for its machine until it's stopped`() = runBlocking {
        val orphan = KeptStore.Orphan("h1", "c1", "r1")
        store.addOrphan(orphan)
        store.addOrphan(orphan)
        store.addOrphan(orphan.copy(hostId = "h2"))
        assertEquals(listOf(orphan), store.orphans("h1"))
        store.dropOrphan(orphan)
        assertEquals(emptyList(), store.orphans("h1"))
        assertEquals(1, store.orphans("h2").size)
    }

    @Test
    fun `lines keep their numbers until they're confirmed, and an answer closes its question in the same step`() {
        val ledger = KeptLedger(KeptRun("r", sent = 4, pending = listOf("d"), asks = listOf("old?")))
        ledger.asked("n:1", "new?")
        assertEquals(listOf("old?", "new?"), ledger.snapshot().asks, "one not asked again yet is still open")
        ledger.asked("n:0", "old?")
        ledger.answered("n:0", "yes")
        ledger.add("f")
        assertEquals(listOf(4L to "d", 5L to "yes", 6L to "f"), ledger.after(3))
        assertEquals(listOf("new?"), ledger.snapshot().asks)
        assertTrue(ledger.confirmed(5))
        assertTrue(ledger.confirmed(2), "an older word changes nothing")
        assertEquals(listOf(6L to "f"), ledger.after(0))
        assertFalse(ledger.confirmed(7), "more than was ever sent from here")
    }

    @Test
    fun `JSON goes as ASCII and means the same`() {
        val json = """{"t":"é 中 😀 \n ~"}"""
        val ascii = asciiJson(json)
        assertTrue(ascii.all { it.code in 0x20..0x7E })
        assertEquals(kotlinx.serialization.json.Json.parseToJsonElement(json), kotlinx.serialization.json.Json.parseToJsonElement(ascii))
    }
}

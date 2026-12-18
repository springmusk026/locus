package dev.locus.core.ondevice.gguf

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #327: the saved KV caches on disk: which one a turn may load, LRU under the cap, and what's deleted. */
class GgufKvCacheTest {
    @get:Rule val temp = TemporaryFolder()

    private var clock = 1_000_000L
    private var free = Long.MAX_VALUE

    private fun cache(cap: Long = GgufKvCache.CAP_BYTES, dir: File = temp.root) =
        GgufKvCache(dir, capBytes = cap, marginBytes = 100, freeBytes = { free }, now = { clock })

    private fun key(chat: String = "chat-1") = KvKey(chat, "/models/qwen.gguf", 2_000_000_000L, 1_700_000_000_000L, 16_384, 512)

    private val prefix = KvPrefix.of("tools", listOf("system", "hello", "reply"))

    /** Saves [bytes] bytes as [key]'s chat's state, as the bridge would. */
    private fun GgufKvCache.save(key: KvKey, bytes: Int = 100, prefix: List<String> = this@GgufKvCacheTest.prefix): Boolean {
        val scratch = scratchFile(key.chatId)
        scratch.writeBytes(ByteArray(bytes))
        clock += 1_000
        return commit(key, prefix, tokens = 300, scratch = scratch, bytes = bytes.toLong(), epoch = epoch(key.chatId))
    }

    private fun files() = temp.root.listFiles().orEmpty().map { it.name }.sorted()

    @Test
    fun `a state is found under the same key and prefix`() {
        val cache = cache()
        assertTrue(cache.save(key()))
        val found = assertNotNull(cache.find(key(), prefix))
        assertEquals(100, found.length())
        // A request that grew since (the new message) still uses it.
        assertNotNull(cache.find(key(), KvPrefix.of("tools", listOf("system", "hello", "reply", "next"))))
    }

    @Test
    fun `any change to the model, the context, the version or the chat finds nothing and deletes the state`() {
        val changes = listOf(
            key().copy(modelPath = "/models/other.gguf"),
            key().copy(modelBytes = 2_000_000_001L),
            key().copy(modelModified = 1_700_000_000_001L),
            key().copy(contextTokens = 8_192),
            key().copy(batch = 256),
            key().copy(version = "0-old"),
        )
        for (changed in changes) {
            val cache = cache()
            assertTrue(cache.save(key()))
            assertNull(cache.find(changed, prefix), "$changed")
            assertNull(cache.find(key(), prefix), "a mismatch deletes the state ($changed)")
            assertEquals(emptyList(), files())
        }
        val cache = cache()
        assertTrue(cache.save(key("chat-1")))
        assertNull(cache.find(key("chat-2"), prefix), "another chat has no state")
        assertNotNull(cache.find(key("chat-1"), prefix), "and doesn't touch this one's")
    }

    @Test
    fun `a transcript that went another way from the system prompt on finds nothing`() {
        val cache = cache()
        assertTrue(cache.save(key()))
        assertNull(cache.find(key(), KvPrefix.of("other tools", listOf("system", "hello"))))
        assertTrue(cache.save(key()))
        assertNull(cache.find(key(), KvPrefix.of("tools", listOf("another system prompt", "hello"))))
        assertEquals(emptyList(), files())
        // Sharing the tools and the system prompt is enough: the bridge reuses that much and reads the rest.
        assertTrue(cache.save(key()))
        assertNotNull(cache.find(key(), KvPrefix.of("tools", listOf("system", "edited"))))
    }

    @Test
    fun `a missing, damaged or cut short sidecar finds nothing and the state is deleted`() {
        val cache = cache()
        assertNull(cache.find(key(), prefix), "nothing saved")

        assertTrue(cache.save(key()))
        val meta = temp.root.listFiles()!!.single { it.name.endsWith(".meta") }
        meta.writeText("version=garbage")
        assertNull(cache.find(key(), prefix))
        assertEquals(emptyList(), files())

        assertTrue(cache.save(key()))
        temp.root.listFiles()!!.single { it.name.endsWith(".meta") }.delete()
        assertNull(cache.find(key(), prefix))
        assertEquals(emptyList(), files())

        assertTrue(cache.save(key()))
        temp.root.listFiles()!!.single { it.name.endsWith(".kv") }.writeBytes(ByteArray(40))
        assertNull(cache.find(key(), prefix), "the state isn't the size the bridge wrote")
        assertEquals(emptyList(), files())
    }

    @Test
    fun `a failed or short save keeps nothing`() {
        val cache = cache()
        val scratch = cache.scratchFile("chat-1").apply { writeBytes(ByteArray(10)) }
        assertFalse(cache.commit(key(), prefix, 300, scratch, bytes = 0, epoch = 0), "the bridge returned 0")
        scratch.writeBytes(ByteArray(10))
        assertFalse(cache.commit(key(), prefix, 300, scratch, bytes = 20, epoch = 0), "the file is shorter than reported")
        assertEquals(emptyList(), files())
    }

    @Test
    fun `the least recently used states go first to stay under the cap`() {
        val cache = cache(cap = 250)
        assertTrue(cache.save(key("a")))
        assertTrue(cache.save(key("b")))
        assertTrue(cache.save(key("c")), "300 bytes: the oldest goes")
        assertNull(cache.find(key("a"), prefix))
        assertNotNull(cache.find(key("b"), prefix))
        assertNotNull(cache.find(key("c"), prefix))
    }

    @Test
    fun `a state loaded again is kept over one saved later but not used since`() {
        val cache = cache(cap = 250)
        assertTrue(cache.save(key("a")))
        assertTrue(cache.save(key("b")))
        clock += 1_000
        cache.touch("a")
        assertTrue(cache.save(key("c")))
        assertNotNull(cache.find(key("a"), prefix), "touched on load: newer than b")
        assertNull(cache.find(key("b"), prefix))
        assertNotNull(cache.find(key("c"), prefix))
    }

    @Test
    fun `a state bigger than the cap on its own isn't kept`() {
        val cache = cache(cap = 50)
        assertFalse(cache.save(key()))
        assertTrue(files().none { it.endsWith(".kv") })
    }

    @Test
    fun `a state over the cap on its own keeps the chat's previous state and every other chat's`() {
        val cache = cache(cap = 250)
        assertTrue(cache.save(key("a")))
        assertTrue(cache.save(key("b")))
        assertFalse(cache.save(key("a"), bytes = 300))
        assertEquals(100, assertNotNull(cache.find(key("a"), prefix)).length(), "a's previous state")
        assertEquals(100, assertNotNull(cache.find(key("b"), prefix)).length())
        assertEquals(4, files().size, "no scratch file left: ${files()}")
    }

    @Test
    fun `there's no room to save when free space is below the cap and its margin`() {
        val cache = cache(cap = 1_000)
        free = 1_100
        assertTrue(cache.hasRoom)
        free = 1_099
        assertFalse(cache.hasRoom)
    }

    @Test
    fun `invalidating a chat deletes only its files`() {
        val cache = cache()
        assertTrue(cache.save(key("a")))
        assertTrue(cache.save(key("b")))
        cache.invalidate("a")
        assertNull(cache.find(key("a"), prefix))
        assertNotNull(cache.find(key("b"), prefix))
        assertEquals(2, files().size, "b's state and sidecar")
    }

    @Test
    fun `a save that started before its chat was invalidated keeps nothing`() {
        val cache = cache()
        val epoch = cache.epoch("a")
        val scratch = cache.scratchFile("a").apply { writeBytes(ByteArray(100)) }
        cache.invalidate("a")
        assertFalse(cache.commit(key("a"), prefix, 300, scratch, 100, epoch))
        assertEquals(emptyList(), files())
        // Saves after it are kept again.
        assertTrue(cache.save(key("a")))
    }

    @Test
    fun `the sweep at start removes other versions, orphans and scratch files only`() {
        val cache = cache()
        assertTrue(cache.save(key("current")))
        assertTrue(cache.save(key("old").copy(version = "0-old")))
        assertTrue(cache.save(key("orphan")))
        val orphanMeta = temp.root.listFiles()!!.filter { it.name.endsWith(".meta") }
            .single { KvMeta.decode(it.readText())?.key?.chatId == "orphan" }
        orphanMeta.delete()
        cache.scratchFile("crashed").writeBytes(ByteArray(5))

        cache.sweep()

        assertEquals(2, files().size, "${files()}")
        assertNotNull(cache.find(key("current"), prefix))
    }

    @Test
    fun `the sidecar reads back as written`() {
        val meta = KvMeta(key(), prefix, tokens = 1234, bytes = 5678)
        assertEquals(meta, KvMeta.decode(meta.encode()))
        assertNull(KvMeta.decode(""))
        assertNull(KvMeta.decode(meta.encode().replace("ctx=16384", "ctx=lots")))
    }
}

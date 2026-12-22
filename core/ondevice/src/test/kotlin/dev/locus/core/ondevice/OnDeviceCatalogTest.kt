package dev.locus.core.ondevice

import dev.locus.core.ondevice.gguf.GgufCatalog
import dev.locus.core.ondevice.gguf.HfHub
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The LiteRT-LM catalogue as shipped: each file is checked against a fixed size and SHA-256, so its
 * URL has to name a commit. A branch (`main`) moves when upstream replaces the file (#779).
 */
class OnDeviceCatalogTest {
    private val models = OnDeviceCatalog.models

    @Test
    fun `every download URL names a commit, never main`() {
        assertTrue(models.isNotEmpty())
        models.forEach { m ->
            assertFalse("/resolve/main/" in m.url, "${m.id}: ${m.url}")
            val ref = assertNotNull(HfHub.parseFileUrl(m.url), "${m.id}: not a Hugging Face file URL")
            assertTrue(ref.pinned, "${m.id}: revision ${ref.revision} is not a commit")
        }
    }

    @Test
    fun `each model's revision, size and checksum belong together`() {
        data class Pinned(val revision: String, val sizeBytes: Long, val sha256: String)

        val expected = mapOf(
            "gemma-4-e2b" to Pinned(
                "0cf3bf1bda4b23e529296ca85ea8ba97807e027c",
                2_588_147_712,
                "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
            ),
            "gemma-4-e4b" to Pinned(
                "f254b5ba6e36f7d89cc7892e268e9877bc20f0a0",
                3_659_530_240,
                "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0",
            ),
        )
        assertEquals(expected.keys, models.map { it.id }.toSet())
        models.forEach { m ->
            val want = expected.getValue(m.id)
            assertEquals(want.revision, HfHub.parseFileUrl(m.url)?.revision, "${m.id}: revision")
            assertEquals(want.sizeBytes, m.sizeBytes, "${m.id}: size")
            assertEquals(want.sha256, m.sha256, "${m.id}: sha256")
        }
    }

    @Test
    fun `no recommended GGUF download uses main either`() {
        GgufCatalog.models.forEach { e ->
            assertFalse("/resolve/main/" in e.source.resolveUrl, "${e.id}: ${e.source.resolveUrl}")
        }
    }
}

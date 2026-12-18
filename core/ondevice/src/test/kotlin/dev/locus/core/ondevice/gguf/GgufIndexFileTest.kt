package dev.locus.core.ondevice.gguf

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #588: the GGUF index survives a torn write instead of reading as "no models". */
class GgufIndexFileTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun entry(id: String) = buildJsonObject { put("id", JsonPrimitive(id)) }
    private fun ids(file: GgufIndexFile) = file.read().map { it["id"].toString().trim('"') }

    @Test
    fun `a damaged index reads as the last good one, not as no models`() {
        val path = File(tmp.root, "models.json")
        val index = GgufIndexFile(path)
        index.write(listOf(entry("gguf:a")))
        index.write(listOf(entry("gguf:a"), entry("gguf:b")))
        // Power lost mid-write: half a file.
        path.writeText("""[{"id":"gguf:a"},{"id":"gg""")
        assertEquals(listOf("gguf:a"), ids(index))
    }

    @Test
    fun `a damaged index never becomes the backup`() {
        val path = File(tmp.root, "models.json")
        val index = GgufIndexFile(path)
        index.write(listOf(entry("gguf:a")))
        index.write(listOf(entry("gguf:a"), entry("gguf:b")))
        path.writeText("{torn")
        // The next write (a model's flag changed) replaces the index; the good backup stays.
        index.write(listOf(entry("gguf:a"), entry("gguf:b")))
        path.writeText("{torn again")
        assertEquals(listOf("gguf:a"), ids(index))
    }

    @Test
    fun `a write leaves no temporary file and reads back`() {
        val path = File(tmp.root, "models.json")
        val index = GgufIndexFile(path)
        assertTrue(index.read().isEmpty())
        index.write(listOf(entry("gguf:x")))
        assertEquals(listOf("gguf:x"), ids(index))
        assertFalse(File(tmp.root, "models.json.tmp").exists())
    }
}

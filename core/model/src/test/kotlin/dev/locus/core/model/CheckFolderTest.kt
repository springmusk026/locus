package dev.locus.core.model

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which folder a command's check runs in, so that a pass in one never clears a failure in another. */
class CheckFolderTest {
    @Test
    fun `the check runs where the cd before it went`() {
        val folders = mapOf(
            "npm test" to "/workspace",
            "cd web && npm test" to "/workspace/web",
            "cd ./web/ ; npm test" to "/workspace/web",
            "cd web\nnpm test" to "/workspace/web",
            "cd \"web\" && npm test && cd ../api" to "/workspace/web",
            "cd web && npm run build && cd ../api && npm test" to "/workspace/api",
            "cd /workspace/web && npm test" to "/workspace/web",
            "(cd web && npm ci) && npm test" to "/workspace",
            "cd ~/app && npm test" to "~/app",
            "cd \$APP && npm test" to "\$APP",
            "cd && npm test" to "~",
        )
        assertEquals(folders, folders.mapValues { CheckFolder.of(it.key) })
    }

    @Test
    fun `it starts where the command was sent to`() {
        assertEquals("/workspace/web", CheckFolder.of("npm test", "web"))
        assertEquals("/workspace/web/app", CheckFolder.of("cd app && npm test", "/workspace/web"))
    }

    @Test
    fun `a line of cd alone only moves`() {
        assertTrue(CheckFolder.onlyMoves("cd web"))
        assertFalse(CheckFolder.onlyMoves("cd web && npm test"))
        assertFalse(CheckFolder.onlyMoves("npm test"))
    }
}

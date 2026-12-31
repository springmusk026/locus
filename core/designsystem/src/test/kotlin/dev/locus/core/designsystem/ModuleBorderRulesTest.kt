package dev.locus.core.designsystem

import dev.locus.core.designsystem.ModuleBorders.Edge
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What [ModuleBorderTest] reads from build files, its list and paths. */
class ModuleBorderRulesTest {

    @Test
    fun everyFormOfADependencyIsRead() {
        val build = """
            api(projects.core.model)
            // implementation(projects.feature.chat)
            "testImplementation"(project(":core:testing"))
            if (playStore) implementation(project(":store:play"))
            implementation(libs.sshlib)
        """.trimIndent()
        val expected = listOf(Edge("core:x", "api", "core:model"), Edge("core:x", "testImplementation", "core:testing"), Edge("core:x", "implementation", "store:play"))
        assertEquals(expected, ModuleBorders.edges("core:x", build))
        assertEquals(emptyList(), ModuleBorders.unread(build))
        assertEquals(listOf("val data = projects.core.data"), ModuleBorders.unread("  val data = projects.core.data"))
    }

    @Test
    fun coreAndFeaturesNeverReachUpOrAcross() {
        assertTrue(ModuleBorders.isNeverAllowed(Edge("core:data", "implementation", "feature:chat")))
        assertTrue(ModuleBorders.isNeverAllowed(Edge("core:data", "testImplementation", "app")))
        assertTrue(ModuleBorders.isNeverAllowed(Edge("feature:chat", "implementation", "feature:tasks")))
        assertFalse(ModuleBorders.isNeverAllowed(Edge("app", "implementation", "feature:chat")))
        assertFalse(ModuleBorders.isNeverAllowed(Edge("feature:chat", "implementation", "core:data")))
    }

    @Test
    fun theListHoldsEdgesAndLibraries() {
        val list = ModuleBorders.parse("# comment\ncore:data api core:model\n\norg.lib core/remote *  # its wrapper\norg.lib core/data/acp 5\n")
        assertEquals(setOf(Edge("core:data", "api", "core:model")), list.edges)
        assertEquals(listOf(Int.MAX_VALUE, 5), list.libraries.map { it.files })
        assertFailsWith<IllegalStateException> { ModuleBorders.parse("core:data core:model") }
    }

    @Test
    fun aFileCountsForItsModuleAndPackage() {
        assertEquals("core/data/mcp", ModuleBorders.folderOf("core/data/src/main/kotlin/dev/locus/core/data/mcp"))
        assertEquals("core/remote", ModuleBorders.folderOf("core/remote/src/main/kotlin/dev/locus/core/remote"))
        assertEquals("app/widget", ModuleBorders.folderOf("app/src/main/kotlin/dev/locus/widget"))
    }
}

package dev.locus

import androidx.navigation3.runtime.NavKey
import org.junit.Test
import java.io.File
import java.util.jar.JarFile
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every route compiled into the app is in the two lists that go through "every route": the device suite's
 * (OpenedRoutes.kt, which ScreensOpenTest opens one by one) and [RoutesSavedStateTest]'s. The device suite only
 * runs at night, so a new route nobody opens there fails here, on the pull request that adds it.
 */
class RoutesListedTest {
    @Test
    fun `the device suite opens every route`() = assertListed("src/androidTest/kotlin/dev/locus/OpenedRoutes.kt")

    @Test
    fun `every route is taken through saved state`() = assertListed("src/test/kotlin/dev/locus/RoutesSavedStateTest.kt")

    private fun assertListed(path: String) {
        val code = File(path).readText().replace(COMMENT, "")
        val missing = routes().filterNot { Regex("\\b$it\\b").containsMatchIn(code) }
        assertEquals(emptyList(), missing, "Routes missing from app/$path")
    }

    /** The app module's [NavKey] classes, from its compiled classes rather than a list someone has to keep. */
    private fun routes(): List<String> {
        val classes = File(ConversationsRoute::class.java.protectionDomain.codeSource.location.toURI()) // AGP hands tests a jar
        val names = JarFile(classes).use { jar -> jar.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }.toList() }
        val routes = names.map { Class.forName(it.removeSuffix(".class").replace('/', '.'), false, javaClass.classLoader) }
            .filter { NavKey::class.java.isAssignableFrom(it) }.map { it.simpleName }.sorted()
        // The lookup itself works: it found the routes at both ends of Routes.kt.
        assertTrue("ConversationsRoute" in routes && "ProjectRulesRoute" in routes, "Found only $routes")
        return routes
    }

    private companion object {
        /** Block and line comments: naming a route there doesn't open it. */
        val COMMENT = Regex("""/\*[\s\S]*?\*/|//.*""")
    }
}

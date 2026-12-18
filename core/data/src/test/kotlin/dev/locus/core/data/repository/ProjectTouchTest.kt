package dev.locus.core.data.repository

import dev.locus.core.database.ProjectDao
import dev.locus.core.database.ProjectEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Marking a project as just used changes only its time (#567): an edit or a delete that lands while a chat starts in it
 * (or a coding agent's message goes) is never undone by the touch.
 */
class ProjectTouchTest {
    private val settings = AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id)

    /** The project table, with [onRead] run right after any read of a row: another writer landing in that moment. */
    private class Racing(private val dao: ProjectDao) : ProjectDao by dao {
        var onRead: (suspend (String) -> Unit)? = null

        override suspend fun get(id: String): ProjectEntity? = dao.get(id).also { onRead?.invoke(id) }
    }

    @Test
    fun `a delete landing while a project is touched stays deleted`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val dao = Racing(g.database.projectDao)
        val projects = ProjectRepository(dao, g.database.conversationDao, g.home, g.settingsRepository, g.workspace, g.io)
        val p = assertNotNull(projects.create("Garden"))
        dao.onRead = { id -> dao.onRead = null; g.database.projectDao.delete(id) }

        projects.touch(p.id)
        dao.onRead?.let { it(p.id) }

        assertNull(g.database.projectDao.get(p.id))
    }

    @Test
    fun `an edit landing while a project is touched is kept`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val dao = Racing(g.database.projectDao)
        val projects = ProjectRepository(dao, g.database.conversationDao, g.home, g.settingsRepository, g.workspace, g.io)
        val p = assertNotNull(projects.create("Garden"))
        val before = assertNotNull(g.database.projectDao.get(p.id)).updatedAt
        dao.onRead = { id -> dao.onRead = null; g.database.projectDao.upsert(g.database.projectDao.get(id)!!.copy(name = "Vegetable garden")) }

        projects.touch(p.id)
        dao.onRead?.let { it(p.id) }

        val row = assertNotNull(g.database.projectDao.get(p.id))
        assertEquals("Vegetable garden", row.name)
        assertTrue(row.updatedAt >= before, "${row.updatedAt} >= $before")
    }
}

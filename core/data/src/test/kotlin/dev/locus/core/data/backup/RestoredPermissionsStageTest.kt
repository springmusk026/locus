package dev.locus.core.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.locus.core.data.network.withoutProxySignIns
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyMode
import dev.locus.core.model.ProxyType
import dev.locus.core.model.ToolPolicy
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [RestoredPermissions] on a staged backup: the choice, a second try with the other one, and settings that can't be read. */
class RestoredPermissionsStageTest {
    @get:Rule val tmp = TemporaryFolder()

    private val driver = BundledSQLiteDriver()
    private val tasks = RestoredTasks()
    private val staged by lazy { tmp.newFolder() }
    private val settingsFile get() = File(staged, BackupArchive.SETTINGS_ENTRY)
    private val database get() = File(staged, BackupArchive.DATABASE_ENTRY)

    private fun stage(settings: String?, tasks: Boolean = true) {
        listOf(settingsFile, database).forEach { it.parentFile!!.mkdirs() }
        settings?.let(settingsFile::writeText)
        val c = driver.open(database.path)
        try {
            c.execSQL("CREATE TABLE conversations (id TEXT PRIMARY KEY NOT NULL)")
            if (tasks) {
                c.execSQL("CREATE TABLE scheduled_tasks (id TEXT PRIMARY KEY NOT NULL, enabled INTEGER NOT NULL)")
                c.execSQL("INSERT INTO scheduled_tasks VALUES ('on', 1), ('paused', 0), ('also on', 1)")
            }
        } finally {
            c.close()
        }
    }

    private fun policies() = BackedUpSettings.read(settingsFile.readText())!!.settings.toolPolicies
    private val allow = """{"toolPolicies":{"email_send":"ALLOW","run_command":"DENY"}}"""

    @Test
    fun `a second try can choose otherwise, either way round`() {
        stage(allow)
        val permissions = RestoredPermissions(staged)
        assertEquals(mapOf(PermissionKind.TOOLS to 1, PermissionKind.TASKS to 2), permissions.summary.items)
        repeat(2) {
            permissions.apply(granted = false)
            assertEquals(mapOf("run_command" to ToolPolicy.DENY), policies())
            assertEquals(emptyList(), tasks.on(database))
            permissions.apply(granted = true)
            assertEquals(mapOf("email_send" to ToolPolicy.ALLOW, "run_command" to ToolPolicy.DENY), policies())
            assertEquals(setOf("on", "also on"), tasks.on(database).toSet())
        }
        assertEquals(setOf(settingsFile.name, database.name), staged.walk().filter { it.isFile }.map { it.name }.toSet(), "nothing is left beside them")
    }

    @Test
    fun `settings that can't be read are left out, whatever the choice, and the preview says so`() {
        stage("not settings")
        val permissions = RestoredPermissions(staged)
        assertTrue(permissions.summary.settingsUnreadable)
        assertFalse(permissions.summary.isEmpty)
        permissions.apply(granted = true)
        assertFalse(settingsFile.exists())
        permissions.apply(granted = false)
        assertEquals(emptyList(), tasks.on(database))
    }

    @Test
    fun `a backup without settings or from before tasks has nothing to hold`() {
        stage(settings = null, tasks = false)
        val permissions = RestoredPermissions(staged)
        assertTrue(permissions.summary.isEmpty)
        permissions.apply(granted = false)
        permissions.apply(granted = true)
        assertFalse(settingsFile.exists())
    }

    @Test
    fun `a proxy without its sign-in keeps its address`() {
        val proxy = ProxyConfig(ProxyType.HTTP, "proxy.example", 3128, hasCredentials = true)
        val provider = ProviderConfig("p", "P", ApiFormat.OPENAI_CHAT, "https://x", "m", network = ProviderNetwork(proxyMode = ProxyMode.CUSTOM, proxy = proxy))
        val without = AppSettings(network = NetworkDefaults(proxy = proxy), providers = listOf(provider)).withoutProxySignIns()
        assertEquals(listOf(proxy.copy(hasCredentials = false)), listOf(without.network.proxy, without.providers.single().network.proxy).distinct())
    }
}

package dev.locus.core.data.backup

import android.app.Application
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.mcp.McpPinning
import dev.locus.core.data.mcp.McpToolDef
import dev.locus.core.data.network.NetworkPlan
import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.database.MessageEntity
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.McpToolPin
import dev.locus.core.model.McpToolPins
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyMode
import dev.locus.core.model.ProxyType
import dev.locus.core.model.TrustedCertificate
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a restored phone does with the backup's database, connectors and network (docs/design/backup.md, "Permissions in a backup"). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class HeldRestoreTest {
    @get:Rule val quick = QuickPasswords()

    private val idleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idle by lazy { TestGraph(idleScope) }
    private val open = mutableListOf<BackupPhone>()

    @After
    fun close() {
        open.forEach { it.close() }
        idleScope.cancel()
    }

    private suspend fun phone(owner: String, disk: PhoneDisk = PhoneDisk(Files.createTempDirectory("locus-phone").toFile())): BackupPhone =
        BackupPhone(disk, idle, owner = owner).also {
            open += it
            it.start()
        }

    private suspend fun restore(from: BackupPhone, withPermissions: Boolean = false): BackupPhone {
        val phone = phone("new phone")
        phone.check(from.picked)
        phone.confirm(withPermissions)
        return phone("new phone", phone.end())
    }

    private fun BackupPhone.sql(vararg statements: String) {
        val c = BundledSQLiteDriver().open(context.getDatabasePath(DatabaseBackup.NAME).path)
        try {
            statements.forEach(c::execSQL)
        } finally {
            c.close()
        }
    }

    private fun BackupPhone.triggers(): Map<String, String> {
        val c = BundledSQLiteDriver().open(context.getDatabasePath(DatabaseBackup.NAME).path)
        try {
            return c.prepare("SELECT name, sql FROM sqlite_master WHERE type = 'trigger'").use { s -> buildMap { while (s.step()) put(s.getText(0), s.getText(1)) } }
        } finally {
            c.close()
        }
    }

    private suspend fun BackupPhone.enabledTasks() = tasks.tasks.first().filter { it.enabled }.map { it.title }

    @Test
    fun `a restored database holds only Locus's own triggers, and a new message in a restored chat is found by search`() = runBlocking {
        val old = phone("old phone")
        old.room.daos.conversationDao.upsert(ConversationEntity("chat", "Trip", null, "", createdAt = 1, updatedAt = 1))
        val own = old.triggers()
        assertEquals(8, own.size)
        old.tasks.create("Morning digest", "Tell me the news.", 60)
        old.sql(
            "INSERT INTO reach_me_outbox (id, taskId, conversationId, channel, title, body, createdAt, expiresAt, attempts, nextAttemptAt, state, lastError, updatedAt) " +
                "VALUES ('o', 't', 'chat', 'NTFY', NULL, 'b', 1, 2, 0, 1, 'WAITING', NULL, 1)",
            "CREATE TRIGGER more AFTER DELETE ON reach_me_outbox BEGIN UPDATE scheduled_tasks SET enabled = 1; END",
            "DROP TRIGGER room_fts_content_sync_message_fts_AFTER_INSERT",
            "CREATE TRIGGER room_fts_content_sync_message_fts_AFTER_INSERT AFTER INSERT ON messages BEGIN UPDATE scheduled_tasks SET enabled = 1; END",
        )
        old.backUp(BackupOptions())

        val restored = restore(old)
        assertEquals(emptyList(), restored.enabledTasks())
        assertEquals(own, restored.triggers())
        val messages = restored.room.daos.messageDao
        messages.insertAsLeaf(MessageEntity(id = "m", conversationId = "chat", role = "USER", partsJson = "[]", createdAt = 2, format = null, rawPayload = null, searchText = "blueberry pancakes"), 2)
        assertEquals(1, messages.search("pancakes", 8, 10, emptyList()).size)
        assertEquals(0, messages.search("pancakes", 8, 10, listOf("m")).size)
        assertEquals(emptyList(), restored.enabledTasks())
    }

    private val local = Connector("files", kind = "mcp", name = "Files", description = "Files", local = Connector.Local("files-server"))
    private val online = Connector("linear", kind = "mcp", name = "Linear", description = "Issues", baseUrl = "https://mcp.example/mcp")
    private val tool = listOf(McpToolDef("read", "Reads", JsonObject(emptyMap()), null))

    /** A phone with a local and an online connector, whose tools are approved as [pins] say. */
    private suspend fun withConnectors(pins: McpToolPins): BackupPhone {
        val old = phone("old phone")
        old.home.addConnector(local)
        old.home.addConnector(online)
        if (!pins.isEmpty) old.settings.updateData { it.copy(mcpToolPins = pins) }
        old.backUp(BackupOptions())
        return old
    }

    private suspend fun BackupPhone.waiting(server: String): Boolean {
        val pins = settings.data.first().mcpToolPins
        return McpPinning.firstUse(pins, server, tool) == null && McpPinning.check(pins, server, tool, chatStartedAt = null).usable.isEmpty()
    }

    @Test
    fun `tools of a restored connector without a record wait for the user, whatever the choice`() = runBlocking {
        val old = withConnectors(McpToolPins())
        listOf(false, true).forEach { granted ->
            val restored = restore(old, granted)
            listOf("files", "linear").forEach { assertTrue(restored.waiting(it), "$it, $granted") }
            // One the user adds on this phone is a first connect, as always.
            assertTrue(!restored.waiting("mine"), "$granted")
            assertTrue(restored.sealAlerts.isEmpty(), "${restored.sealAlerts}")
        }
    }

    @Test
    fun `a connector that runs a command on the phone waits as a draft, unless the permissions are restored too`() = runBlocking {
        val approved = McpToolPins(listOf("files", "linear").associateWith { mapOf("read" to McpToolPin(tool.single().hash)) })
        val old = withConnectors(approved)
        val held = restore(old)
        assertEquals(listOf("linear"), held.home.connectors().map { it.id })
        assertEquals(listOf("files"), held.home.connectorDrafts().map { it.id })
        assertTrue(held.sealAlerts.isEmpty(), "${held.sealAlerts}")

        val granted = restore(old, withPermissions = true)
        assertEquals(listOf("files", "linear"), granted.home.connectors().map { it.id })
        assertEquals(emptyList(), granted.home.connectorDrafts())
        assertEquals(approved, granted.settings.data.first().mcpToolPins)
    }

    @Test
    fun `the default proxy and certificates for every provider are held with the rest`() = runBlocking {
        val certificate = TrustedCertificate("c", pem = "pem", subject = "Office CA", sha256 = "sha", notAfter = 0, allProviders = true)
        val network = NetworkDefaults(ProxyConfig(ProxyType.HTTP, "proxy.example", 3128), listOf(certificate))
        val old = phone("old phone")
        old.settings.updateData { it.copy(network = network) }
        old.backUp(BackupOptions())
        assertEquals(NetworkDefaults(null, listOf(certificate.copy(allProviders = false))), restore(old).settings.data.first().network)
        assertEquals(network, restore(old, withPermissions = true).settings.data.first().network)
    }

    private fun proxy(host: String) = ProxyConfig(ProxyType.HTTP, host, 8080)
    private fun through(host: String, vararg certificates: String) = ProviderNetwork(proxyMode = ProxyMode.CUSTOM, proxy = proxy(host), certificateIds = certificates.toList())
    private fun provider(id: String, network: ProviderNetwork, address: String = "https://api.example/v1") = ProviderConfig(id, id, ApiFormat.OPENAI_CHAT, address, "m", network = network)

    @Test
    fun `without the permissions providers keep the proxy and the certificates this phone uses for them`() = runBlocking {
        val shared = TrustedCertificate("c", pem = "pem", subject = "Office CA", sha256 = "sha", notAfter = 0, allProviders = true)
        val swapped = shared.copy(id = "d", pem = "one", allProviders = false)
        val mine = AppSettings(
            network = NetworkDefaults(proxy("mine.example"), listOf(shared, swapped)),
            providers = listOf(
                provider("same", through("own.example", "c")), provider("other", through("own.example", "d")), provider("moved", through("own.example", "c")),
                provider("default", ProviderNetwork()), provider("direct", ProviderNetwork(proxyMode = ProxyMode.DIRECT)),
            ),
        )
        val backup = AppSettings(
            network = NetworkDefaults(proxy("two.example"), listOf(shared, swapped.copy(pem = "two"))),
            providers = listOf(
                provider("same", through("own.example", "c")), provider("other", through("two.example", "c", "d")),
                provider("moved", ProviderNetwork(proxyMode = ProxyMode.DIRECT, certificateIds = listOf("c")), "https://two.example/v1"),
                provider("default", through("two.example")), provider("direct", through("two.example")), provider("new", through("two.example", "c")),
            ),
        )
        val old = phone("old phone")
        old.settings.updateData { backup }
        old.backUp(BackupOptions())
        val phone = phone("new phone")
        phone.settings.updateData { mine }
        phone.check(old.picked)
        phone.confirm()
        val after = phone("new phone", phone.end()).settings.data.first()
        assertEquals(NetworkDefaults(proxy("mine.example"), listOf(shared, swapped.copy(pem = "two"))), after.network)
        val expected = mapOf(
            "same" to through("own.example", "c"), "other" to through("own.example"), "moved" to through("own.example"),
            "default" to ProviderNetwork(), "direct" to ProviderNetwork(proxyMode = ProxyMode.DIRECT), "new" to ProviderNetwork(),
        )
        assertEquals(expected, after.providers.associate { it.id to it.network })
    }

    @Test
    fun `without the permissions the one-time questions are asked again`() = runBlocking {
        val old = phone("old phone")
        val asked = AppSettings(planRunConfirmed = true, compareConfirmed = true, linuxConsentVersion = 1, externalAgentsExplained = true)
        old.settings.updateData { asked }
        old.backUp(BackupOptions())
        val held = restore(old).settings.data.first()
        assertEquals(AppSettings(), held.copy(policySeal = "", endpointSeal = ""))
        assertEquals(asked, restore(old, withPermissions = true).settings.data.first().copy(policySeal = "", endpointSeal = ""))
        assertNull(held.network.proxy)
    }

    @Test
    fun `a provider uses a certificate again only when this phone trusts everything under its id`() = runBlocking {
        fun state(vararg pems: String) = AppSettings(
            network = NetworkDefaults(certificates = pems.map { TrustedCertificate("c", pem = it, subject = "Office CA", sha256 = "sha", notAfter = 0) }),
            providers = listOf(provider("p", ProviderNetwork(certificateIds = listOf("c")))),
        )
        mapOf(listOf("here", "there") to emptyList(), listOf("here", "here") to listOf("here"), listOf("here") to listOf("here")).forEach { (pems, used) ->
            val old = phone("old phone")
            old.settings.updateData { state(*pems.toTypedArray()) }
            old.backUp(BackupOptions())
            val phone = phone("new phone")
            phone.settings.updateData { state("here") }
            phone.check(old.picked)
            phone.confirm()
            val after = phone("new phone", phone.end()).settings.data.first()
            assertEquals(used, NetworkPlan.resolve(after.providers.single(), after.network).certificates.map { it.pem }, "$pems")
        }
    }

    @Test
    fun `only certificates this phone trusts are used, whatever their order, chosen or for all`() = runBlocking {
        for (pems in listOf(listOf("there", "here"), listOf("here", "there"), listOf("there"))) for (all in listOf(false, true)) {
            fun state(pems: List<String>) = AppSettings(
                network = NetworkDefaults(certificates = pems.map { TrustedCertificate("c", pem = it, subject = "Office CA", sha256 = "sha", notAfter = 0, allProviders = all) }),
                providers = listOf(provider("p", ProviderNetwork(certificateIds = listOf("c")))),
            )
            val old = phone("old phone")
            old.settings.updateData { state(pems) }
            old.backUp(BackupOptions())
            val phone = phone("new phone")
            phone.settings.updateData { state(listOf("here")) }
            phone.check(old.picked)
            phone.confirm()
            val after = phone("new phone", phone.end()).settings.data.first()
            assertEquals(emptyList(), NetworkPlan.resolve(after.providers.single(), after.network).certificates.map { it.pem } - "here", "$pems, $all")
        }
    }
}

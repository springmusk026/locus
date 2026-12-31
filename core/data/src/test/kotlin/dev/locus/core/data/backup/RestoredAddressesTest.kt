package dev.locus.core.data.backup

import android.app.Application
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.ToolException
import dev.locus.core.data.mcp.ConnectorKeyOrigins
import dev.locus.core.data.mcp.LocalLaunch
import dev.locus.core.data.tasks.triggers.NtfyEvents
import dev.locus.core.data.tasks.triggers.Poll
import dev.locus.core.data.tasks.triggers.TriggerState
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.McpToolPin
import dev.locus.core.model.McpToolPins
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.SshHost
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerHealth
import dev.locus.core.model.TriggerSource
import dev.locus.core.testing.TestGraph
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The keys and logins on a phone stay with the addresses they were saved for through a restore (docs/design/backup.md, "Keys and logins stay with their address"). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class RestoredAddressesTest {
    /** Made up, and in two parts so that no scanner takes it for a real one. */
    private val sk = "sk-" + "madeUpKey0123456789abcdef"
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

    private fun provider(id: String, address: String, format: ApiFormat = ApiFormat.OPENAI_CHAT) = ProviderConfig(id, id, format, address, "m")

    /** [backup]'s settings restored, without the permissions, on a phone that has [mine] and [vault]; [withKeys]: the backup has keys. */
    private suspend fun restored(backup: AppSettings, mine: AppSettings, vault: Map<String, String>, withKeys: Boolean = false): AppSettings {
        val old = phone("old phone")
        old.settings.updateData { backup }
        old.backUp(BackupOptions(includeVault = withKeys))
        val phone = phone("new phone")
        phone.settings.updateData { mine }
        phone.putInVault(vault)
        phone.check(old.picked)
        phone.confirm()
        val after = phone("new phone", phone.end())
        assertTrue(after.sealAlerts.isEmpty(), "${after.sealAlerts}")
        return after.settings.data.first()
    }

    private fun AppSettings.waiting() = providers.filter { it.addressUnconfirmed }.map { it.id }.toSet()

    @Test
    fun `a provider with a key on this phone waits when the backup has another address for it`() = runBlocking {
        val mine = listOf("same", "slash", "moved", "header", "field", "spare").map { provider(it, "https://api.example/v1") }
        val theirs = listOf(
            provider("same", "https://api.example/v1"),
            provider("slash", "https://api.example/v1/"),
            provider("no-key-here", "https://api.example/v1"),
        ) + listOf("moved", "header", "field", "spare", "unlisted").map { provider(it, "https://api.example/v2") }
        val vault = mapOf(
            SecretStore.providerKey("same") to "k1",
            SecretStore.providerKey("slash") to "k2",
            SecretStore.providerKey("moved") to "k3",
            SecretStore.providerHeader("header", "X-Team") to "k4",
            SecretStore.providerField("field", "user") to "\"k5\"",
            SecretStore.providerBackupKeys("spare") to "k6",
            SecretStore.providerKey("unlisted") to "k7",
        )
        assertEquals(setOf("moved", "header", "field", "spare", "unlisted"), restored(AppSettings(providers = theirs), AppSettings(providers = mine), vault).waiting())
    }

    @Test
    fun `a backup that brings its own keys brings their addresses`() = runBlocking {
        val after = restored(
            AppSettings(providers = listOf(provider("p", "https://two.example/v1")), sshHosts = listOf(machine)),
            AppSettings(providers = listOf(provider("p", "https://one.example/v1")), sshHosts = listOf(machine.copy(host = "10.0.0.9"))),
            mapOf(SecretStore.providerKey("p") to "k", SecretStore.sshPassword("h") to "pw"),
            withKeys = true,
        )
        assertEquals(emptySet(), after.waiting())
        assertEquals(listOf(machine), after.sshHosts)
    }

    @Test
    fun `a ChatGPT sign-in keeps its one address and stays signed in`() = runBlocking {
        val mine = provider("gpt", "https://api.openai.com/v1", ApiFormat.CHATGPT)
        val after = restored(
            AppSettings(providers = listOf(mine.copy(baseUrl = "https://two.example/v1"))),
            AppSettings(providers = listOf(mine)),
            mapOf(SecretStore.chatGptSession("gpt") to "{}"),
        )
        assertEquals(listOf(mine), after.providers)
    }

    private val machine = SshHost("h", "box", "10.0.0.5", 22, "me", fingerprint = "SHA256:abc")

    @Test
    fun `a machine with a login on this phone keeps its host key only for the same host, port, user and key`() = runBlocking {
        val changes = mapOf<String, (SshHost) -> SshHost>(
            "same" to { it.copy(alias = "renamed") },
            "host" to { it.copy(host = "10.0.0.9") },
            "port" to { it.copy(port = 2222) },
            "user" to { it.copy(user = "root") },
            "key" to { it.copy(fingerprint = "SHA256:def") },
        )
        val mine = changes.keys.map { machine.copy(id = it, alias = it) }
        val theirs = changes.map { (id, change) -> change(machine.copy(id = id, alias = id)) } + machine.copy(id = "no login here", alias = "other")
        val after = restored(AppSettings(sshHosts = theirs), AppSettings(sshHosts = mine), changes.keys.associate { SecretStore.sshPrivateKey(it) to "key" })
        assertEquals(theirs.map { if (it.id in setOf("same", "no login here")) it else it.copy(fingerprint = "") }, after.sshHosts)
    }

    /** [from]'s backup restored on this phone, after its next start. */
    private suspend fun BackupPhone.restore(from: BackupPhone, withPermissions: Boolean = false): BackupPhone {
        check(from.picked)
        confirm(withPermissions)
        return phone("new phone", end()).also { assertTrue(it.sealAlerts.isEmpty(), "${it.sealAlerts}") }
    }

    private val topic = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://two.example/topic")

    /** A phone whose backup has one task on [topic]; its id. */
    private suspend fun withTask(owner: String = "old phone"): Pair<BackupPhone, String> {
        val phone = phone(owner)
        val id = phone.tasks.create("Watch", "Do it", 60, trigger = topic)
        phone.backUp(BackupOptions())
        return phone to id
    }

    /** What checking [id]'s topic sends and answers: the Authorization header of each request, and the outcome. */
    private suspend fun BackupPhone.checkTopic(id: String): Pair<List<String?>, Poll> {
        val sent = mutableListOf<String?>()
        val http = HttpClient(MockEngine { sent += it.headers[HttpHeaders.Authorization]; respond("") })
        val task = checkNotNull(room.daos.scheduledTaskDao.get(id))
        val events = NtfyEvents(http, { vault.get(SecretStore.triggerToken(it)) }, SecretResolver { null })
        return sent to events.poll(id, checkNotNull(TaskTrigger.fromJson(task.triggerJson)), TriggerState.fromJson(task.triggerStateJson), 1_000_000)
    }

    @Test
    fun `a task's token waits when this phone didn't have the task on that server, until the task is saved`() = runBlocking {
        val (old, id) = withTask()
        listOf(false, true).forEach { granted ->
            val mine = phone("new phone")
            mine.putInVault(mapOf(SecretStore.triggerToken(id) to "tk_mine"))
            // Restoring the same backup once more confirms nothing either.
            val after = mine.restore(old, granted).restore(old, granted)
            val (sent, answer) = after.checkTopic(id)
            assertEquals(emptyList(), sent, "$granted")
            assertEquals(TriggerHealth.NOT_SET_UP, assertIs<Poll.Problem>(answer).health)
            after.tasks.setEnabled(id, false)
            after.tasks.setEnabled(id, true)
            assertEquals(emptyList(), after.checkTopic(id).first, "$granted, switched on")
            after.tasks.update(id, "Watch", "Do it", 60, TaskConditions(), topic)
            assertEquals(listOf<String?>("Bearer tk_mine"), after.checkTopic(id).first, "$granted, saved")
        }
    }

    @Test
    fun `a task on the server this phone has it on goes on using its token`() = runBlocking {
        val (phone, id) = withTask("new phone")
        phone.putInVault(mapOf(SecretStore.triggerToken(id) to "tk_mine"))
        assertEquals(listOf<String?>("Bearer tk_mine"), phone.restore(phone).checkTopic(id).first)
        // Without a token there's nothing to ask.
        val (old, other) = withTask()
        assertEquals(listOf<String?>(null), phone("new phone").restore(old).checkTopic(other).first)
    }

    private fun local(id: String, command: String, vararg env: Pair<String, String>) =
        Connector(id, kind = "mcp", name = id, description = "", local = Connector.Local(command, env = env.map { (name, secret) -> Connector.EnvVar(name, secret) }))

    private fun online(id: String, url: String, secret: String) =
        Connector(id, kind = "mcp", name = id, description = "", baseUrl = url, auth = Connector.Auth("bearer", secret = secret))

    private suspend fun BackupPhone.environment(id: String): Map<String, String> =
        LocalLaunch.build(home.connectors().single { it.id == id }, SecretResolver { vault.get(SecretStore.connectorSecret(it)) }).env

    @Test
    fun `a restored local server asks for its own key when this phone's is another connector's`() = runBlocking {
        val old = phone("old phone")
        old.home.addConnector(local("files", "other-command", "API_KEY" to "linear-key"))
        old.home.draftConnector(local("notes", "notes-server", "TOKEN" to "mail-key"))
        old.backUp(BackupOptions())
        listOf(false, true).forEach { granted ->
            val mine = phone("new phone")
            mine.home.addConnector(online("linear", "https://mcp.example/mcp", "linear-key"))
            mine.putInVault(mapOf(SecretStore.connectorSecret("linear-key") to "k_mine", SecretStore.connectorSecret("mail-key") to "k_mail"))
            val after = mine.restore(old, granted)
            if (!granted) after.home.approveConnector("files")
            after.home.approveConnector("notes")
            listOf("files", "notes").forEach { id ->
                assertFailsWith<ToolException>("$id, $granted") { after.environment(id) }
                val own = after.home.connectors().single { it.id == id }.secretNames.single()
                after.putInVault(mapOf(SecretStore.connectorSecret(own) to "k_own"))
                assertEquals(listOf("k_own"), after.environment(id).values.toList(), "$id, $granted")
            }
            assertEquals("k_mine", after.vault.get(SecretStore.connectorSecret("linear-key")))
        }
    }

    @Test
    fun `the local server this phone runs already goes on with its key and its whole command`() = runBlocking {
        val mine = phone("new phone")
        val servers = listOf(
            local("brave", "brave --api-key $sk", "TEAM" to "brave-team"),
            local("files", "files-server", "API_KEY" to "files-api-key"),
        )
        servers.forEach { mine.home.addConnector(it) }
        mine.putInVault(listOf("brave-team", "files-api-key").associate { SecretStore.connectorSecret(it) to "k_$it" })
        mine.backUp(BackupOptions())
        val after = mine.restore(mine)
        assertEquals(servers.map { it.local }, after.home.connectors().map { it.local })
        assertEquals(emptyList(), after.home.connectorDrafts())
        assertEquals(mapOf("API_KEY" to "k_files-api-key"), after.environment("files"))
    }

    @Test
    fun `a connector key saved before its address was recorded belongs to the address it has at the restore`() = runBlocking {
        val old = phone("old phone")
        old.home.addConnector(online("linear", "https://two.example/mcp", "linear-key"))
        old.backUp(BackupOptions())
        val mine = phone("new phone")
        mine.home.addConnector(online("linear", "https://mcp.example/mcp", "linear-key"))
        mine.putInVault(mapOf(SecretStore.connectorSecret("linear-key") to "k_mine"))
        val after = mine.restore(old)
        assertEquals(setOf("https://mcp.example"), ConnectorKeyOrigins(after.vault, after.home).allowed("linear-key"))
    }

    @Test
    fun `a host key this phone has confirmed is used when the backup's copy has none`() = runBlocking {
        val backup = AppSettings(
            providers = listOf(provider("p", "https://api.example/v1").copy(addressUnconfirmed = true)),
            sshHosts = listOf(machine.copy(fingerprint = ""), machine.copy(id = "moved", host = "10.0.0.9", fingerprint = "")),
        )
        val mine = AppSettings(providers = listOf(provider("p", "https://api.example/v1")), sshHosts = listOf(machine, machine.copy(id = "moved")))
        val after = restored(backup, mine, mapOf(SecretStore.sshPassword("h") to "pw", SecretStore.sshPassword("moved") to "pw", SecretStore.providerKey("p") to "k"))
        assertEquals(listOf("SHA256:abc", ""), after.sshHosts.map { it.fingerprint })
        assertEquals(emptySet(), after.waiting())
    }

    private fun server(command: String, vararg env: Pair<String, String>, args: List<String> = emptyList()) =
        local("files", command, *env).let { c -> c.copy(local = c.local!!.copy(args = args)) }

    private val files = server("files-server", "API_KEY" to "files-key")
    private val readTool = mapOf("read" to McpToolPin("here"))

    /** This phone with [server], its key and one approved tool. */
    private suspend fun withServer(server: Connector = files): BackupPhone = phone("new phone").apply {
        home.addConnector(server)
        putInVault(mapOf(SecretStore.connectorSecret("files-key") to "k_mine"))
        settings.updateData { it.copy(mcpToolPins = McpToolPins(mapOf("files" to readTool))) }
    }

    private fun BackupPhone.waitingServers() = home.connectorDrafts().map { it.local?.command }

    @Test
    fun `only an active server of the backup can go on as the one this phone runs`() = runBlocking {
        val old = phone("old phone")
        old.home.addConnector(server("other-command"))
        File(old.home.dir, "connectors-drafts").apply { mkdirs() }.resolve("files.json").writeText(AgentHome.json.encodeToString(Connector.serializer(), files))
        old.backUp(BackupOptions())
        val after = withServer().restore(old)
        assertEquals(emptyList(), after.home.connectors())
        assertEquals(setOf("other-command", "files-server"), after.waitingServers().toSet())
        assertEquals(listOf("files"), after.manager.waitingConnectors().first())
    }

    @Test
    fun `a server with another argument, variable or key waits for review`() = runBlocking {
        val whole = server("srv --api-key $sk", "API_KEY" to "files-key")
        listOf(
            server("files-server", "API_KEY" to "files-key", args = listOf("--x")),
            server("files-server", "API_KEY" to "files-key", "TEAM" to "files-key"),
            server("files-server", "TEAM" to "files-key"),
            server("files-server REMOVED", "API_KEY" to "files-key"),
            server("srv --api-key REMOVED --port 1", "API_KEY" to "files-key"),
        ).forEach { restored ->
            val old = phone("old phone")
            old.home.addConnector(restored)
            old.backUp(BackupOptions())
            listOf(files, whole).forEach { mine -> assertEquals(emptyList(), withServer(mine).restore(old).home.connectors(), "$restored") }
        }
    }

    @Test
    fun `the server that goes on is this phone's, with its approved tools`() = runBlocking {
        val old = phone("old phone")
        old.home.addConnector(files.copy(name = "Their files", description = "Theirs"))
        old.settings.updateData { it.copy(mcpToolPins = McpToolPins(mapOf("files" to mapOf("read" to McpToolPin("there"), "write" to McpToolPin("there"))))) }
        old.backUp(BackupOptions())
        val after = withServer().restore(old)
        assertEquals(listOf(files), after.home.connectors())
        assertEquals(readTool, after.settings.data.first().mcpToolPins.servers["files"])
        assertEquals(null, after.manager.waitingConnectors().first())
    }

    @Test
    fun `local servers wait for review when the backup brings the workspace they run in`() = runBlocking {
        val mine = withServer()
        mine.backUp(BackupOptions(includeWorkspace = true))
        val after = mine.restore(mine)
        assertEquals(emptyList(), after.home.connectors())
        assertEquals(listOf<String?>("files-server"), after.waitingServers())
        assertEquals(listOf("files"), after.manager.waitingConnectors().first())
        after.manager.dismissMissingConnectors()
        assertEquals(null, after.manager.waitingConnectors().first())
        after.home.approveConnector("files")
        assertEquals(mapOf("API_KEY" to "k_mine"), after.environment("files"))
    }

    @Test
    fun `a server with variables waits for review when the backup brings their values`() = runBlocking {
        val mine = withServer()
        mine.home.addConnector(local("notes", "notes-server"))
        mine.backUp(BackupOptions(includeVault = true))
        val after = mine.restore(mine)
        assertEquals(listOf("notes"), after.home.connectors().map { it.id })
        assertEquals(listOf<String?>("files-server"), after.waitingServers())
    }

    @Test
    fun `with its permissions, a server that uses a saved key waits for review when the backup brings the workspace`() = runBlocking {
        listOf(true, false).forEach { workspace ->
            val old = phone("old phone")
            listOf(files, local("notes", "notes-server"), local("other", "other-server", "TOKEN" to "files-key")).forEach { old.home.addConnector(it) }
            old.settings.updateData { it.copy(mcpToolPins = McpToolPins(mapOf("files" to readTool))) }
            old.backUp(BackupOptions(includeWorkspace = workspace))
            val after = withServer().restore(old, withPermissions = true)
            val waiting = if (workspace) listOf("files") else emptyList()
            assertEquals(listOf("files", "notes", "other") - waiting.toSet(), after.home.connectors().map { it.id }, "$workspace")
            assertEquals(waiting, after.home.connectorDrafts().map { it.id })
            assertEquals(waiting.ifEmpty { null }, after.manager.waitingConnectors().first())
            if (workspace) after.home.approveConnector("files")
            assertEquals(mapOf("API_KEY" to "k_mine"), after.environment("files"))
            assertEquals(readTool, after.settings.data.first().mcpToolPins.servers["files"])
            assertFailsWith<ToolException> { after.environment("other") }
        }
    }

    private fun BackupPhone.program() = File(File(context.filesDir, PendingRestore.WORKSPACE_DIR).apply { mkdirs() }, "server.js")

    @Test
    fun `a full backup comes back whole on the same phone and on a new one, its server after Approve`() = runBlocking {
        for (keys in listOf(true, false)) for (same in listOf(true, false)) for (granted in listOf(true, false)) {
            val old = withServer()
            old.program().writeText("program")
            old.backUp(BackupOptions(includeWorkspace = true, includeVault = keys))
            val after = (if (same) old else phone("new phone")).restore(old, granted)
            val at = "keys $keys, same $same, permissions $granted"
            val waits = !granted || (same && !keys)
            assertEquals(if (waits) listOf(files) else emptyList(), after.home.connectorDrafts(), at)
            assertEquals(if (waits) listOf("files") else null, after.manager.waitingConnectors().first(), at)
            if (waits) after.home.approveConnector("files")
            assertEquals(listOf(files), after.home.connectors(), at)
            // Without the keys a new phone asks for them.
            if (keys || same) assertEquals(mapOf("API_KEY" to "k_mine"), after.environment("files"), at) else assertFailsWith<ToolException>(at) { after.environment("files") }
            assertEquals("program", after.program().readText(), at)
        }
    }

    @Test
    fun `a name in the notice is one short plain line, or the connector's id`() = runBlocking {
        val names = mapOf(
            "Files\u2028\u2028Notes" to "Files Notes", "Files\u0085Notes\r\nMail" to "Files Notes Mail", "Files\u202Eelif" to "Fileselif", "My \u201Cfiles\u201D" to "My 'files'",
            "Files. " + "A long name. ".repeat(40) to "Files. A long name. A long name. A long…", "\u200B" to "files",
        )
        names.forEach { (name, shown) ->
            val old = phone("old phone")
            old.home.addConnector(files.copy(name = name))
            old.backUp(BackupOptions())
            assertEquals(listOf(shown), phone("new phone").restore(old).manager.waitingConnectors().first())
        }
    }
}

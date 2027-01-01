package dev.locus.core.data.backup

import android.app.Application
import dev.locus.core.data.network.ProviderHttpClients
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyType
import dev.locus.core.model.RememberedApproval
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.TestGraph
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
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a backup allows without asking, restored on another phone: held unless the user asks for it (docs/design/backup.md, "Permissions in a backup"). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class RestoredPermissionsTest {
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

    /** A phone with permissions, a restriction, a task that is on and one that is off, and its backup without keys. */
    private suspend fun backedUp(change: (AppSettings) -> AppSettings = { it }): BackupPhone {
        val phone = phone("old phone")
        phone.settings.updateData {
            change(
                it.copy(
                    customInstructions = "Answer briefly.",
                    toolPolicies = mapOf("email_send" to ToolPolicy.ALLOW, "run_command" to ToolPolicy.DENY, "write_file" to ToolPolicy.ASK),
                    rememberedApprovals = listOf(RememberedApproval("r1", "run_command", ApprovalScopeKind.COMMAND, "git status")),
                    reviewerMode = ReviewerMode.REVIEW_ASKS,
                    automationEnabled = true,
                    automationCallers = mapOf("one.app" to true, "other.app" to false),
                ),
            )
        }
        phone.tasks.create("Morning digest", "Tell me the news.", 60)
        phone.tasks.setEnabled(phone.tasks.create("Paused", "Not now.", 60), false)
        phone.backUp(BackupOptions())
        return phone
    }

    private suspend fun BackupPhone.enabledTasks() = tasks.tasks.first().filter { it.enabled }.map { it.title }

    @Test
    fun `a restore brings the restrictions, and holds what the backup allows without asking`() = runBlocking {
        val backup = backedUp()
        val phone = phone("new phone")
        phone.check(backup.picked)
        phone.confirm()
        val restored = phone("new phone", phone.end())

        val s = restored.settings.data.first()
        assertEquals("Answer briefly.", s.customInstructions)
        assertEquals(mapOf("run_command" to ToolPolicy.DENY, "write_file" to ToolPolicy.ASK), s.toolPolicies)
        assertEquals(emptyList(), s.rememberedApprovals)
        assertEquals(ReviewerMode.OFF, s.reviewerMode)
        assertFalse(s.automationEnabled)
        assertEquals(mapOf("other.app" to false), s.automationCallers)
        assertEquals(emptyList(), restored.enabledTasks())
        assertEquals(2, restored.tasks.tasks.first().size)
        assertTrue(restored.sealAlerts.isEmpty(), "${restored.sealAlerts}")
    }

    @Test
    fun `a proxy's password on the phone isn't there for the proxy of a restored backup`() = runBlocking {
        val backup = backedUp { it.copy(network = NetworkDefaults(proxy = ProxyConfig(ProxyType.HTTP, "other.example", 8080, hasCredentials = true))) }
        val phone = phone("new phone")
        val mine = ProxyConfig(ProxyType.HTTP, "proxy.example", 3128, hasCredentials = true)
        phone.settings.updateData { it.copy(network = NetworkDefaults(proxy = mine)) }
        phone.putInVault(mapOf(SecretStore.proxyCredentials(SecretStore.DEFAULT_PROXY_SCOPE) to ProviderHttpClients.writeProxyCredentials("alice", "proxy-password")))
        assertFalse(phone.check(backup.picked).proxySignInsLeftOut)
        phone.confirm(withPermissions = true)
        val restored = phone("new phone", phone.end())

        assertEquals("other.example", restored.settings.data.first().network.proxy?.host)
        assertEquals(emptyMap(), restored.vault.entries("proxy:*default").filterKeys { "other.example" in it || it == "proxy:*default" })
    }

    @Test
    fun `Auto in a backup is named as what it is`() {
        assertEquals(mapOf(PermissionKind.AUTO to 1), BackupPermissions.of(dev.locus.core.model.AppSettings(reviewerMode = dev.locus.core.model.ReviewerMode.AUTO)))
    }

    @Test
    fun `with the switch on, what the backup allows comes back as it was`() = runBlocking {
        val backup = backedUp()
        val old = backup.settings.data.first()
        val phone = phone("new phone")
        val said = phone.check(backup.picked).permissions
        assertEquals(
            mapOf(PermissionKind.TOOLS to 1, PermissionKind.APPROVALS to 1, PermissionKind.REVIEWER to 1, PermissionKind.TASKS to 1, PermissionKind.AUTOMATION to 1),
            said.items,
        )
        assertFalse(said.unknown || said.settingsUnreadable)
        phone.confirm(withPermissions = true)
        val restored = phone("new phone", phone.end())

        val s = restored.settings.data.first()
        assertEquals(BackupPermissions.of(old), BackupPermissions.of(s))
        assertEquals(old.copy(policySeal = s.policySeal, endpointSeal = s.endpointSeal), s)
        assertEquals(listOf("Morning digest"), restored.enabledTasks())
        assertTrue(restored.sealAlerts.isEmpty(), "${restored.sealAlerts}")
    }

    @Test
    fun `a backup with nothing of the kind has nothing to say`() = runBlocking {
        val old = phone("old phone")
        old.settings.updateData { it.copy(toolPolicies = mapOf("run_command" to ToolPolicy.DENY)) }
        old.tasks.setEnabled(old.tasks.create("Paused", "Not now.", 60), false)
        old.backUp(BackupOptions())
        assertTrue(phone("new phone").check(old.picked).permissions.isEmpty)
    }
}

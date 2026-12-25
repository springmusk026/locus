package dev.locus.core.data.repository

import dev.locus.core.data.network.NetworkSettingsRepository
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultUnavailableException
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderDraft
import dev.locus.core.model.ProviderDraftApi
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyType
import dev.locus.core.model.SshHost
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.TestVault
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Saves that write settings and a secret, with the vault closed: all of it or nothing. */
class ClosedVaultSavesTest {
    private val vault = TestVault()
    private val provider = ProviderConfig("p", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.test/v1", "gpt")

    private fun TestScope.graph() = TestGraph(backgroundScope, vault = vault)

    @Test
    fun `a provider with a key isn't half saved, and saves once the vault opens`() = runTest {
        val g = graph()
        assertFailsWith<VaultUnavailableException> { g.settingsRepository.saveProvider(provider, "fake-key") }
        assertTrue(g.settingsRepository.current().providers.isEmpty())
        vault.setOpen(true)
        g.settingsRepository.saveProvider(provider, "fake-key")
        assertEquals("fake-key", g.secrets.get(SecretStore.providerKey("p")))
    }

    @Test
    fun `a provider with nothing secret to write saves with the vault closed`() = runTest {
        val g = graph()
        g.settingsRepository.saveProvider(ProviderConfig("d", "On this phone", ApiFormat.ON_DEVICE, "", "m", requiresKey = false), null)
        assertEquals(listOf("d"), g.settingsRepository.current().providers.map { it.id })
    }

    @Test
    fun `a draft stays for review when its key can't be saved`() = runTest {
        val g = graph()
        g.settingsRepository.addProviderDraft(ProviderDraft("d", "Relay", ProviderDraftApi.entries.first(), "https://relay.test/v1"))
        assertFailsWith<VaultUnavailableException> { g.settingsRepository.approveProviderDraft("d", provider, "fake-key") }
        val s = g.settingsRepository.current()
        assertEquals(listOf("d"), s.providerDrafts.map { it.id })
        assertTrue(s.providers.isEmpty())
    }

    @Test
    fun `removing a provider or a machine keeps both parts, or removes both`() = runTest {
        val g = graph()
        vault.setOpen(true)
        g.settingsRepository.saveProvider(provider, "fake-key")
        g.settingsRepository.saveSshHost(SshHost("h", "box", "10.0.0.5", 22, "me", fingerprint = "SHA256:abc"), "pw", null, null)
        vault.setOpen(false)
        assertFailsWith<VaultUnavailableException> { g.settingsRepository.deleteProvider("p") }
        assertFailsWith<VaultUnavailableException> { g.settingsRepository.deleteSshHost("h") }
        assertEquals(1, g.settingsRepository.current().providers.size)
        assertEquals(1, g.settingsRepository.current().sshHosts.size)
    }

    @Test
    fun `an SSH machine with a password isn't half saved`() = runTest {
        val g = graph()
        assertFailsWith<VaultUnavailableException> {
            g.settingsRepository.saveSshHost(SshHost("h", "box", "10.0.0.5", 22, "me", fingerprint = "SHA256:abc"), "pw", null, null)
        }
        assertTrue(g.settingsRepository.current().sshHosts.isEmpty())
    }

    @Test
    fun `the default proxy saves with its sign-in or not at all, and one without a sign-in needs no vault`() = runTest {
        val g = graph()
        val network = NetworkSettingsRepository(g.context, g.settingsStore, g.secrets)
        val key = SecretStore.proxyCredentials(SecretStore.DEFAULT_PROXY_SCOPE)
        val plain = ProxyConfig(ProxyType.HTTP, "proxy.corp", 3128)
        network.setDefaultProxy(plain, null)
        assertEquals(plain, network.defaults.first().proxy)
        val signedIn = plain.copy(port = 3129, hasCredentials = true)
        assertFailsWith<VaultUnavailableException> { network.setDefaultProxy(signedIn, "alice" to "fake-pw") }
        assertEquals(plain, network.defaults.first().proxy)

        vault.setOpen(true)
        network.setDefaultProxy(signedIn, "alice" to "fake-pw")
        vault.setOpen(false)
        // Turning it off removes the saved sign-in too.
        assertFailsWith<VaultUnavailableException> { network.setDefaultProxy(null, null) }
        assertEquals(signedIn, network.defaults.first().proxy)
        vault.setOpen(true)
        network.setDefaultProxy(null, null)
        assertNull(network.defaults.first().proxy)
        assertNull(g.secrets.get(key))
    }

    @Test
    fun `a scheduled task is edited with the vault closed, and a new token changes nothing until it opens`() = runTest {
        val g = graph()
        vault.setOpen(true)
        val scheduled = g.tasks.create("Digest", "Tell me.", 60)
        val topic = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.example/alerts")
        val watched = g.tasks.create("Alerts", "Tell me.", 60, trigger = topic, token = "tk_first")
        vault.setOpen(false)
        // The task sheet sends "" for a task with no topic.
        assertTrue(g.tasks.update(scheduled, "Morning digest", "Tell me.", 60, TaskConditions(), token = ""))
        assertEquals("Morning digest", g.tasks.get(scheduled)!!.title)
        assertFailsWith<VaultUnavailableException> { g.tasks.update(watched, "Renamed", "Tell me.", 60, TaskConditions(), topic, token = "tk_second") }
        assertEquals("Alerts", g.tasks.get(watched)!!.title)
    }

    @Test
    fun `a task's saved token stays with its server`() = runTest {
        val g = graph()
        vault.setOpen(true)
        val topic = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.example/alerts")
        val id = g.tasks.create("Alerts", "Tell me.", 60, trigger = topic, token = "tk_first")
        suspend fun edit(trigger: TaskTrigger) = g.tasks.update(id, "Alerts", "Tell me.", 60, TaskConditions(), trigger, token = null)
        // Another topic on the same server, or another filter: kept.
        edit(topic.copy(topicUrl = "https://ntfy.example/backups", contains = "failed"))
        assertEquals("tk_first", g.secrets.get(SecretStore.triggerToken(id)))
        edit(topic.copy(topicUrl = "https://ntfy.other.example/alerts"))
        assertNull(g.secrets.get(SecretStore.triggerToken(id)))
    }
}

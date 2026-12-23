package dev.locus.feature.settings

import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.integrations.Integration
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.data.updates.UpdateAvailability
import dev.locus.core.data.updates.UpdateInfo
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupUse
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.ModelRef
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyMode
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.SshHost
import dev.locus.core.model.TelegramRemoteSettings
import dev.locus.core.model.VoiceSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The privacy map is built from the real configuration (docs/design/privacy-map.md). */
class PrivacyMapTest {

    private val now = 1_000_000L
    private val anthropic = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude")
    private val ollama = ProviderConfig("o", "Ollama", ApiFormat.OPENAI_CHAT, "http://192.168.1.20:11434/v1", "qwen", requiresKey = false)
    private val phone = ProviderConfig("p", "On this phone", ApiFormat.ON_DEVICE, "", "gemma")

    private fun map(
        settings: AppSettings = AppSettings(),
        keys: Set<String> = emptySet(),
        extras: PrivacyExtras = PrivacyExtras(),
        updates: UpdateInfo? = null,
    ) = privacyMap(settings, { i: Integration -> i.id in keys }, extras, updates, now)

    @Test
    fun `nothing configured leaves every list empty and web search off`() {
        val m = map()
        assertTrue(m.providers.isEmpty())
        assertTrue(m.services.isEmpty())
        assertTrue(m.channels.isEmpty())
        assertTrue(m.machines.isEmpty())
        assertNull(m.search)
        assertFalse(m.pageReader)
        assertFalse(m.reviewer)
        assertFalse(m.catalog)
        assertEquals(HelperDestination.Automatic, m.helper)
        assertNull(m.updates)
    }

    @Test
    fun `each provider shows the host its requests go to, the default first, and a phone model none`() {
        val s = AppSettings(providers = listOf(ollama, anthropic, phone), defaultProviderId = "a")
        val m = map(s)
        assertEquals(listOf("a", "o", "p"), m.providers.map { it.config.id })
        assertEquals("api.anthropic.com", m.providers[0].host)
        assertTrue(m.providers[0].isDefault)
        assertEquals("192.168.1.20:11434", m.providers[1].host)
        assertNull(m.providers[2].host)
    }

    @Test
    fun `an own voice shows its provider only while it's on and can speak`() {
        val voice = OwnVoice(on = true, providerId = "o", model = "kokoro")
        fun shown(own: OwnVoice) = map(AppSettings(providers = listOf(anthropic, ollama), defaultProviderId = "a", voice = VoiceSettings(own = own))).voice?.id
        assertEquals("o", shown(voice))
        assertNull(shown(voice.copy(on = false)))
        assertNull(shown(voice.copy(model = "")))
        assertNull(shown(voice.copy(providerId = "a")))
        assertNull(shown(voice.copy(providerId = "gone")))
    }

    @Test
    fun `providers whose balance Usage & limits reads say so`() {
        val openRouter = ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "x")
        val balance = map(AppSettings(providers = listOf(anthropic, openRouter, ollama, phone))).providers.associate { it.config.id to it.balance }
        assertEquals(mapOf("a" to false, "r" to true, "o" to false, "p" to false), balance)
    }

    @Test
    fun `a provider's proxy follows its own mode`() {
        val custom = anthropic.copy(id = "c", network = ProviderNetwork(proxyMode = ProxyMode.CUSTOM, proxy = ProxyConfig(host = "own.lan", port = 8080)))
        val direct = anthropic.copy(id = "d", network = ProviderNetwork(proxyMode = ProxyMode.DIRECT))
        val s = AppSettings(
            providers = listOf(anthropic, custom, direct, phone),
            network = NetworkDefaults(proxy = ProxyConfig(host = "proxy.corp", port = 3128)),
        )
        val proxies = map(s).providers.associate { it.config.id to it.proxy }
        assertEquals("proxy.corp:3128", proxies["a"])
        assertEquals("own.lan:8080", proxies["c"])
        assertNull(proxies["d"])
        assertNull(proxies["p"]) // nothing leaves, so nothing goes through a proxy
    }

    @Test
    fun `the helper, backup models, reviewer and catalogue come from the settings`() {
        val s = AppSettings(
            providers = listOf(anthropic, ollama),
            helperProviderId = "o",
            fallbackModels = listOf(ModelRef("a", "claude")),
            reviewerMode = ReviewerMode.REVIEW_ASKS,
            modelCatalog = true,
        )
        val m = map(s)
        assertEquals(HelperDestination.Provider("Ollama", "192.168.1.20:11434"), m.helper)
        assertTrue(m.providers.first { it.config.id == "o" }.helper)
        assertTrue(m.providers.first { it.config.id == "a" }.fallback)
        assertTrue(m.reviewer)
        assertTrue(m.catalog)
        assertEquals(HelperDestination.ChatModel, map(AppSettings(helperAutomatic = false)).helper)
    }

    @Test
    fun `a backup provider counts the projects and chats that turned backups off or keep them to one provider`() {
        val s = AppSettings(
            providers = listOf(anthropic, ollama),
            fallbackModels = listOf(ModelRef("o", "qwen")),
            projectBackupUse = mapOf("p1" to BackupUse.NONE, "p2" to BackupUse.NONE, "p3" to BackupUse.SAME_PROVIDER),
            chatBackupUse = mapOf("c1" to BackupUse.NONE),
        )
        val byId = map(s).providers.associateBy { it.config.id }
        assertEquals(BackupScopes(offProjects = 2, offChats = 1, sameProjects = 1), byId.getValue("o").backupScopes)
        // Not a backup: nothing to say.
        assertTrue(byId.getValue("a").backupScopes.isEmpty)
        // No project or chat narrows the list: the backup line stays as it was.
        assertTrue(map(s.copy(projectBackupUse = emptyMap(), chatBackupUse = emptyMap())).providers.first { it.config.id == "o" }.backupScopes.isEmpty)
    }

    @Test
    fun `web search names the service the tool really uses, the first with a key`() {
        val m = map(keys = setOf("brave", "exa"))
        assertEquals(Integrations.brave, m.search)
        assertFalse(m.pageReader)
        assertTrue(map(keys = setOf("firecrawl")).pageReader)
    }

    @Test
    fun `services list built-ins with keys and every connector, channels apart`() {
        val connectors = listOf(
            Connector(id = "ha", kind = "mcp", name = "Home Assistant", description = "", baseUrl = "https://ha.home.arpa:8123/mcp"),
            Connector(id = "fs", kind = "mcp", name = "Files", description = "", local = Connector.Local(command = "npx server")),
        )
        val m = map(keys = setOf("github", "telegram", "firecrawl"), extras = PrivacyExtras(connectors = connectors))
        assertEquals(listOf("github", "fs", "ha"), m.services.map { it.id })
        assertEquals("api.github.com", m.services[0].host)
        assertEquals(ServiceDestination.Kind.LocalConnector, m.services[1].kind)
        assertEquals("ha.home.arpa:8123", m.services[2].host)
        assertEquals(listOf("telegram"), m.channels.map { it.integration.id })
    }

    @Test
    fun `channels show the server the user saved, never ntfy's secret topic`() {
        val s = AppSettings(telegramRemote = TelegramRemoteSettings(approvals = true, inbound = true, until = now + 60_000))
        val m = map(
            s,
            keys = setOf("telegram", "ntfy", "gotify", "email"),
            extras = PrivacyExtras(emailHosts = listOf("imap.mail.example", "smtp.mail.example"), channelUrls = mapOf("gotify" to "https://push.home.arpa/")),
        )
        val byId = m.channels.associateBy { it.integration.id }
        assertEquals("api.telegram.org", byId.getValue("telegram").host)
        assertTrue(byId.getValue("telegram").remote)
        assertTrue(byId.getValue("telegram").approvals)
        assertNull(byId.getValue("ntfy").host)
        assertEquals("push.home.arpa", byId.getValue("gotify").host)
        assertEquals("imap.mail.example, smtp.mail.example", byId.getValue("email").host)
        // Remote mode that has run out is off.
        val expired = map(AppSettings(telegramRemote = TelegramRemoteSettings(inbound = true, until = now - 1)), keys = setOf("telegram"))
        assertFalse(expired.channels.single().remote)
    }

    @Test
    fun `machines and custom coding agents are listed as set up`() {
        val s = AppSettings(
            sshHosts = listOf(SshHost("h", "homelab", "192.168.1.40", 22, "maya")),
            customAgents = listOf(CustomAgent("custom-1", "Aider", "aider --acp")),
        )
        val m = map(s)
        assertEquals("homelab", m.machines.single().alias)
        assertEquals(listOf("Aider"), m.customAgents)
    }

    @Test
    fun `the update check says what this build does`() {
        fun info(a: UpdateAvailability, on: Boolean) = UpdateInfo(a, on, 0, "1.0")
        assertEquals(UpdatesDestination.Daily, map(updates = info(UpdateAvailability.Available, true)).updates)
        assertEquals(UpdatesDestination.Off, map(updates = info(UpdateAvailability.Available, false)).updates)
        assertEquals(UpdatesDestination.Manual, map(updates = info(UpdateAvailability.DebugBuild, false)).updates)
        assertEquals(UpdatesDestination.NotInBuild, map(updates = info(UpdateAvailability.DisabledInBuild, false)).updates)
        assertEquals(UpdatesDestination.Store, map(updates = info(UpdateAvailability.FromStore("com.android.vending"), false)).updates)
        // The Play build installed from Play asks the Play Store app itself (docs/design/updates.md, "Play build").
        val play = privacyMap(AppSettings(), { false }, PrivacyExtras(), info(UpdateAvailability.DisabledInBuild, false), now, playUpdates = true)
        assertEquals(UpdatesDestination.PlayInApp, play.updates)
    }

    @Test
    fun `hosts drop the scheme's own port and keep any other`() {
        assertEquals("api.openai.com", hostOf("https://api.openai.com:443/v1"))
        assertEquals("localhost:8080", hostOf("http://localhost:8080"))
        assertNull(hostOf(""))
        assertNull(hostOf("not a url"))
    }

    @Test
    fun `the settings trail goes back to the page a row was tapped on`() {
        val hub = SettingsPage.Hub
        var trail = listOf(hub)
        trail = SettingsTrail.open(trail, SettingsPage.About)
        trail = SettingsTrail.open(trail, SettingsPage.Privacy)
        trail = SettingsTrail.open(trail, SettingsPage.Models)
        assertEquals(listOf(hub, SettingsPage.About, SettingsPage.Privacy), SettingsTrail.back(trail, hub))
        // Opening a page already on the trail cuts back to it instead of looping.
        assertEquals(listOf(hub, SettingsPage.About), SettingsTrail.open(trail, SettingsPage.About))
        // The page a link opened leaves Settings; the hub does too.
        assertNull(SettingsTrail.back(listOf(SettingsPage.Privacy), SettingsPage.Privacy))
        assertNull(SettingsTrail.back(listOf(hub), hub))
        assertEquals(trail, SettingsTrail.restore(SettingsTrail.save(trail)))
    }
}

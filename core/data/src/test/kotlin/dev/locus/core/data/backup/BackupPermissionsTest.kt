package dev.locus.core.data.backup

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ConnectedFolder
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.McpToolPin
import dev.locus.core.model.McpSkillPin
import dev.locus.core.model.McpToolPins
import dev.locus.core.model.MemoryApproval
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.ProjectPolicy
import dev.locus.core.model.ProjectRemote
import dev.locus.core.model.ProjectRule
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyMode
import dev.locus.core.model.ProxyType
import dev.locus.core.model.RememberedApproval
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.RuleTrigger
import dev.locus.core.model.TelegramRemoteSettings
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.TrustedCertificate
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What counts as a permission in a backup's settings, and what is left of them without (docs/design/backup.md, "Permissions in a backup"). */
class BackupPermissionsTest {
    private val edit = ProjectRule("edit", "Format", RuleTrigger.AFTER_EDIT, command = "ktlint")
    private val block = ProjectRule("block", "No push", RuleTrigger.BEFORE_COMMAND, pattern = "git push", message = "Ask first")

    /** One of each kind, beside what restricts. */
    private val skill = McpSkillPin("abc", "here", "pdf")
    private val everything = AppSettings(
        customInstructions = "Answer briefly.",
        toolPolicies = mapOf("email_send" to ToolPolicy.ALLOW, "run_command" to ToolPolicy.DENY, "write_file" to ToolPolicy.ASK),
        rememberedApprovals = listOf(RememberedApproval("r1", "run_command", ApprovalScopeKind.COMMAND, "git status")),
        projectPolicies = mapOf(
            "p" to ProjectPolicy(mapOf("web_fetch" to ToolPolicy.ALLOW, "run_command" to ToolPolicy.DENY), widened = setOf("web_fetch"), allowedConnectors = setOf("github")),
        ),
        reviewerMode = ReviewerMode.AUTO,
        reviewerApprovesOutward = true,
        projectRules = mapOf("p" to listOf(edit, block)),
        projectRemotes = mapOf("p" to ProjectRemote("h", "/srv/app")),
        customAgents = listOf(CustomAgent("custom-1", "Mine", "my-agent --acp")),
        agentInstructions = mapOf("p" to setOf("codex")),
        mcpToolPins = McpToolPins(mapOf("srv" to mapOf("search" to McpToolPin("abc"))), skills = mapOf("srv" to mapOf("skill://pdf/SKILL.md" to skill))),
        connectedFolders = listOf(ConnectedFolder("f", "notes", "content://tree/notes")),
        automationEnabled = true,
        automationCallers = mapOf("one.app" to true, "other.app" to false),
        automationSigners = mapOf("one.app" to "sha"),
        telegramRemote = TelegramRemoteSettings(approvals = true, inbound = true),
        providers = listOf(
            ProviderConfig(
                "p", "P", ApiFormat.OPENAI_CHAT, "https://api.example/v1", "m",
                network = ProviderNetwork(listOf("X-Team"), allowAuthOverride = true, proxyMode = ProxyMode.CUSTOM, proxy = ProxyConfig(ProxyType.HTTP, "own.example", 8080), certificateIds = listOf("c")),
            ),
        ),
        network = NetworkDefaults(ProxyConfig(ProxyType.HTTP, "proxy.example", 3128), listOf(TrustedCertificate("c", "pem", "Office CA", "sha", 0, allProviders = true))),
        planRunConfirmed = true,
        compareConfirmed = true,
        linuxConsentVersion = 1,
        externalAgentsExplained = true,
        memoryApproval = MemoryApproval.entries.first { it != MemoryApproval.OUTSIDE_CONTENT },
    )

    @Test
    fun `every kind is counted`() {
        assertEquals(PermissionKind.entries.toSet(), BackupPermissions.of(everything, tasks = 2, localConnectors = 1).keys)
        assertEquals(2, BackupPermissions.of(everything, tasks = 2)[PermissionKind.TASKS])
        assertEquals(emptyMap(), BackupPermissions.of(AppSettings()))
    }

    @Test
    fun `without the permissions nothing of the kind is left, and every restriction is`() {
        val held = BackupPermissions.held(everything)
        assertEquals(emptyMap(), BackupPermissions.of(held))
        assertEquals("Answer briefly.", held.customInstructions)
        assertEquals(mapOf("run_command" to ToolPolicy.DENY, "write_file" to ToolPolicy.ASK), held.toolPolicies)
        assertEquals(ProjectPolicy(mapOf("run_command" to ToolPolicy.DENY), allowedConnectors = setOf("github")), held.projectPolicies["p"])
        assertEquals(listOf(edit.copy(suspended = true, restored = true), block), held.projectRules["p"])
        assertEquals(false, held.automationCallers["other.app"])
        assertEquals(
            McpToolPins(mapOf("srv" to mapOf("search" to McpToolPin(""))), restored = setOf("srv"), skills = mapOf("srv" to mapOf("skill://pdf/SKILL.md" to skill.copy(hash = "")))),
            held.mcpToolPins,
        )
        // Its headers stay as they are: they go to the provider's own address.
        assertEquals(ProviderNetwork(listOf("X-Team"), allowAuthOverride = true, proxyMode = ProxyMode.DIRECT), held.providers.single().network)
        assertEquals(everything.network.certificates.map { it.copy(allProviders = false) }, held.network.certificates)
        assertEquals(AppSettings().run { listOf(planRunConfirmed, compareConfirmed, linuxConsentVersion, externalAgentsExplained) },
            held.run { listOf(planRunConfirmed, compareConfirmed, linuxConsentVersion, externalAgentsExplained) })
        assertEquals(everything.memoryApproval, held.memoryApproval)
    }

    /** A new setting has to be put in one of the two lists: does it let Locus do something without asking? */
    @Test
    fun `every setting is either a permission or named here as none`() {
        val none = setOf(
            "providers", "defaultProviderId", "providerDrafts", "customInstructions", "sshHosts", "reflectAfterTasks", "helperProviderId",
            "helperModel", "helperAutomatic", "autoTitle", "suggestFollowUps", "onboardingDone", "setupLater", "importOfferClosed",
            "subagentReportsContinue", "clearColdToolResults", "helperTimeoutMinutes", "scheduledMaxSteps", "favoriteModels", "recentModels",
            "pickerModels", "modelCatalog", "updateCheck", "updateBeta", "temporaryChatExplained", "externalAgentsExplained", "titlePrompt",
            "suggestionsPrompt", "compactionPrompt", "taskBudget", "builtInOverMcp", "fallbackModels", "power", "voice",
            "appearance", "agentAwayHours", "shellSnapshotProjects", "projectBackupUse", "chatBackupUse", "policySeal", "endpointSeal",
            "phone", "reminders", "effortDefaults", "effortChosen", "learningPaused", "aiDisclosure", "appLock", "compareTurns", "modelPicks",
            "compareConfirmed", "planRunConfirmed", "linuxConsentVersion", "hiddenReplies", "mutedChats", "leftOut",
        )
        val descriptor = AppSettings.serializer().descriptor
        val all = (0 until descriptor.elementsCount).map(descriptor::getElementName).toSet()
        assertEquals(all, none + BackedUpSettings.PERMISSIONS)
        assertEquals(emptySet(), none intersect BackedUpSettings.PERMISSIONS)
    }

    @Test
    fun `settings this version knows read whole`() {
        val read = assertNotNull(BackedUpSettings.read(BackedUpSettings.json(everything)))
        assertEquals(everything, read.settings)
        assertEquals(false, read.unknown)
    }

    @Test
    fun `what this version doesn't know is left out and said, the rest is read`() {
        fun read(json: String) = assertNotNull(BackedUpSettings.read(json)).also { assertTrue(it.unknown, json) }.settings
        assertEquals(AppSettings(autoTitle = false), read("""{"autoTitle":false,"allowsMore":true}"""))
        assertEquals(mapOf("b" to ToolPolicy.DENY), read("""{"toolPolicies":{"a":"ALWAYS","b":"DENY"}}""").toolPolicies)
        assertEquals(ReviewerMode.OFF, read("""{"reviewerMode":"REVIEW_NOTHING"}""").reviewerMode)
        // A detail of a remembered answer that this version doesn't know may be its limit: that answer goes, the other stays.
        val rule = """"tool":"run_command","kind":"COMMAND","value":"ls""""
        assertEquals(listOf("r2"), read("""{"rememberedApprovals":[{"id":"r1",$rule,"onlyAtHome":true},{"id":"r2",$rule}]}""").rememberedApprovals.map { it.id })
    }

    @Test
    fun `an item with a detail this version doesn't know is left out whole`() {
        fun read(json: String) = assertNotNull(BackedUpSettings.read(json)).also { assertTrue(it.unknown, json) }.settings
        val rule = """"id":"r","name":"Format","trigger":"AFTER_EDIT","command":"ktlint""""
        assertEquals(mapOf("p" to emptyList()), read("""{"projectRules":{"p":[{$rule,"onlyAtHome":true}]}}""").projectRules)
        assertEquals(TelegramRemoteSettings(), read("""{"telegramRemote":{"approvals":true,"onlyAtHome":true}}""").telegramRemote)
        assertEquals(NetworkDefaults(), read("""{"network":{"proxy":{"type":"HTTP","host":"proxy.example","port":3128,"onlyAtHome":true}}}""").network)
        val folder = """"id":"f","name":"notes","treeUri":"content://tree/notes""""
        assertEquals(emptyList(), read("""{"connectedFolders":[{$folder,"onlyAtHome":true}]}""").connectedFolders)
        // Of a project's permissions what blocks or asks is kept, and nothing it allows is.
        val policy = """"toolPolicies":{"web_fetch":"ALLOW","run_command":"DENY"},"widened":["web_fetch"],"allowedConnectors":["github"]"""
        assertEquals(
            mapOf("p" to ProjectPolicy(mapOf("run_command" to ToolPolicy.DENY), allowedConnectors = setOf("github")), "q" to ProjectPolicy(mapOf("x" to ToolPolicy.ALLOW), setOf("x"))),
            read("""{"projectPolicies":{"p":{$policy,"onlyAtHome":true},"q":{"toolPolicies":{"x":"ALLOW"},"widened":["x"]}}}""").projectPolicies,
        )
    }

    @Test
    fun `a project's connector list this version can't read lets it use only the connectors that can be read`() {
        fun connectors(policy: String) = assertNotNull(BackedUpSettings.read("""{"projectPolicies":{"p":$policy}}""")).also { assertTrue(it.unknown, policy) }
            .settings.projectPolicies.getValue("p").allowedConnectors
        assertEquals(setOf("github"), connectors("""{"allowedConnectors":["github",{"id":"linear"}]}"""))
        listOf(
            """{"allowedConnectors":{"only":["github"]}}""", """{"allowedConnectors":"github"}""", """{"allowedConnectors":[{"id":"github"}]}""",
            """{"allowedConnectors":7,"toolPolicies":{"run_command":"DENY"}}""", "[]", "null", "\"github\"",
        ).forEach { assertEquals(emptySet(), connectors(it), it) }
        // No list at all is every connector, as it is on the phone.
        listOf("""{"onlyAtHome":true}""", """{"allowedConnectors":null,"onlyAtHome":true}""").forEach { assertNull(connectors(it), it) }
    }

    @Test
    fun `text that isn't settings isn't read`() {
        listOf("", "not json", "[1,2]", "null", """{"toolPolicies":""").forEach { assertNull(BackedUpSettings.read(it), it) }
    }
}

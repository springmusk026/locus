package dev.locus.core.data.backup

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ConnectedFolder
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.McpToolPin
import dev.locus.core.model.McpToolPins
import dev.locus.core.model.MemoryApproval
import dev.locus.core.model.ProjectPolicy
import dev.locus.core.model.ProjectRemote
import dev.locus.core.model.ProjectRule
import dev.locus.core.model.RememberedApproval
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.RuleTrigger
import dev.locus.core.model.TelegramRemoteSettings
import dev.locus.core.model.ToolPolicy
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
    private val everything = AppSettings(
        customInstructions = "Answer briefly.",
        toolPolicies = mapOf("email_send" to ToolPolicy.ALLOW, "run_command" to ToolPolicy.DENY, "write_file" to ToolPolicy.ASK),
        rememberedApprovals = listOf(RememberedApproval("r1", "run_command", ApprovalScopeKind.COMMAND, "git status")),
        projectPolicies = mapOf(
            "p" to ProjectPolicy(mapOf("web_fetch" to ToolPolicy.ALLOW, "run_command" to ToolPolicy.DENY), widened = setOf("web_fetch"), allowedConnectors = setOf("github")),
        ),
        reviewerMode = ReviewerMode.REVIEW_ALL_BUT_READS,
        reviewerApprovesOutward = true,
        projectRules = mapOf("p" to listOf(edit, block)),
        projectRemotes = mapOf("p" to ProjectRemote("h", "/srv/app")),
        customAgents = listOf(CustomAgent("custom-1", "Mine", "my-agent --acp")),
        agentInstructions = mapOf("p" to setOf("codex")),
        mcpToolPins = McpToolPins(mapOf("srv" to mapOf("search" to McpToolPin("abc")))),
        connectedFolders = listOf(ConnectedFolder("f", "notes", "content://tree/notes")),
        automationEnabled = true,
        automationCallers = mapOf("one.app" to true, "other.app" to false),
        automationSigners = mapOf("one.app" to "sha"),
        telegramRemote = TelegramRemoteSettings(approvals = true, inbound = true),
        memoryApproval = MemoryApproval.entries.first { it != MemoryApproval.OUTSIDE_CONTENT },
    )

    @Test
    fun `every kind is counted`() {
        assertEquals(PermissionKind.entries.toSet(), BackupPermissions.of(everything, tasks = 2).keys)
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
        assertEquals(listOf(edit.copy(suspended = true), block), held.projectRules["p"])
        assertEquals(false, held.automationCallers["other.app"])
        assertEquals(false, held.mcpToolPins.noFirstUse)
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
            "suggestionsPrompt", "compactionPrompt", "network", "taskBudget", "builtInOverMcp", "fallbackModels", "power", "voice",
            "appearance", "agentAwayHours", "shellSnapshotProjects", "projectBackupUse", "chatBackupUse", "policySeal", "endpointSeal",
            "phone", "reminders", "effortDefaults", "effortChosen", "learningPaused", "aiDisclosure", "appLock", "compareTurns", "modelPicks",
            "compareConfirmed", "planRunConfirmed", "linuxConsentVersion", "hiddenReplies",
        )
        val descriptor = AppSettings.serializer().descriptor
        val all = (0 until descriptor.elementsCount).map(descriptor::getElementName).toSet()
        assertEquals(all, none + BackedUpSettings.PERMISSIONS)
        assertEquals(emptySet(), none intersect BackedUpSettings.PERMISSIONS)
    }

    @Test
    fun `settings this version knows read whole`() {
        val read = assertNotNull(BackedUpSettings.read(BackedUpSettings.read("{}")!!.json { everything }))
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
    fun `text that isn't settings isn't read`() {
        listOf("", "not json", "[1,2]", "null", """{"toolPolicies":""").forEach { assertNull(BackedUpSettings.read(it), it) }
    }
}

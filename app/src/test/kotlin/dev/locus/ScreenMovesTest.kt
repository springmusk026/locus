package dev.locus

import androidx.navigation3.runtime.NavKey
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.TaskActivityFilter
import org.junit.Test
import kotlin.test.assertEquals

/** The back-stack moves MainActivity's screens make: setup, projects, the Linux page and a task's activity. */
class ScreenMovesTest {
    private fun stack(vararg keys: NavKey): MutableList<NavKey> = mutableListOf(*keys)

    @Test
    fun `finishing setup opens home the first time and goes back when re-run`() {
        val first = stack(OnboardingRoute)
        ScreenMoves.finishSetup(first, chatId = null)
        assertEquals(listOf<NavKey>(ConversationsRoute), first)
        val firstWithChat = stack(OnboardingRoute)
        ScreenMoves.finishSetup(firstWithChat, chatId = "c")
        assertEquals(listOf(ConversationsRoute, ChatRoute("c")), firstWithChat)
        // Re-run from Settings: back to Settings, plus the chat it started.
        val rerun = stack(ConversationsRoute, SettingsRoute(), OnboardingRoute)
        ScreenMoves.finishSetup(rerun, chatId = "c")
        assertEquals(listOf(ConversationsRoute, SettingsRoute(), ChatRoute("c")), rerun)
    }

    @Test
    fun `a saved new project opens its page, and a deleted one leaves its pages`() {
        val created = stack(ConversationsRoute, ProjectsRoute, ProjectEditRoute())
        ScreenMoves.projectSaved(created, editedId = null, savedId = "p") { AppNavigation.back(created) {} }
        assertEquals(listOf(ConversationsRoute, ProjectsRoute, ProjectRoute("p")), created)
        val edited = stack(ConversationsRoute, ProjectRoute("p"), ProjectEditRoute("p"))
        ScreenMoves.projectSaved(edited, editedId = "p", savedId = "p") { AppNavigation.back(edited) {} }
        assertEquals(listOf(ConversationsRoute, ProjectRoute("p")), edited)
        val deleted = stack(ConversationsRoute, ProjectRoute("q"), ProjectRoute("p"), ProjectEditRoute("p"))
        ScreenMoves.projectDeleted(deleted, "p")
        assertEquals(listOf(ConversationsRoute, ProjectRoute("q")), deleted)
    }

    @Test
    fun `setting up Linux opens its page over where the person came from`() {
        fun toLinux(vararg keys: NavKey) = stack(*keys).also(ScreenMoves::toLinux)
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), LinuxRoute), toLinux(ConversationsRoute, ChatRoute("a")))
        // From health and packages, which the Linux page opened: back to it, not a second one.
        assertEquals(
            listOf(ConversationsRoute, WorkspaceRoute(), LinuxRoute),
            toLinux(ConversationsRoute, WorkspaceRoute(), LinuxRoute, LinuxHealthRoute, LinuxPackagesRoute),
        )
        // From health opened in Settings: in its place, so back is Settings.
        assertEquals(listOf(ConversationsRoute, SettingsRoute(), LinuxRoute), toLinux(ConversationsRoute, SettingsRoute(), LinuxHealthRoute))
        // The terminal is left too, wherever it was opened.
        assertEquals(listOf(ConversationsRoute, WorkspaceRoute(), LinuxRoute), toLinux(ConversationsRoute, WorkspaceRoute(), TerminalRoute))
        assertEquals(listOf(ConversationsRoute, AgentsRoute(), LinuxRoute), toLinux(ConversationsRoute, AgentsRoute(), TerminalCommandRoute("x")))
        assertEquals(listOf(ConversationsRoute, LinuxRoute), toLinux(ConversationsRoute, LinuxRoute, TerminalRoute))
    }

    @Test
    fun `Insights' failures open Activity on what failed, in the same week or in all time`() {
        assertEquals(ActivityRoute(failed = true, lastWeek = true), ScreenMoves.failures(days = 7))
        assertEquals(ActivityRoute(failed = true), ScreenMoves.failures(days = 30))
        assertEquals(ActivityRoute(failed = true), ScreenMoves.failures(days = null))
    }

    @Test
    fun `a task receipt opens its activity with sorted decision names`() {
        val filter = TaskActivityFilter("c", since = 10L, until = 20L, decisions = setOf(ApprovalDecision.entries.last(), ApprovalDecision.entries.first()), label = "Weekly")
        assertEquals(
            ActivityRoute("c", 10L, 20L, listOf(ApprovalDecision.entries.first().name, ApprovalDecision.entries.last().name).sorted(), "Weekly"),
            ScreenMoves.taskActivity(filter),
        )
    }
}

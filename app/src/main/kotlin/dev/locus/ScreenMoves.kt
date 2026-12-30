package dev.locus

import androidx.navigation3.runtime.NavKey
import dev.locus.core.model.TaskActivityFilter

/**
 * The back-stack moves MainActivity's screens make beyond opening a route (LocusNavigation's entries). Kept out
 * of the composables so app/src/test can check them on a plain list.
 */
internal object ScreenMoves {
    /** Setup is done; [chatId] is the chat it started, if any. */
    fun finishSetup(backStack: MutableList<NavKey>, chatId: String?) {
        if (backStack.size > 1) {
            // Re-run from Settings: back to where it started, plus the chat if one was started.
            backStack.removeAt(backStack.lastIndex)
        } else {
            // First run: home replaces setup.
            backStack.add(ConversationsRoute)
            backStack.removeAt(0)
        }
        chatId?.let { AppNavigation.openChat(backStack, it) }
    }

    /** A project was saved from its editor ([editedId] null for a new one): a new project opens on its own page. */
    fun projectSaved(backStack: MutableList<NavKey>, editedId: String?, savedId: String, pop: () -> Unit) {
        pop()
        if (editedId == null) backStack.add(ProjectRoute(savedId))
    }

    /** A project was deleted from its editor: back past the deleted project's page too. */
    fun projectDeleted(backStack: MutableList<NavKey>, projectId: String?) {
        backStack.removeAll { it is ProjectEditRoute || (it as? ProjectRoute)?.projectId == projectId }
    }

    /**
     * To the Linux page (LINUX_INSTALL_PATH), where Linux is installed and looked after, over the screen the person came
     * from: the screens about Linux they leave for it are closed, down to a Linux page they opened from.
     */
    fun toLinux(backStack: MutableList<NavKey>) {
        while (backStack.size > 1 && backStack.last().needsLinux) backStack.removeAt(backStack.lastIndex)
        if (backStack.lastOrNull() != LinuxRoute) backStack.add(LinuxRoute)
    }

    /** A screen with nothing to show without Linux but the way to install it. */
    private val NavKey.needsLinux: Boolean
        get() = this == LinuxHealthRoute || this == LinuxPackagesRoute || this == TerminalRoute || this is TerminalCommandRoute

    /** What failed, from Insights' figure for the last [days] (null: all time). Activity has no 30 days, so that opens all time. */
    fun failures(days: Int?): ActivityRoute = ActivityRoute(failed = true, lastWeek = days == WEEK_DAYS)

    /** A task receipt's activity: its chat and helpers in its time span, with its decisions (by name, sorted). */
    fun taskActivity(filter: TaskActivityFilter): ActivityRoute =
        ActivityRoute(filter.conversationId, filter.since, filter.until, filter.decisions.map { it.name }.sorted(), filter.label)

    private const val WEEK_DAYS = 7
}

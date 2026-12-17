package dev.locus.feature.chat

import dev.locus.core.data.repository.FileEdit
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.screenshot.OnScreen
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import org.junit.Test

/**
 * The changes card as a compact list, in the design of a reply's files (docs/design/unified-agent-chats.md,
 * "Changed files"): one file, four (shown whole), twelve folded and opened, every kind of change, and a
 * turn the user undid. Every variant includes dark and 200% font.
 */
class ChangesCardScreenshots : ScreenshotTest() {

    private val root = "dayledger/app/src/main/kotlin/com/dayledger/app"

    private fun change(
        id: Long,
        path: String,
        kind: TrackedChange.Kind = TrackedChange.Kind.MODIFIED,
        added: Int = 0,
        removed: Int = 0,
        binary: Boolean = false,
        dir: Boolean = false,
        undone: Boolean = false,
        diff: String? = "@@ -1 +1 @@\n-a\n+b",
        tool: String? = null,
    ) = TrackedChange(
        id, "t1", path, kind, added, removed, diff, binary, dir, undone, canUndo = true,
        edits = listOfNotNull(tool?.let { FileEdit(path, "k$id", it, 0, added, removed) }),
    )

    private val backup = change(1, "$root/core/data/backup/BackupValidation.kt", added = 48, removed = 12)

    private val twelve = listOf(
        backup,
        change(2, "$root/core/data/backup/RestorePlan.kt", TrackedChange.Kind.CREATED, added = 121, tool = "write_file"),
        change(3, "$root/core/domain/algorithm/CashflowForecastCalculatorWithSeasonality.kt", added = 9, removed = 31),
        change(4, "$root/core/data/legacy/LegacyCsvImporter.kt", TrackedChange.Kind.DELETED, removed = 1_284, tool = "delete_path"),
        change(5, "dayledger/app/src/main/res/drawable/onboarding_hero.png", binary = true, diff = null),
        change(6, "dayledger/gradle/libs.versions.toml", added = 2, removed = 2),
        change(7, "dayledger/package-lock.json", added = 12_480, removed = 9_731, diff = null),
        change(8, "$root/feature/budget/ui/BudgetScreen.kt", TrackedChange.Kind.CREATED, added = 210, tool = "move_path"),
        change(9, "$root/feature/budget/BudgetScreen.kt", TrackedChange.Kind.DELETED, removed = 210, tool = "move_path"),
        change(10, "$root/feature/budget/ui/preview", TrackedChange.Kind.CREATED, dir = true, diff = null, tool = "make_directory"),
        change(11, "README.md", added = 6, removed = 1, undone = true),
        change(12, "dayledger/app/build.gradle.kts", added = 3),
    )

    private fun card(files: List<TrackedChange>) = ChatItem.Changes("t1:changes", "t1", files)

    @Test
    fun oneFile() = snap("changes-compact-one", heightDp = 260) {
        OnScreen { ChangesCard(card(listOf(backup)), ChangeActions()) }
    }

    @Test
    fun fourFiles() = snap("changes-compact-four", heightDp = 480) {
        OnScreen { ChangesCard(card(twelve.take(4)), ChangeActions()) }
    }

    @Test
    fun twelveFolded() = snap("changes-compact-twelve-folded", heightDp = 480) {
        OnScreen { ChangesCard(card(twelve), ChangeActions()) }
    }

    @Test
    fun twelveExpanded() = snapAfter("changes-compact-twelve-expanded", listOf(Step.Tap("Show all 12 files")), heightDp = 1200) {
        OnScreen { ChangesCard(card(twelve), ChangeActions()) }
    }

    @Test
    fun allUndone() = snap("changes-compact-undone", heightDp = 480) {
        OnScreen { ChangesCard(card(twelve.take(4).map { it.copy(undone = true) }), ChangeActions()) }
    }
}

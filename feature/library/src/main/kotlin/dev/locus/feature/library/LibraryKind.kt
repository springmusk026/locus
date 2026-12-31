package dev.locus.feature.library

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import dev.locus.core.designsystem.IconShape
import dev.locus.core.designsystem.JoinedBar
import dev.locus.core.designsystem.JoinedDoor
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.ShapedIcon

/** Library's kinds. The numbers are what links into Library open ([LibraryRoute]'s `initialTab`), so they never change; [order] is the bar's. */
internal enum class LibraryKind(val tab: Int, val label: Int, val icon: ImageVector) {
    MEMORY(tab = 0, label = R.string.library_tab_memory, icon = LocusIcons.Note),
    SKILLS(tab = 1, label = R.string.library_tab_skills, icon = LocusIcons.Library),
    PROMPTS(tab = 4, label = R.string.library_tab_prompts, icon = LocusIcons.Prompt),
    CONNECTORS(tab = 2, label = R.string.library_tab_connectors, icon = LocusIcons.Plug),
    HELPERS(tab = 3, label = R.string.library_tab_helpers, icon = LocusIcons.Sparkle),
    ;

    companion object {
        fun of(tab: Int): LibraryKind = entries.firstOrNull { it.tab == tab } ?: MEMORY
    }
}

/** Library's kinds as the page's tabs. A dot marks a kind with something that [waiting] says needs the user, and TalkBack hears how many. */
@Composable
internal fun KindBar(selected: LibraryKind, waiting: Map<LibraryKind, Int>, onSelect: (LibraryKind) -> Unit, modifier: Modifier = Modifier) {
    val tabs = LibraryKind.entries.map { kind ->
        val name = stringResource(kind.label)
        val needs = waiting[kind] ?: 0
        JoinedDoor(name, kind.icon, if (needs > 0) pluralStringResource(R.plurals.library_kind_needs_you, needs, name, needs) else name, attention = needs > 0) { onSelect(kind) }
    }
    JoinedBar(tabs, modifier, selected.ordinal, stringResource(R.string.library_kind_label))
}

/** A kind's mark in its rows: each kind has its own shape, so they stay apart at a glance. */
@Composable
internal fun KindIcon(kind: LibraryKind, contentDescription: String?, icon: ImageVector = kind.icon) = ShapedIcon(
    icon,
    shape = when (kind) {
        LibraryKind.MEMORY -> IconShape.Cookie4
        LibraryKind.SKILLS -> IconShape.Clover
        LibraryKind.PROMPTS -> IconShape.Cookie6
        LibraryKind.CONNECTORS -> IconShape.Cookie9
        LibraryKind.HELPERS -> IconShape.Sunny
    },
    contentDescription = contentDescription,
)

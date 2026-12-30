package dev.locus.core.designsystem

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.TwoRowsTopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * [LocusTopBar] with the page's title large under the back arrow ([LocusType.pageTitle]); it folds into the bar as the content
 * scrolls ([scroll]), as Material's large app bar does
 * (https://developer.android.com/develop/ui/compose/components/app-bars, read 2026-12-30). A long title, or a large font, gets
 * the lines it needs. With no [onBack] the large title stands in the bar itself, beside the [actions] (home), and nothing
 * folds. [LocusScreen] draws it for `largeTitle = true`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LargeTopBar(
    title: String,
    onBack: (() -> Unit)?,
    scroll: TopAppBarScrollBehavior?,
    status: (@Composable () -> Unit)?,
    subtitle: String?,
    actions: @Composable RowScope.() -> Unit,
) {
    val page = MaterialTheme.colorScheme.background
    val colors = TopAppBarDefaults.topAppBarColors(containerColor = page, scrolledContainerColor = page)
    // A doubled page title would fill the screen; the bar's own size, doubled, is large enough there.
    val large = if (isLargeFont()) LocusType.screenTitle else LocusType.pageTitle
    val bar = TopAppBarDefaults.TopAppBarExpandedHeight
    val under = if (subtitle != null || status != null) Spacing.xl else 0.dp
    BoxWithConstraints {
        val titleHeight = titleHeight(title, large, maxWidth - Spacing.lg * 2)
        if (onBack == null) {
            TopAppBar(
                title = { Column { PageTitle(title, large, 1); UnderTitle(subtitle, status) } },
                colors = colors,
                actions = actions,
                expandedHeight = maxOf(bar, titleHeight(title, large, Dp.Infinity) + under),
            )
        } else {
            TwoRowsTopAppBar(
                title = { expanded -> if (expanded) PageTitle(title, large, PAGE_TITLE_LINES) else PageTitle(title, LocusType.screenTitle, 1) },
                subtitle = { expanded -> if (expanded) Column(Modifier.padding(bottom = Spacing.sm)) { UnderTitle(subtitle, status) } },
                navigationIcon = { IconButton(onClick = onBack) { Icon(LocusIcons.Back, contentDescription = stringResource(R.string.common_back)) } },
                actions = actions,
                collapsedHeight = bar,
                expandedHeight = bar + titleHeight + under + Spacing.sm,
                colors = colors,
                scrollBehavior = scroll,
            )
        }
    }
}

@Composable
private fun PageTitle(title: String, style: TextStyle, lines: Int) =
    Text(title, Modifier.semantics { heading() }, style = style.directedBy(title), maxLines = lines, overflow = TextOverflow.Ellipsis)

@Composable
private fun UnderTitle(subtitle: String?, status: (@Composable () -> Unit)?) {
    if (subtitle != null) SupportingText(subtitle, maxLines = 1)
    status?.invoke()
}

/** How tall [title] gets in [width]: the bar is told its height, it doesn't take its content's. */
@Composable
private fun titleHeight(title: String, style: TextStyle, width: Dp): Dp = with(LocalDensity.current) {
    val room = if (width == Dp.Infinity) Constraints.Infinity else width.roundToPx().coerceAtLeast(0)
    rememberTextMeasurer().measure(title, style, maxLines = PAGE_TITLE_LINES, constraints = Constraints(maxWidth = room)).size.height.toDp()
}

/** A page's name is a word or two; past this it ends in "…". */
private const val PAGE_TITLE_LINES = 3

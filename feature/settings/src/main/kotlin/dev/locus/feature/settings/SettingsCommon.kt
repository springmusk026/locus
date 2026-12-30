package dev.locus.feature.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.locus.core.designsystem.LocusListScreen
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.rememberReduceMotion
import android.content.res.Resources

/**
 * The frame every Settings page shares: its name, large, with back, over a padded list ([LocusListScreen]). Opened from a
 * search or a link to one setting ([LocalSettingTarget]), it scrolls there and marks it, once the page is [ready]: a page that
 * still loads, however long, or couldn't, isn't.
 */
@Composable
internal fun SettingsPageScaffold(title: String, onBack: () -> Unit, list: LazyListState = rememberLazyListState(), ready: Boolean = true, content: LazyListScope.() -> Unit) {
    val target = LocalSettingTarget.current
    if (target != null) {
        target.markColor = MaterialTheme.colorScheme.secondaryContainer
        val still = rememberReduceMotion()
        LaunchedEffect(target, list, ready) { if (ready) target.show(list, still) }
    }
    LocusListScreen(title, onBack = onBack, listState = list, largeTitle = true, content = content)
}

/** Summary parts side by side, "A · B". The separator is a resource so a language can change it. */
@Composable
internal fun summaryJoin(first: String, second: String): String = stringResource(R.string.settings_summary_join, first, second)

/** [summaryJoin] for any number of parts. */
@Composable
internal fun summaryJoin(parts: List<String>): String = parts.reduce { acc, part -> summaryJoin(acc, part) }

/** [summaryJoin] outside a composable. */
internal fun summaryJoin(res: Resources, parts: List<String>): String = parts.reduce { acc, part -> res.getString(R.string.settings_summary_join, acc, part) }

internal val NotePadding = Modifier.padding(top = Spacing.sm, start = 0.dp)

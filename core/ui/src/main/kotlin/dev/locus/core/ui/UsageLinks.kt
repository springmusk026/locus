package dev.locus.core.ui

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.designsystem.DestinationLink
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.ShapedIcon
import kotlinx.coroutines.flow.Flow

/**
 * Whose card Usage & limits shows first: a saved provider's or a coding agent's; neither from Settings. [host]: the
 * computer the agent's chat runs on (null: this phone), where it may be signed in to another account.
 */
@Immutable
data class UsageTarget(val providerId: String? = null, val agentId: String? = null, val host: String? = null)

/**
 * The ways in to Usage & limits (docs/design/usage-limits.md, "Ways in"). The app root provides them
 * ([ProvideUsageLinks]), as it does Settings links, so a message about a limit deep in a chat opens the page without
 * every screen in between passing a callback down. Back returns to where the link was. In a preview or a test without
 * them, the links aren't shown.
 */
@Stable
class UsageLinks(
    val open: (UsageTarget) -> Unit,
    /** The limit closest to stopping work, as the page's top card and the usage widget show it; null when none is known. */
    val headline: Flow<LimitHeadline?>,
    /** One provider's own limit while it's reached or at least 80% used, from readings Locus already has. */
    val nearLimit: (providerId: String) -> Flow<LimitHeadline?>,
    /** A limit in one line, in the page's own words. */
    val words: (context: Context, limit: LimitHeadline, now: Long) -> String,
)

// The app root's one page for every message about a limit, as LocalSettingsLinks is for Settings links.
@Suppress("CompositionLocalAllowlist")
private val LocalUsageLinks = staticCompositionLocalOf<UsageLinks?> { null }

/** Makes [links] what the links to Usage & limits open for everything in [content]. */
@Composable
fun ProvideUsageLinks(links: UsageLinks, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalUsageLinks provides links, content = content)
}

/** Opens Usage & limits, for a command or a button of the caller's own; null where it isn't offered. */
@Composable
fun rememberOpenUsage(): ((UsageTarget) -> Unit)? = LocalUsageLinks.current?.open

/** "Usage & limits" as a banner's text button, beside the message's other actions; nothing without a [target], for a message about something else. */
@Composable
fun UsageAction(target: UsageTarget?, modifier: Modifier = Modifier) {
    val links = LocalUsageLinks.current
    if (target == null || links == null) return
    TextButton(onClick = { links.open(target) }, modifier = modifier) { Text(stringResource(R.string.ui_usage_title)) }
}

/** "Usage & limits ›" in a sheet, under what it's about. [beforeOpen] runs first, to close the sheet. */
@Composable
fun UsageLink(target: UsageTarget, modifier: Modifier = Modifier, hint: String? = null, beforeOpen: () -> Unit = {}) {
    val links = LocalUsageLinks.current ?: return
    DestinationLink(stringResource(R.string.ui_usage_title), onNavigate = { beforeOpen(); links.open(target) }, modifier = modifier, hint = hint)
}

/** The model picker's quiet line: [providerId]'s limit once it's reached or nearly, with the way to the page; else nothing. */
@Composable
fun NearLimitLink(providerId: String, modifier: Modifier = Modifier, beforeOpen: () -> Unit = {}) {
    val links = LocalUsageLinks.current ?: return
    val limit by remember(links, providerId) { links.nearLimit(providerId) }.collectAsStateWithLifecycle(null)
    UsageLink(UsageTarget(providerId), modifier, hint = limitWords(links, limit) ?: return, beforeOpen = beforeOpen)
}

/** Settings → Models' row: the page's own headline under its name, or what the page holds when no limit is known. */
@Composable
fun UsageLimitsRow(modifier: Modifier = Modifier) {
    val links = LocalUsageLinks.current ?: return
    val headline by links.headline.collectAsStateWithLifecycle(null)
    JoinedList(modifier) {
        piece {
            ListRow(
                title = stringResource(R.string.ui_usage_title),
                subtitle = limitWords(links, headline) ?: stringResource(R.string.ui_usage_hint),
                subtitleMaxLines = Int.MAX_VALUE,
                onClick = { links.open(UsageTarget()) },
                leading = { ShapedIcon(LocusIcons.Gauge) },
                trailing = { RowChevron() },
            )
        }
    }
}

@Composable
private fun limitWords(links: UsageLinks, limit: LimitHeadline?): String? {
    val context = LocalContext.current
    return remember(links, limit, context) { limit?.let { links.words(context, it, System.currentTimeMillis()) } }
}

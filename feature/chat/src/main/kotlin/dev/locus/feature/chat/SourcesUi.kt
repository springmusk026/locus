package dev.locus.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.agent.LinkGuard
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.WebSource

/** How many sources show before the row folds to "N sources". */
internal const val SOURCES_SHOWN = 3

/**
 * The Sources row under a reply whose turn read the web (docs/design/web-sources.md): the pages it opened or found,
 * up to [SOURCES_SHOWN] at once, folded to "N sources" past that. A tap goes through [LinkGuard] as a link in the
 * reply does ([LocalLinkContext]): a page that could carry data out, or one on a site the user didn't name after the
 * chat read outside content, asks first. Then it opens in Locus's browser ([LinkContext.openWebPage]). [rowKey] keeps whether it's open across scrolling and rotation.
 */
@Composable
internal fun SourcesRow(sources: List<WebSource>, rowKey: String, modifier: Modifier = Modifier) {
    if (sources.isEmpty()) return
    val links by rememberUpdatedState(LocalLinkContext.current)
    val system by rememberUpdatedState(LocalUriHandler.current)
    var confirm by remember { mutableStateOf<LinkGuard.Confirm?>(null) }
    // Remembered once and reading the latest links, so the items keep the same callbacks and skip recomposing.
    val go: (String) -> Unit = remember {
        { url ->
            val inLocus = links.openWebPage
            if (inLocus != null) inLocus(url) else runCatching { system.openUri(url) }
        }
    }
    val onOpen: (String) -> Unit = remember {
        { url -> LinkGuard.check(url, links.outsideContent, links.namedHosts)?.let { confirm = it } ?: go(url) }
    }
    SourcesList(sources, rowKey, onOpen = onOpen, modifier = modifier)
    SheetFor(confirm) { c -> LinkConfirmSheet(c, onOpen = { confirm = null; go(c.url) }, onDismiss = { confirm = null }) }
}

@Composable
private fun SourcesList(sources: List<WebSource>, rowKey: String, onOpen: (String) -> Unit, modifier: Modifier = Modifier) {
    val folds = sources.size > SOURCES_SHOWN
    var expanded by rememberSaveable(rowKey) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().padding(top = Spacing.xs)) {
        SourcesHeader(sources.size, folds, expanded, onToggle = { expanded = !expanded })
        if (!folds || expanded) {
            sources.forEach { s -> key(s.url) { SourceItem(s, onOpen) } }
        }
    }
}

/**
 * "Sources", or "5 sources" with a chevron that opens the list. Either way one TalkBack heading, "Sources, 5 pages",
 * which says whether it's open when it folds.
 */
@Composable
private fun SourcesHeader(count: Int, folds: Boolean, expanded: Boolean, onToggle: () -> Unit) {
    val summary = pluralStringResource(R.plurals.chat_sources_summary, count, count)
    val state = stringResource(if (expanded) R.string.chat_changes_expanded else R.string.chat_changes_collapsed)
    val toggleLabel = stringResource(if (expanded) R.string.chat_sources_hide else R.string.chat_sources_show)
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget).clip(MaterialTheme.shapes.small)
            .then(if (folds) Modifier.clickable(role = Role.Button, onClickLabel = toggleLabel, onClick = onToggle) else Modifier)
            .semantics(mergeDescendants = true) {
                heading()
                contentDescription = summary
                if (folds) stateDescription = state
            }
            .padding(horizontal = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        Icon(LocusIcons.Globe, contentDescription = null, modifier = Modifier.size(IconSize.small), tint = tint)
        Text(
            if (folds) pluralStringResource(R.plurals.chat_sources_count, count, count) else stringResource(R.string.chat_sources_title),
            Modifier.weight(1f, fill = false),
            // By the words, not the layout: "5 sources" starts with a digit, which alone would read right to left in RTL.
            style = LocusType.label.copy(textDirection = TextDirection.Content),
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (folds) {
            Icon(
                LocusIcons.Disclosure, contentDescription = null, tint = tint,
                modifier = Modifier.size(IconSize.small).rotate(if (expanded) SOURCES_CHEVRON_UP else SOURCES_CHEVRON_DOWN),
            )
        }
    }
}

/** One page: its title (two lines at most) over its host, or its address alone. One TalkBack stop, "Open <title>, <host>". */
@Composable
private fun SourceItem(source: WebSource, onOpen: (String) -> Unit) {
    val name = source.title ?: shortAddress(source.url, source.host)
    val label = stringResource(R.string.chat_sources_open, name, source.host)
    val open = remember(source.url, onOpen) { { onOpen(source.url) } }
    Row(
        Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget).clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = open)
            .semantics { contentDescription = label }
            // Under the header's text, past its icon.
            .padding(start = Spacing.xs + IconSize.small + Spacing.sm, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).clearAndSetSemantics {}) {
            Text(name, style = LocusType.rowSupporting, color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (source.title != null) SupportingText(source.host, maxLines = 1)
        }
    }
}

/** [this] with its links' web pages opening through [open] (Locus's browser); the same state when there's none. */
internal fun ChatUiState.withWebPages(open: ((String) -> Unit)?): ChatUiState =
    if (open == null) this else copy(links = links.copy(openWebPage = open))

/** The right-pointing chevron turned to point up (open) or down (folded), as the file list's. */
private const val SOURCES_CHEVRON_UP = 270f
private const val SOURCES_CHEVRON_DOWN = 90f

/** An address without its scheme, `www.`, query, fragment or trailing `/`: `example.com/docs/intro`. A query can hold data. */
internal fun shortAddress(url: String): String =
    url.substringAfter("://").substringBefore('#').substringBefore('?').removePrefix("www.").trimEnd('/')

/**
 * [shortAddress] with its host as the Sources row shows it ([WebSource.host], a look-alike name in its `xn--` form):
 * the shown host (an IPv6 address in brackets), the address's port, and its path. User info is left out.
 */
internal fun shortAddress(url: String, host: String): String {
    val afterScheme = url.substringAfter("://")
    val authority = afterScheme.takeWhile { it != '/' && it != '?' && it != '#' }
    val hostPort = authority.substringAfterLast('@')
    val port = (if (hostPort.startsWith("[")) hostPort.substringAfter(']', "") else hostPort)
        .substringAfterLast(':', "").takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    val path = afterScheme.substring(authority.length).substringBefore('#').substringBefore('?').trimEnd('/')
    val shown = if (':' in host) "[$host]" else host
    return shown + port?.let { ":$it" }.orEmpty() + path
}

package dev.locus.feature.chat

import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.joinSentences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import dev.locus.core.agent.LinkGuard
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.model.HostDisplay
import kotlinx.coroutines.launch

/**
 * What a link tap in this part of the chat needs to know (docs/design/taint.md, "Links in replies"):
 * whether the text was written after the chat read outside content, and the hosts the user named or set
 * up. The default is the careful one, for text outside a known reply (helpers, side questions).
 */
data class LinkContext(
    val outsideContent: Boolean = true,
    val namedHosts: Set<String> = emptySet(),
    /**
     * Opens a link that isn't a web address in a chat that knows where its files are (a coding agent's: a path in
     * the session's folder). Returns false for a link it leaves to the guard; null: every link goes there.
     */
    val openFile: ((String) -> Boolean)? = null,
    /**
     * Opens a web page in Locus's own browser, the user's own browsing rather than the chat's agent session: a reply's
     * Sources row ([SourcesRow]). Null: the system's link handler opens it.
     */
    val openWebPage: ((String) -> Unit)? = null,
)

internal val LocalLinkContext = compositionLocalOf { LinkContext() }

/**
 * Links in [content] (Markdown replies) open through [LinkGuard]: a plain link opens at once, one that
 * could carry data out asks first in [LinkConfirmSheet].
 */
@Composable
internal fun GuardedLinks(content: @Composable () -> Unit) {
    val context by rememberUpdatedState(LocalLinkContext.current)
    val system = LocalUriHandler.current
    var confirm by remember { mutableStateOf<LinkGuard.Confirm?>(null) }
    val guarded = remember(system) {
        object : UriHandler {
            override fun openUri(uri: String) {
                if (context.openFile?.invoke(uri) == true) return
                val check = LinkGuard.check(uri, context.outsideContent, context.namedHosts)
                if (check == null) runCatching { system.openUri(uri) } else confirm = check
            }
        }
    }
    CompositionLocalProvider(LocalUriHandler provides guarded, content = content)
    SheetFor(confirm) { c ->
        LinkConfirmSheet(
            c,
            onOpen = { confirm = null; runCatching { system.openUri(c.url) } },
            onDismiss = { confirm = null },
        )
    }
}

/**
 * Asks before opening a link that could carry data out: the whole address with its host picked out, why
 * it asks, Copy link, and Open. The host is shown as [HostDisplay] shows it (a name that could pass for another
 * in its `xn--` form); Copy link and Open use the address as it is.
 */
@Composable
internal fun LinkConfirmSheet(confirm: LinkGuard.Confirm, onOpen: () -> Unit, onDismiss: () -> Unit) {
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = rememberCoroutineScope()
    val clipLabel = stringResource(R.string.chat_clip_link)
    var copied by remember { mutableStateOf(false) }
    ConfirmSheet(
        title = stringResource(R.string.chat_link_title),
        message = joinSentences(linkWhy(confirm).map { it.asString() }),
        confirmLabel = stringResource(R.string.chat_link_open),
        onConfirm = onOpen,
        onDismiss = onDismiss,
        tone = Tone.Caution,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            SupportingText(stringResource(if (confirm.host != null) R.string.chat_link_goes_to else R.string.chat_link_opens))
            Text(confirm.host?.let { HostDisplay.of(it).text } ?: confirm.url.substringBefore(':') + ":", style = LocusType.cardTitle, color = MaterialTheme.colorScheme.onSurface)
        }
        CodeSurface(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                SupportingText(stringResource(R.string.chat_link_full_address))
                SelectionContainer { Text(highlightedUrl(confirm), style = LocusType.code) }
            }
        }
        TextButton(
            onClick = {
                scope.launch {
                    clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(android.content.ClipData.newPlainText(clipLabel, confirm.url)))
                    copied = true
                }
            },
            modifier = Modifier.heightIn(min = Sizes.touchTarget),
        ) {
            androidx.compose.material3.Icon(if (copied) LocusIcons.Check else LocusIcons.Copy, contentDescription = null)
            Text(stringResource(if (copied) R.string.chat_link_copied else R.string.chat_link_copy), Modifier.padding(start = Spacing.sm), style = LocusType.label)
        }
    }
}

/** The sheet's explanation: why this link didn't open at once. A host that could pass for another comes first. */
internal fun linkWhy(confirm: LinkGuard.Confirm): List<UiText> {
    val reasons = confirm.reasons
    val parts = buildList {
        if (confirm.host?.let { HostDisplay.of(it).lookAlike } == true) add(UiText.Res(R.string.chat_link_why_look_alike))
        if (LinkGuard.Reason.OUTSIDE_CONTENT in reasons) {
            add(UiText.Res(R.string.chat_link_why_outside))
        }
        if (LinkGuard.Reason.LONG_DATA in reasons) {
            add(UiText.Plural(R.plurals.chat_link_why_long, confirm.dataChars))
        }
        if (LinkGuard.Reason.NOT_WEB in reasons) add(UiText.Res(R.string.chat_link_why_not_web))
    }
    return parts + UiText.Res(R.string.chat_link_why_check)
}

/** [confirm]'s address with its host in bold, brand-coloured and as [HostDisplay] shows it; the rest muted. */
@Composable
private fun highlightedUrl(confirm: LinkGuard.Confirm) = buildAnnotatedString {
    val raw = confirm.url
    val real = confirm.host
    val at = real?.let { raw.lowercase().indexOf(it, startIndex = raw.indexOf(':').coerceAtLeast(0)) } ?: -1
    val host = real?.let { HostDisplay.of(it).text }
    val url = if (at < 0 || real == null || host == null) raw else raw.substring(0, at) + host + raw.substring(at + real.length)
    val muted = SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant) // design-exception: a span inside one address, beside the highlighted host; SupportingText can't style part of a string
    if (host == null || at < 0) {
        withStyle(muted) { append(url) }
        return@buildAnnotatedString
    }
    withStyle(muted) { append(url.substring(0, at)) }
    withStyle(SpanStyle(color = Locus.colors.onCautionContainer, fontWeight = FontWeight.Bold)) { append(url.substring(at, at + host.length)) }
    withStyle(muted) { append(url.substring(at + host.length)) }
}

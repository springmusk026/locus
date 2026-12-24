package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalFailure
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.ui.UsageAction
import dev.locus.feature.chat.R

/** The agent answered the last message with an error that isn't a sign-in: its own words, Retry, Usage & limits when it's a limit, Open link. */
@Composable
internal fun FailureBanner(header: ExternalChatHeader, failure: ExternalFailure, actions: ExternalChatActions) {
    val uri = LocalUriHandler.current
    Banner(
        failure.message.ifBlank { stringResource(R.string.external_notice_failed) },
        Tone.Critical,
        Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        title = stringResource(R.string.external_failed_title, header.spec.name),
        actionsBelow = true,
        onDismiss = actions.onDismissFailure,
    ) {
        ActionRow(contentPadding = PaddingValues()) {
            Button(onClick = actions.onRetry) { Text(stringResource(R.string.external_retry)) }
            UsageAction(header.usageTarget.takeIf { failure.limit })
            failure.link?.let { link -> TextButton(onClick = { runCatching { uri.openUri(link) } }) { Text(stringResource(R.string.external_open_link)) } }
        }
    }
}

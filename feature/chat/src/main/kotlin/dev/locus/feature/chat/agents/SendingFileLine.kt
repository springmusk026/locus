package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.feature.chat.R

/**
 * A file of a message on its way to the agent (docs/design/unified-agent-chats.md, "Attachments"): the box is empty by
 * then and the message shows once its files are there, so without this a long upload looks like nothing happens. Stop
 * gives the message back. Each file is announced once, politely.
 */
@Composable
internal fun SendingFileLine(name: String, onStop: () -> Unit) {
    val stop = stringResource(R.string.external_sending_stop, name)
    Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
        WrappingStatusLine(stringResource(R.string.external_sending_file, name), Tone.Live, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
        TextButton(onClick = onStop, modifier = Modifier.semantics { contentDescription = stop }) { Text(stringResource(R.string.external_terminal_stop)) }
    }
}

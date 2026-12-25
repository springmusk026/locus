package dev.locus.core.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.model.LocalNetwork

/**
 * The one warning under an address field for plain `http://` to a public address ([LocalNetwork.cleartextWarning]); nothing
 * for any other address. Every form that takes a key and an address shows it: a provider's in Settings and setup, a
 * custom MCP server's in the Library and setup.
 */
@Composable
fun CleartextNote(url: String, modifier: Modifier = Modifier) {
    if (LocalNetwork.cleartextWarning(url) == null) return
    Text(
        stringResource(R.string.ui_cleartext_note),
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = LocusType.supporting,
        color = Locus.colors.onCautionContainer,
    )
}

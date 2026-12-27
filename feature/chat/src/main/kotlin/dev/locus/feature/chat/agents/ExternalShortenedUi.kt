package dev.locus.feature.chat.agents

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R
import dev.locus.core.model.runCatchingCancellable
import dev.locus.feature.chat.shareCopies
import dev.locus.feature.chat.tellKeysNotRead
import kotlinx.coroutines.launch
import java.io.File

/**
 * Under an item shortened for storage (docs/design/external-agents.md, "Storage"): says so, with Share full text while
 * its full text is on the phone ([fullTexts], by item key); without one (kept by an older version, a restored backup),
 * only the words. Nothing for an item kept whole. Wraps at large text sizes, the button under the words.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ShortenedNote(item: ExternalItem, fullTexts: Map<String, File>, modifier: Modifier = Modifier) {
    if (item.shortened == null) return
    val file = fullTexts[item.key]
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val feedback = Locus.feedback
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(Spacing.xs), itemVerticalAlignment = Alignment.CenterVertically) {
        SupportingText(stringResource(if (file != null) R.string.external_shortened else R.string.external_shortened_not_kept))
        if (file != null) {
            TextButton(onClick = { scope.launch { shareFullText(context, file, feedback) } }) { Text(stringResource(R.string.external_shortened_share)) }
        }
    }
}

/**
 * Offers [file] (in no-backup storage) to the share sheet as a copy in cache/exports, through the exports FileProvider.
 * The copy is scrubbed like every share (the vault's values and every key, password and token become `[redacted]`;
 * #683). Its name has the chat's id (its folder's name): items of two chats share keys. The copy goes in that
 * chat's folder of cache/exports, so deleting the chat clears it (#713).
 */
private suspend fun shareFullText(context: Context, file: File, feedback: LocusFeedback) {
    val name = "full-text-${file.parentFile?.name}-${file.name}"
    // Cancellation is rethrown: a closed screen shares nothing.
    val copy = runCatchingCancellable { shareCopies(context).copyScrubbed(file, name, file.parentFile?.name) }.getOrNull()
    if (copy == null) {
        feedback.show(context.getString(R.string.external_shortened_share_failed), Tone.Critical)
        return
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.exports", copy.file)
    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        // ClipData carries the read grant through the chooser to the target app.
        .also { it.clipData = ClipData.newRawUri(copy.file.name, uri) }
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(send, null))
        if (!copy.keysRead) tellKeysNotRead(context)
    } catch (_: ActivityNotFoundException) {
        feedback.show(context.getString(R.string.external_shortened_share_failed), Tone.Critical)
    }
}

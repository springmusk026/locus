package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.rememberCopyFeedback
import dev.locus.feature.chat.R
import kotlinx.coroutines.launch

/** The page would come back to the machine's own localhost, which the phone's browser can't reach: the command to run there instead. */
@Composable
internal fun SignInThere(spec: ExternalAgentSpec, machine: String) {
    val command = spec.desktopSignIn
    SupportingText(stringResource(if (command != null) R.string.signin_machine_body else R.string.signin_machine_body_own, spec.name, machine), style = LocusType.rowSupporting)
    command?.let { CommandToCopy(it) }
    // Signed in there, its sign-in file appears and the sheet goes on by itself.
    WorkingStatusLine(stringResource(R.string.signin_waiting_browser))
}

/** Device code: open the page, type the code there. The command notices by itself. */
@Composable
internal fun DeviceCode(url: String, code: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copied = rememberCopyFeedback()
    val clipLabel = stringResource(R.string.signin_clip_code)
    SectionLabel(stringResource(R.string.signin_step_code))
    // The code on its own line, as large as fits, so it reads at a glance when typed on another screen; Copy under it.
    CodeSurface(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            val spoken = stringResource(R.string.signin_code_spoken, code.toList().joinToString(" "))
            SelectionContainer {
                Text(
                    code,
                    style = LocusType.heroFigure,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { contentDescription = spoken },
                )
            }
            TextButton(
                onClick = {
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(android.content.ClipData.newPlainText(clipLabel, code)))
                        copied.copied()
                    }
                },
                modifier = Modifier.heightIn(min = Sizes.touchTarget),
            ) {
                Icon(if (copied.shown) LocusIcons.Check else LocusIcons.Copy, contentDescription = null, Modifier.padding(end = Spacing.xs))
                Text(stringResource(if (copied.shown) R.string.signin_code_copied else R.string.signin_copy_code))
            }
        }
    }
    SectionLabel(stringResource(R.string.signin_step_open))
    OpenPage(url, primary = true)
    WorkingStatusLine(stringResource(R.string.signin_waiting_browser))
}

/** Paste-back: open the page; it ends with a code that goes into the box. */
@Composable
internal fun PasteBack(url: String, signIn: AgentSignIn, actions: SignInActions) {
    var code by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        SupportingText(stringResource(R.string.signin_paste_body), style = LocusType.rowSupporting)
        OpenPage(url, primary = false)
        val send = { if (code.isNotBlank() && !signIn.submitted) { actions.onSubmit(code); code = "" } }
        OutlinedTextField(
            code, { code = it.replace("\n", "").take(MAX_CODE) }, Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.signin_paste_label)) },
            textStyle = LocusType.code,
            singleLine = true,
            enabled = !signIn.submitted,
            isError = signIn.refused,
            supportingText = if (signIn.refused) ({ Text(stringResource(R.string.signin_code_refused)) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onDone = { send() }),
        )
        if (signIn.submitted) {
            WorkingStatusLine(stringResource(R.string.signin_checking_code))
        } else {
            Button(onClick = send, enabled = code.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)) {
                Text(stringResource(R.string.signin_paste_submit))
            }
        }
    }
}

/** "Open auth.openai.com": the page in the browser. The command keeps running meanwhile. */
@Composable
internal fun OpenPage(url: String, primary: Boolean) {
    val uri = LocalUriHandler.current
    val label = stringResource(R.string.signin_open, hostOf(url))
    val modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)
    val open = { runCatching { uri.openUri(url) }; Unit }
    if (primary) {
        Button(onClick = open, modifier = modifier) {
            Icon(LocusIcons.OpenExternal, contentDescription = null, Modifier.padding(end = Spacing.sm))
            Text(label, maxLines = 2)
        }
    } else {
        OutlinedButton(onClick = open, modifier = modifier) {
            Icon(LocusIcons.OpenExternal, contentDescription = null, Modifier.padding(end = Spacing.sm))
            Text(label, maxLines = 2)
        }
    }
}

/** "auth.openai.com" from a sign-in link, for its button. */
internal fun hostOf(url: String): String = runCatching { java.net.URI(url).host }.getOrNull()?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: url.take(HOST_FALLBACK)

/** Longer than any vendor's code (Claude's has a "#" and runs to about 100 characters). */
private const val MAX_CODE = 2_000
private const val HOST_FALLBACK = 40

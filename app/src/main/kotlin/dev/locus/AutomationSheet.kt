package dev.locus

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.automation.AutomationRequest
import dev.locus.core.data.automation.Caller
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SupportingText

/** What the sheet shows: the request, who asked, whether automation is still off, and whether the answer leaves Locus. */
internal data class AutomationPrompt(val request: AutomationRequest, val caller: Caller, val off: Boolean, val answerGoesOut: Boolean)

/** The sheet's answers ([AutomationViewModel]). */
internal class AutomationAnswers(
    val turnOn: () -> Unit = {},
    val runOnce: () -> Unit = {},
    val always: () -> Unit = {},
    val never: () -> Unit = {},
    val decline: () -> Unit = {},
)

/** Asks whether [p] may run, or first whether automation may be on at all (docs/design/android-bridge.md). */
@Composable
internal fun AutomationSheet(p: AutomationPrompt, answers: AutomationAnswers) {
    val who = p.caller.shown
    if (p.off) {
        LocusSheet(
            title = stringResource(R.string.app_automation_off_title),
            onDismiss = answers.decline,
            action = stringResource(R.string.app_automation_turn_on),
            onAction = answers.turnOn,
        ) {
            Text(stringResource(R.string.app_automation_off_message, who, p.request.summary), style = LocusType.rowSupporting)
            TextButton(onClick = answers.decline) { Text(stringResource(DesignR.string.common_not_now)) }
        }
        return
    }
    LocusSheet(
        title = stringResource(R.string.app_automation_request_title),
        subtitle = stringResource(R.string.app_automation_from, who),
        onDismiss = answers.decline,
        action = stringResource(R.string.app_automation_run_once),
        onAction = answers.runOnce,
    ) {
        Text(stringResource(R.string.app_automation_asked, who, p.request.summary), style = LocusType.rowSupporting)
        requestTexts(p.request).forEach { (name, text) -> RequestText(name, text) }
        SectionNote(stringResource(R.string.app_automation_note))
        if (p.answerGoesOut) SectionNote(stringResource(R.string.app_automation_answer_note))
        Choices(named = p.caller.packageName != null, answers)
        if (p.caller.packageName == null) SupportingText(stringResource(R.string.app_automation_unknown_caller))
    }
}

/** Don't allow, and for an app Android named also Never and Always allow. They wrap at a large font. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choices(named: Boolean, answers: AutomationAnswers) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = answers.decline) { Text(stringResource(R.string.app_automation_deny)) }
        if (named) {
            TextButton(onClick = answers.never) { Text(stringResource(R.string.app_automation_never), color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = answers.always) { Text(stringResource(R.string.app_automation_always)) }
        }
    }
}

/** The text the app sent, by its input's name (null: the request's only text). */
internal fun requestTexts(request: AutomationRequest): List<Pair<String?, String>> = when (request) {
    is AutomationRequest.StartChat -> listOf(null to request.prompt)
    is AutomationRequest.RunWorkflow -> request.params.map { (name, value) -> name to value }
    is AutomationRequest.RunTask -> emptyList()
    is AutomationRequest.Event -> listOfNotNull(request.text?.let { null to it })
}

/** What the app sent, whole: a long [text] starts with its first [SHOWN_FIRST] characters and says how many there are. */
@Composable
private fun RequestText(name: String?, text: String) {
    var all by rememberSaveable(name) { mutableStateOf(text.length <= SHOWN_FIRST) }
    val shown = if (all) text else text.take(SHOWN_FIRST) + "…"
    Column {
        SupportingText(if (name == null) "“$shown”" else "$name: $shown")
        if (!all) TextButton(onClick = { all = true }) { Text(stringResource(R.string.app_automation_show_all, text.length)) }
    }
}

private const val SHOWN_FIRST = 600

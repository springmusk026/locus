package dev.locus

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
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
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.ui.StillCard
import dev.locus.core.ui.pressedOnceStill
import dev.locus.core.ui.rememberStillCard
import dev.locus.core.ui.standsStill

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
    // The other app chose when this comes up, and the request takes the place of the question before it.
    val still = rememberStillCard(p.request to p.off)
    if (p.off) {
        LocusSheet(title = stringResource(R.string.app_automation_off_title), onDismiss = answers.decline) {
            Column(Modifier.standsStill(still), verticalArrangement = Arrangement.spacedBy(Spacing.lg)) {
                Text(stringResource(R.string.app_automation_off_message, p.caller.shown, p.request.summary), style = LocusType.body)
                JoinedButtons(
                    quiet = ButtonSpec(stringResource(DesignR.string.common_not_now), answers.decline),
                    main = ButtonSpec(stringResource(R.string.app_automation_turn_on), { still.answer(answers.turnOn) }),
                    modifier = Modifier.pressedOnceStill(still),
                )
            }
        }
    } else {
        RequestSheet(p, answers, still)
    }
}

/** The request itself. Its answers for good stand under the card, above the notes, so none lies where "Turn on" was. */
@Composable
private fun RequestSheet(p: AutomationPrompt, answers: AutomationAnswers, still: StillCard) {
    LocusSheet(title = stringResource(R.string.app_automation_request_title), onDismiss = answers.decline) {
        // Another app waits for an answer: amber, as every request in Locus.
        StateSurface(Tone.Caution, Modifier.standsStill(still)) {
            RequestHeader(p)
            requestTexts(p.request).forEach { (name, text) -> RequestText(name, text) }
            JoinedButtons(
                quiet = ButtonSpec(stringResource(R.string.app_automation_deny), answers.decline),
                main = ButtonSpec(stringResource(R.string.app_automation_run_once), { still.answer(answers.runOnce) }),
                modifier = Modifier.padding(top = Spacing.lg).pressedOnceStill(still),
            )
        }
        // Only for an app Android named: these answer every later request of its.
        if (p.caller.packageName != null) {
            ActionRow(Modifier.pressedOnceStill(still)) {
                TextButton(onClick = { still.answer(answers.never) }) { Text(stringResource(R.string.app_automation_never), color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = { still.answer(answers.always) }) { Text(stringResource(R.string.app_automation_always)) }
            }
        } else {
            SupportingText(stringResource(R.string.app_automation_unknown_caller))
        }
        SectionNote(stringResource(R.string.app_automation_note))
        if (p.answerGoesOut) SectionNote(stringResource(R.string.app_automation_answer_note))
    }
}

/** Who asked for what. The app's own name can be anything, so the package Android vouches for stands under it. */
@Composable
private fun RequestHeader(p: AutomationPrompt) {
    val known = p.caller.packageName
    val name = p.caller.label?.takeIf { it.isNotBlank() && known != null } ?: p.caller.shown
    val asked = stringResource(R.string.app_automation_asked, name, p.request.summary)
    StateHeader(
        title = if (known == null) asked.replaceFirstChar(Char::titlecase) else asked,
        tone = Tone.Caution,
        below = known?.takeIf { it != name },
        icon = LocusIcons.Plug,
    )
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
    Column(Modifier.padding(top = Spacing.md)) {
        Text(if (name == null) "“$shown”" else "$name: $shown", style = LocusType.body)
        if (!all) TextButton(onClick = { all = true }) { Text(stringResource(R.string.app_automation_show_all, text.length)) }
    }
}

private const val SHOWN_FIRST = 600

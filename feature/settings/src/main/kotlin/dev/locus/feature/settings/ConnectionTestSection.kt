package dev.locus.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.color
import dev.locus.core.llm.CheckOutcome
import dev.locus.core.llm.CheckResult
import dev.locus.core.llm.ConnectionProblem
import dev.locus.core.model.ProviderConfig
import dev.locus.core.ui.UsageLink
import dev.locus.core.ui.UsageTarget
import dev.locus.core.ui.asString

/**
 * Test connection in the provider editor (docs/design/test-connection.md): what it costs, said before the button
 * is tapped; why it can't run when it can't ([block]); while it runs, a spinner; then one row per check, passed,
 * failed or not run, each in plain words. The button runs it again after a result.
 */
@Composable
internal fun ConnectionTestSection(
    config: ProviderConfig,
    state: ConnectionTestState,
    block: TestBlock?,
    onRun: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val running = state == ConnectionTestState.Running
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        SectionLabel(stringResource(R.string.settings_models_test_title))
        SupportingText(stringResource(R.string.settings_models_test_caption))
        OutlinedButton(onClick = onRun, enabled = block == null && !running) {
            if (running) {
                InlineSpinner(size = IconSize.small)
                Spacer(Modifier.size(Spacing.sm))
            }
            Text(stringResource(if (state is ConnectionTestState.Idle || running) R.string.settings_models_test_run else R.string.settings_models_test_again))
        }
        // Why the button is off; a result from before stays below it.
        if (block != null) SupportingText(stringResource(block.textRes))
        TestResults(config, state)
        // Out of credit or rate limited: what's left is on Usage & limits, at this provider.
        if (state is ConnectionTestState.Done && state.report.checks.any { it.problem in LIMIT_PROBLEMS }) UsageLink(UsageTarget(config.id))
    }
}

private val LIMIT_PROBLEMS = setOf(ConnectionProblem.QUOTA, ConnectionProblem.RATE_LIMITED)

@Composable
private fun TestResults(config: ProviderConfig, state: ConnectionTestState) {
    val live = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    when (state) {
        ConnectionTestState.Idle -> Unit
        ConnectionTestState.Running -> JoinedList(live) {
            piece {
                ListRow(
                    title = stringResource(R.string.settings_models_test_running),
                    subtitle = stringResource(R.string.settings_models_test_running_note),
                    subtitleMaxLines = 2,
                    leading = { InlineSpinner(contentDescription = null) },
                )
            }
        }
        is ConnectionTestState.Done -> JoinedList(live) {
            state.report.checks.forEach { check ->
                piece { CheckRow(check, config) }
            }
        }
        is ConnectionTestState.NotRun -> ProblemCard(state.problem.asString(), live)
        is ConnectionTestState.Failed -> ProblemCard(
            state.message?.let { stringResource(R.string.settings_models_test_error, it) } ?: stringResource(R.string.settings_models_test_gone),
            live,
        )
    }
}

@Composable
private fun ProblemCard(text: String, modifier: Modifier = Modifier) {
    JoinedList(modifier) {
        piece {
            ListRow(
                title = stringResource(R.string.settings_models_test_not_run),
                subtitle = text,
                subtitleMaxLines = Int.MAX_VALUE,
                leading = { Icon(LocusIcons.Alert, contentDescription = null, tint = Tone.Critical.color(), modifier = Modifier.size(IconSize.medium)) },
            )
        }
    }
}

@Composable
private fun CheckRow(result: CheckResult, config: ProviderConfig) {
    val label = stringResource(
        when (result.outcome) {
            CheckOutcome.PASS -> R.string.settings_models_test_pass
            CheckOutcome.FAIL -> R.string.settings_models_test_fail
            CheckOutcome.SKIPPED -> R.string.settings_models_test_not_checked
        },
    )
    val (icon, tone) = when (result.outcome) {
        CheckOutcome.PASS -> LocusIcons.Check to Tone.Live
        CheckOutcome.FAIL -> LocusIcons.Alert to Tone.Critical
        CheckOutcome.SKIPPED -> LocusIcons.Skip to Tone.Neutral
    }
    ListRow(
        title = stringResource(CHECK_TITLES.getValue(result.check)),
        subtitle = result.text(LocalResources.current, config),
        subtitleMaxLines = Int.MAX_VALUE,
        titleMaxLines = 2,
        leading = { Icon(icon, contentDescription = label, tint = tone.color(), modifier = Modifier.size(IconSize.medium)) },
    )
}

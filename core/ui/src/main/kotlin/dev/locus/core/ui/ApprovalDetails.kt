package dev.locus.core.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.directionShown

/**
 * The card's Details: where it runs, why it asks where Locus knows it and the card hasn't said it, why it can't be
 * remembered, then every argument the words don't cover as the tool gave it, with the tool's name.
 */
@Composable
internal fun ApprovalDetails(request: ApprovalRequest, modifier: Modifier = Modifier) = Column(modifier.fillMaxWidth()) {
    val resources = LocalResources.current
    val place = remember(request) { commandPlace(request) }
    if (place != null) {
        Fact(R.string.ui_approval_fact_where, place.machine ?: stringResource(R.string.ui_approval_fact_phone))
        Fact(R.string.ui_approval_fact_folder, place.folder ?: place.project ?: stringResource(R.string.ui_approval_workspace))
    }
    // A plain Ask: nothing else made it ask. What did (outside content, a rule, the reviewer) stands on the card itself.
    val plain = request.flags?.isEmpty() == true && request.reviewerNote == null && remember(request, resources) { approvalSays(resources, request).reasons.isEmpty() }
    if (plain) Fact(R.string.ui_approval_fact_why, stringResource(R.string.ui_approval_fact_why_set))
    request.rememberNote?.takeIf { request.remember == null }?.let { Fact(R.string.ui_approval_fact_once, it) }
    if (argumentsLeft(request)) {
        Column(Modifier.padding(top = Spacing.xs)) { ApprovalArguments(request) }
    } else {
        Fact(R.string.ui_approval_fact_tool, request.toolName)
    }
}

@Composable
private fun Fact(label: Int, value: String) = KeyValueRow(stringResource(label), directionShown(value), dense = true, valueMaxLines = Int.MAX_VALUE)

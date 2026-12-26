package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.OldestVersion
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.formatDateTime
import dev.locus.feature.chat.R
import java.time.LocalDate
import java.time.ZoneId

/** What this agent has to be at least, when [version] is older; null when it's new enough or not known (docs/design/external-agents.md, "Versions that stop working"). */
internal fun ExternalAgentSpec.outgrown(version: String?): OldestVersion? = oldest?.takeIf { it.isAfter(version) }

@Composable
private fun OldestVersion.day(skeleton: String): String = ZoneId.systemDefault().let { formatDateTime(from.atStartOfDay(it).toInstant().toEpochMilli(), skeleton, it) }

/** Under an agent's row: it needs an update, and by when; [places] where, when that isn't only this phone. */
@Composable
internal fun OldVersionLine(oldest: OldestVersion, places: List<String> = emptyList(), today: LocalDate = LocalDate.now()) {
    val what = if (oldest.begun(today)) stringResource(R.string.agents_old_line_after) else stringResource(R.string.agents_old_line_before, oldest.day(DateSkeleton.DAY_MONTH_YEAR))
    WrappingStatusLine(listOfNotNull(what, places.joinToString(", ").ifEmpty { null }).joinToString(" · "), Tone.Caution, maxLines = LINES)
}

/** Enough for the date and a few machines at a large font. */
private const val LINES = 6

/** [OldVersionLine] for [row] in the list: the phone's agent and those on machines, as Locus last heard them. */
@Composable
internal fun OldVersionsOf(row: AgentRow, where: AgentWhere) {
    val oldest = row.spec.oldest ?: return
    val onPhone = row.outgrown != null
    val machines = where.outgrown(row.spec)
    if (!onPhone && machines.isEmpty()) return
    val phone = stringResource(R.string.agents_where_this_phone)
    OldVersionLine(oldest, if (machines.isEmpty()) emptyList() else listOfNotNull(phone.takeIf { onPhone }) + machines)
}

/** The phone's copy is too old. Only where it's there: a version heard before it went says nothing. */
internal val AgentRow.outgrown: OldestVersion? get() = spec.outgrown(version).takeIf { phoneReady(this) }

/** The machines where [spec] was last heard to be too old. */
internal fun AgentWhere.outgrown(spec: ExternalAgentSpec): List<String> =
    machines.filter { spec.outgrown(states[MachineAgent(spec.id, it.hostId)]?.version) != null }.map { it.alias }

/**
 * The agent, at [version], is too old from a day its vendor gave: what stops, and since or from when. [onUpdate] installs
 * the documented version over it, on [machine] or (null) the phone; without it the caller shows the command to run by hand.
 */
@Composable
internal fun OldVersionBanner(
    spec: ExternalAgentSpec,
    version: String,
    oldest: OldestVersion,
    modifier: Modifier = Modifier,
    machine: String? = null,
    onUpdate: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    today: LocalDate = LocalDate.now(),
) {
    val day = oldest.day(DateSkeleton.FULL_DATE)
    val (title, body) = when (oldest.why) {
        OldestVersion.Why.AUTO_MODE -> if (oldest.begun(today)) {
            stringResource(R.string.agents_old_title_after, spec.name) to stringResource(R.string.agents_old_body_after, day, oldest.version, version)
        } else {
            stringResource(R.string.agents_old_title_before, spec.name, day) to stringResource(R.string.agents_old_body_before, day, oldest.version, version)
        }
    }
    Banner(
        body, Tone.Caution, modifier, title = title, actionsBelow = true, onDismiss = onDismiss,
        actions = onUpdate?.let { update ->
            {
                ActionRow(contentPadding = PaddingValues()) {
                    Button(onClick = update) { Text(machine?.let { stringResource(R.string.agents_old_update_on, it) } ?: stringResource(R.string.external_modes_update)) }
                }
            }
        },
    )
}

/**
 * [OldVersionBanner] in a chat, until it's closed there. On a computer the command it runs is under it, to copy where
 * Locus may not run commands.
 */
@Composable
internal fun ChatOldVersion(header: ExternalChatHeader, version: String, actions: ExternalChatActions) {
    val oldest = header.spec.outgrown(version) ?: return
    var closed by rememberSaveable(version) { mutableStateOf(false) }
    if (closed) return
    val can = installableHere(header)
    val inset = Modifier.padding(horizontal = Spacing.lg)
    OldVersionBanner(
        header.spec, version, oldest, inset.padding(vertical = Spacing.xs),
        machine = header.machine, onUpdate = actions.onInstall.takeIf { can }, onDismiss = { closed = true },
    )
    if (header.where is ExternalWhere.Ssh && header.spec.desktopInstall.isNotBlank()) {
        if (can) CommandBlock(header.spec.desktopInstall, inset, wrap = true) else Column(inset, verticalArrangement = Arrangement.spacedBy(Spacing.sm)) { CommandToCopy(header.spec.desktopInstall) }
    }
}

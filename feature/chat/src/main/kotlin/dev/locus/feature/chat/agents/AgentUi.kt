package dev.locus.feature.chat.agents

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.BrandLogo
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.LogoTile
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R

/** The agent's own mark (docs/design/external-agents.md, "Logos"); null for a custom agent. */
internal fun agentLogo(id: String): BrandLogo? = when (id) {
    "claude-acp" -> BrandLogo.AgentClaude
    "codex-acp" -> BrandLogo.AgentCodex
    "gemini" -> BrandLogo.AgentGemini
    "opencode" -> BrandLogo.AgentOpenCode
    "kiro" -> BrandLogo.AgentKiro
    "github-copilot-cli" -> BrandLogo.AgentCopilot
    "antigravity-acp" -> BrandLogo.AgentAntigravity
    else -> null
}

/** The agent's logo on the neutral round tile; a custom agent gets the terminal icon. Decorative: the name is beside it. */
@Composable
internal fun AgentLogo(spec: ExternalAgentSpec, modifier: Modifier = Modifier, size: Dp = IconSize.tile) = AgentLogo(spec.id, modifier, size)

/** [AgentLogo] by the agent's id, for lists that know only that (home's agent chats). */
@Composable
internal fun AgentLogo(agentId: String, modifier: Modifier = Modifier, size: Dp = IconSize.tile) {
    val logo = agentLogo(agentId)
    if (logo != null) LogoTile(logo, modifier, size) else IconTile(LocusIcons.Terminal, modifier, size = size)
}

/** The status chip's words and tone. */
@Composable
internal fun statusLabel(status: AgentPhoneStatus): Pair<String, Tone> = when (status) {
    AgentPhoneStatus.CHECKING, AgentPhoneStatus.CHECKING_SIGN_IN -> stringResource(R.string.agents_status_checking) to Tone.Neutral
    AgentPhoneStatus.LINUX_MISSING -> stringResource(R.string.agents_status_linux_missing) to Tone.Neutral
    AgentPhoneStatus.DESKTOP_ONLY -> stringResource(R.string.agents_status_desktop_only) to Tone.Neutral
    AgentPhoneStatus.NOT_INSTALLED -> stringResource(R.string.agents_status_not_installed) to Tone.Neutral
    AgentPhoneStatus.INSTALLED -> stringResource(R.string.agents_status_installed) to Tone.Brand
    AgentPhoneStatus.NEEDS_SIGN_IN -> stringResource(R.string.agents_status_needs_sign_in) to Tone.Caution
    AgentPhoneStatus.READY -> stringResource(R.string.agents_status_ready) to Tone.Live
    AgentPhoneStatus.READY_NO_SIGN_IN -> stringResource(R.string.agents_status_ready_free) to Tone.Live
    AgentPhoneStatus.RUNNING -> stringResource(R.string.agents_status_running) to Tone.Live
}

/**
 * [statusLabel] for a chip at a row's end, which has less than half the row: there "Ready · free models" was cut, so the
 * chip says "Ready" and the row says the rest under its title ([FreeModelsLine]).
 */
@Composable
internal fun statusChip(status: AgentPhoneStatus): Pair<String, Tone> = statusLabel(if (status == AgentPhoneStatus.READY_NO_SIGN_IN) AgentPhoneStatus.READY else status)

/** Under a row's title: the agent is ready without a sign-in, on its own free models. Wraps, so it's never cut. */
@Composable
internal fun FreeModelsLine() {
    SupportingText(stringResource(R.string.agents_free_models), style = LocusType.rowSupporting)
}

/** Where an agent can run, in one line for its row: a withdrawn agent that isn't on the phone ([withdrawnHere]) only on a computer. */
@Composable
internal fun whereLine(row: AgentRow): String = when {
    row.spec.custom -> row.spec.command
    row.withdrawnHere -> stringResource(R.string.agents_where_computer_only)
    row.spec.runsOnPhone -> stringResource(R.string.agents_where_phone_or_computer)
    else -> stringResource(R.string.agents_where_computer_only)
}

/** "This phone", or "On mac-mini · /home/sam/app"; [short]: "mac-mini · app", for beside a machine's icon. */
@Composable
internal fun placeLine(place: AgentPlace, where: AgentWhere, short: Boolean = false): String {
    val host = place.hostId ?: return stringResource(R.string.agents_where_this_phone)
    val on = where.machine(host)?.let { if (short) it.alias else stringResource(R.string.agents_where_on_machine, it.alias) } ?: stringResource(R.string.agents_where_removed)
    return listOfNotNull(on, where.folderOf(place)?.let { if (short) it.substringAfterLast('/') else it }).joinToString(" · ")
}

/** "This phone" or "On mac-mini", for the chat's header; a machine taken out of Settings has no name left. */
@Composable
internal fun whereLabel(where: ExternalWhere): String = when (where) {
    is ExternalWhere.Phone -> stringResource(R.string.agents_where_this_phone)
    is ExternalWhere.Ssh -> if (where.hostLabel.isEmpty()) stringResource(R.string.agents_where_removed) else stringResource(R.string.agents_where_on_machine, where.hostLabel)
}

/**
 * A command to copy or run, in the code font on the code surface; scrolls sideways rather than wrapping.
 * [wrap]: program output, read whole rather than scrolled.
 */
@Composable
internal fun CommandBlock(command: String, modifier: Modifier = Modifier, wrap: Boolean = false) {
    CodeSurface(modifier.fillMaxWidth()) {
        SupportingText(
            command,
            (if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())).padding(horizontal = Spacing.md, vertical = Spacing.sm),
            style = LocusType.code,
            softWrap = wrap,
        )
    }
}

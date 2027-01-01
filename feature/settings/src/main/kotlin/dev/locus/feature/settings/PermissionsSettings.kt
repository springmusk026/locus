package dev.locus.feature.settings

import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.disclosureTurn
import androidx.annotation.StringRes
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SettingsLinkIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.locus.core.designsystem.Accent
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.isLargeFont
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.codeSpans
import dev.locus.core.designsystem.localizedToolLabel
import dev.locus.core.designsystem.accentFor
import androidx.compose.material3.TextButton
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ExactCall
import dev.locus.core.model.RememberedApproval
import dev.locus.core.ui.exactCallText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.ToolPolicy
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SwitchRow
import android.content.res.Resources
import androidx.compose.ui.platform.LocalResources
import dev.locus.core.model.SettingsDestination

/** Per-tool permissions, grouped by kind of tool. */
@Composable
internal fun PermissionsSettings(
    state: SettingsUiState,
    onBack: () -> Unit,
    onSetPolicy: (ToolRow, ToolPolicy) -> Unit,
    onSetReviewerMode: (ReviewerMode) -> Unit = {},
    onSetReviewerOutward: (Boolean) -> Unit = {},
    auto: AutoActions = AutoActions(),
    onRevoke: (String) -> Unit = {},
    /** Undo for a revoke: the rule comes back as it was. */
    onRestore: (RememberedApproval) -> Unit = {},
    /** The reviewer's model's retirement warning's Switch: it is the helper model, so that is what changes. */
    onSwitchRetiring: (RetiringModel) -> Unit = {},
) {
    SettingsPageScaffold(stringResource(R.string.settings_permissions_title), onBack) {
        item { AutoCard(state, auto) }
        // Auto brings its own rules, so the reviewer's other settings show only without it.
        if (!state.auto) {
            item { SectionLabel(stringResource(R.string.settings_permissions_reviewer_section), Modifier.setting(Setting.Reviewer), large = true) }
            item { ReviewerCard(state, onSetReviewerMode, onSetReviewerOutward) }
        }
        // The reviewer runs on the helper model chosen by hand: the same warning as on its page.
        state.retirements.helper?.takeIf { state.reviewerMode != ReviewerMode.OFF }?.let { notice ->
            item { HelperModelRetirement(notice, state.reviewerMode, onSwitch = onSwitchRetiring) }
        }
        item {
            SectionNote(
                stringResource(if (state.auto) R.string.settings_permissions_auto_note else R.string.settings_permissions_reviewer_note),
                NotePadding,
            )
        }
        item { SectionLabel(stringResource(R.string.settings_permissions_tools_section), Modifier.setting(Setting.Tools), large = true) }
        item { SectionNote(stringResource(if (state.auto) R.string.settings_permissions_tools_note_auto else R.string.settings_permissions_tools_note), Modifier.padding(top = Spacing.md, start = 0.dp)) }
        item {
            val groups = state.tools.groupBy { accentFor(it.name).first }.toSortedMap(compareBy { it.ordinal })
            JoinedList {
                groups.entries.forEach { (accent, tools) ->
                    piece { PermissionGroup(accent, tools, state.auto, onSetPolicy) }
                }
            }
        }
        if (!state.auto) item { SectionNote(stringResource(R.string.settings_permissions_always_ask_note), NotePadding) }
        item { SectionLabel(stringResource(R.string.settings_permissions_remembered_section), Modifier.setting(Setting.Remembered), large = true) }
        item { RememberedCard(state.remembered, onRevoke, onRestore) }
        item {
            SectionNote(
                stringResource(R.string.settings_permissions_remembered_note),
                NotePadding,
            )
        }
    }
}

/**
 * The remembered approvals, each with Revoke. A revoke is at once, with Undo on the message after it,
 * since revoking only makes Locus ask again and putting the rule back is exact.
 */
@Composable
private fun RememberedCard(rules: List<RememberedApproval>, onRevoke: (String) -> Unit, onRestore: (RememberedApproval) -> Unit) {
    val feedback = Locus.feedback
    val revoked = stringResource(R.string.settings_permissions_revoked)
    val undo = stringResource(dev.locus.core.designsystem.R.string.common_undo)
    JoinedList {
        if (rules.isEmpty()) {
            piece { ListRow(title = stringResource(R.string.settings_permissions_remembered_empty_title), subtitle = stringResource(R.string.settings_permissions_remembered_empty_subtitle)) }
        }
        rules.forEach { rule ->
            piece {
                val icon = accentFor(rule.tool).second
                ListRow(
                    title = rememberedTitle(LocalResources.current, rule),
                    subtitle = rememberedSubtitle(LocalResources.current, rule, System.currentTimeMillis()),
                    titleMaxLines = 3,
                    subtitleMaxLines = 2,
                    leading = { ShapedIcon(icon) },
                    trailing = {
                        TextButton(onClick = {
                            onRevoke(rule.id)
                            feedback.show(revoked, action = undo, onAction = { onRestore(rule) })
                        }) { Text(stringResource(R.string.settings_permissions_revoke)) }
                    },
                )
            }
        }
    }
}

/**
 * What a remembered rule lets Locus do, in the tool's own words (toolLabel): "Run ./gradlew test …"
 * with the command in the code font, "Write files in src/main/", "Open github.com".
 */
internal fun rememberedTitle(res: Resources, rule: RememberedApproval): AnnotatedString {
    val text = rememberedTitleText(res, rule)
    // toolLabel marks the command with backticks; only a command's, since a folder or site could hold one.
    return if (rule.kind == ApprovalScopeKind.COMMAND) codeSpans(text) else AnnotatedString(text)
}

// The tool's verb comes from its tool step's words in the user's language (localizedToolLabel, the same
// phrase core/model's toolLabel says in English); the words Locus puts into it ("files in", "any machine")
// come from resources too, and the rule's own value (a command, folder or site) stays as it is.
private fun rememberedTitleText(res: Resources, rule: RememberedApproval): String {
    fun label(vararg args: Pair<String, String>): String =
        localizedToolLabel(res, rule.tool, JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) }).toString(), done = false)
    return when (rule.kind) {
        ApprovalScopeKind.COMMAND -> label("command" to "${rule.value}\u00A0…", "host" to res.getString(R.string.settings_permissions_remembered_any_machine))
        ApprovalScopeKind.FOLDER -> {
            val files = if (rule.value.isEmpty()) {
                res.getString(R.string.settings_permissions_remembered_files_top)
            } else {
                res.getString(R.string.settings_permissions_remembered_files_in, "${rule.value}/")
            }
            // The tool's verb ("Write", "Edit", "Delete") with the folder's files in place of one path.
            label("path" to FOLDER_SLOT, "from" to FOLDER_SLOT).replace(FOLDER_SLOT, files)
        }
        ApprovalScopeKind.SITE -> siteTitle(res, rule.value) { label("url" to it) }
        ApprovalScopeKind.VALUE -> ExactCall.read(rule.value)?.let { exactCallText(res, label("connector" to it.connector, "tool" to it.tool), it) } ?: label()
        ApprovalScopeKind.RECIPIENT -> label("to" to rule.value, "number" to rule.value)
        // "12:Personal": the calendar's name after its id.
        ApprovalScopeKind.CALENDAR -> {
            val name = rule.value.substringAfter(':', "").ifEmpty { res.getString(R.string.settings_permissions_remembered_your_calendar) }
            res.getString(
                if (rule.tool == dev.locus.core.model.DeviceIntegrations.CALENDAR_UPDATE) R.string.settings_permissions_remembered_calendar_change else R.string.settings_permissions_remembered_calendar_add,
                name,
            )
        }
    }
}

/** A site's rule; fetch_url's carry the method first ("GET https://api.github.com"). */
private fun siteTitle(res: Resources, value: String, label: (String) -> String): String {
    val method = value.substringBefore(' ', "").takeIf { it.isNotEmpty() && it.all(Char::isUpperCase) } ?: return label(value)
    return res.getString(R.string.settings_permissions_remembered_with_method, label(value.substringAfter(' ')), method)
}

/** Stands for the folder while the sentence is made. In plain characters: one that can't be seen would be written out ([dev.locus.core.designsystem.directionShown]). */
private const val FOLDER_SLOT = "{folder}"

/** Where and how long it applies: "This chat only", "Always · 12 days left", plus "in its project" when made in one. */
internal fun rememberedSubtitle(res: Resources, rule: RememberedApproval, now: Long): String {
    val expires = rule.expiresAt
    val span = when {
        rule.conversationId != null -> res.getString(R.string.settings_permissions_remembered_this_chat)
        expires == null -> res.getString(R.string.settings_permissions_remembered_always)
        else -> {
            val days = (expires - now) / (24L * 60 * 60 * 1000)
            if (days < 1) {
                res.getString(R.string.settings_permissions_remembered_ends_today)
            } else {
                res.getQuantityString(R.plurals.settings_permissions_remembered_days_left, days.toInt(), days.toInt())
            }
        }
    }
    return if (rule.projectId != null) res.getString(R.string.settings_permissions_remembered_in_project, span) else span
}

/** Auto is on ([ReviewerMode.AUTO]). */
private val SettingsUiState.auto: Boolean get() = reviewerMode == ReviewerMode.AUTO

@Composable
private fun reviewerLabels() = listOf(
    stringResource(R.string.settings_permissions_reviewer_off),
    stringResource(R.string.settings_permissions_reviewer_asks),
    stringResource(R.string.settings_permissions_reviewer_all),
)

/** What the Auto card does: turn it on or off, hand it the tools set to Ask, and take that back. */
class AutoActions(val set: (Boolean) -> Unit = {}, val letDecide: () -> Unit = {}, val askAgain: (Set<String>) -> Unit = {})

/** Auto: whether the agent works without calling the user, and the tools that still ask because the user said so. */
@Composable
private fun AutoCard(state: SettingsUiState, actions: AutoActions) {
    val asked = state.tools.filter { !it.isDefault && it.policy == ToolPolicy.ASK }.map { it.name }.toSet()
    val feedback = Locus.feedback
    val done = stringResource(R.string.settings_permissions_auto_let_done)
    val undo = stringResource(dev.locus.core.designsystem.R.string.common_undo)
    JoinedList {
        piece {
            SwitchRow(
                title = stringResource(R.string.settings_permissions_auto_title),
                checked = state.auto,
                onCheckedChange = actions.set,
                modifier = Modifier.setting(Setting.Auto),
                subtitle = stringResource(R.string.settings_permissions_auto_subtitle),
                icon = LocusIcons.Play,
            )
        }
        if (state.auto && asked.isNotEmpty()) {
            piece {
                ListRow(
                    title = pluralStringResource(R.plurals.settings_permissions_auto_asked, asked.size, asked.size),
                    titleMaxLines = 3,
                    trailing = {
                        TextButton(onClick = { actions.letDecide(); feedback.show(done, action = undo, onAction = { actions.askAgain(asked) }) }) {
                            Text(stringResource(R.string.settings_permissions_auto_let))
                        }
                    },
                )
            }
        }
    }
}

/** The reviewer's mode, the model it runs on, and whether it may approve outward-facing actions. */
@Composable
private fun ReviewerCard(state: SettingsUiState, onSetMode: (ReviewerMode) -> Unit, onSetOutward: (Boolean) -> Unit) {
    ChoiceRow(stringResource(R.string.settings_permissions_reviewer_section), reviewerLabels(), selected = state.reviewerMode.ordinal, onSelect = { onSetMode(ReviewerMode.entries[it]) })
    JoinedList(Modifier.padding(top = Spacing.sm)) {
        piece {
            Column(Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                val resources = LocalResources.current
                val reviewerHint = reviewerModeHint(resources, state.reviewerMode, reviewerModelLabel(resources, state))
                SupportingText(
                    reviewerHint,
                )
                // "… set a helper model in Settings → Helper model & extras": a link there.
                SettingsLinkIn(reviewerHint, destination = SettingsDestination.Extras.takeIf { state.reviewerMode != ReviewerMode.OFF && reviewerHelper(state) == null })
            }
        }
        if (state.reviewerMode != ReviewerMode.OFF) {
            piece {
                SwitchRow(
                    title = stringResource(R.string.settings_permissions_outward_title),
                    checked = state.reviewerApprovesOutward,
                    onCheckedChange = onSetOutward,
                    subtitle = stringResource(R.string.settings_permissions_outward_subtitle),
                    icon = LocusIcons.Globe,
                )
            }
        }
    }
}

private fun reviewerModeHint(res: Resources, mode: ReviewerMode, model: String): String = when (mode) {
    ReviewerMode.OFF -> res.getString(R.string.settings_permissions_reviewer_hint_off)
    ReviewerMode.REVIEW_ASKS -> res.getString(R.string.settings_permissions_reviewer_hint_asks, model)
    ReviewerMode.REVIEW_ALL_BUT_READS, ReviewerMode.AUTO -> res.getString(R.string.settings_permissions_reviewer_hint_all, model)
}

/** The helper model's provider, or null when there is none and each chat's own model reviews. */
private fun reviewerHelper(state: SettingsUiState) = state.providers.firstOrNull { it.config.id == state.helperProviderId }?.config

/** The model that does the reviewing: the helper model, or each chat's own. */
internal fun reviewerModelLabel(res: Resources, state: SettingsUiState): String {
    val helper = reviewerHelper(state) ?: return res.getString(R.string.settings_permissions_reviewer_own_model)
    return res.getString(R.string.settings_summary_join, helper.name, dev.locus.core.model.ModelNames.display(state.helperModel.ifBlank { helper.model }))
}

/** What a group of tools is called, on the page and in Settings' search. */
@StringRes
internal fun groupTitle(accent: Accent): Int = when (accent) {
    Accent.Files -> R.string.settings_permissions_group_files
    Accent.Web -> R.string.settings_permissions_group_web
    Accent.Linux -> R.string.settings_permissions_group_linux
    Accent.Memory -> R.string.settings_permissions_group_memory
    Accent.Device -> R.string.settings_permissions_group_device
    Accent.Connector -> R.string.settings_permissions_group_connector
    Accent.Agent -> R.string.settings_permissions_group_other
}

@Composable
private fun policyLabels() = listOf(
    stringResource(R.string.settings_permissions_policy_allow),
    stringResource(R.string.settings_permissions_policy_ask),
    stringResource(R.string.settings_permissions_policy_deny),
)

/** One kind of tool, collapsed to a summary; open it to set each tool or the whole group at once. */
@Composable
private fun PermissionGroup(accent: Accent, tools: List<ToolRow>, auto: Boolean, onSetPolicy: (ToolRow, ToolPolicy) -> Unit) {
    var expanded by rememberSaveable(accent.name) { mutableStateOf(false) }
    val byAuto = if (auto) tools.count { it.autoDecides } else 0
    val counts = tools.filterNot { auto && it.autoDecides }.groupingBy { it.policy }.eachCount()
    Column {
        ListRow(
            title = stringResource(groupTitle(accent)),
            modifier = Modifier.settingAnchor(Setting.tools(accent)),
            subtitle = policySummary(tools.size, counts, byAuto),
            titleMaxLines = 2,
            subtitleMaxLines = 2,
            onClick = { expanded = !expanded },
            leading = { ShapedIcon(accentFor(tools.first().name).second) },
            trailing = { OpenArrow(expanded) },
        )
        AnimatedVisibility(expanded) {
            Column(Modifier.padding(bottom = Spacing.md)) {
                val shared = tools.map { it.policy.takeUnless { _ -> auto && it.autoDecides } }.distinct().singleOrNull()
                val all = stringResource(R.string.settings_permissions_all_tools, tools.size)
                // One tool's choices are open at a time.
                var open by rememberSaveable { mutableStateOf<String?>(null) }
                Column(Modifier.padding(horizontal = Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(all, style = LocusType.label)
                    ChoiceRow(all, policyLabels(), selected = shared?.ordinal ?: -1, onSelect = { i -> tools.forEach { onSetPolicy(it, ToolPolicy.entries[i]) } }, onCard = true)
                }
                tools.forEach { tool ->
                    ToolPolicyRow(tool, auto && tool.autoDecides, tool.name == open, { open = tool.name.takeIf { it != open } }, onSetPolicy)
                }
            }
        }
    }
}

/** "All 8 allowed", or "6 allowed · 2 ask first". */
@Composable
internal fun policySummary(total: Int, counts: Map<ToolPolicy, Int>, byAuto: Int = 0): String =
    counts.keys.singleOrNull()?.takeIf { byAuto == 0 }?.let {
        pluralStringResource(
            when (it) {
                ToolPolicy.ALLOW -> R.plurals.settings_permissions_all_allowed
                ToolPolicy.ASK -> R.plurals.settings_permissions_all_ask
                ToolPolicy.DENY -> R.plurals.settings_permissions_all_blocked
            },
            total,
            total,
        )
    } ?: summaryJoin(
        ToolPolicy.entries.mapNotNull { p ->
            counts[p]?.let {
                pluralStringResource(
                    when (p) {
                        ToolPolicy.ALLOW -> R.plurals.settings_permissions_count_allowed
                        ToolPolicy.ASK -> R.plurals.settings_permissions_count_ask
                        ToolPolicy.DENY -> R.plurals.settings_permissions_count_blocked
                    },
                    it,
                    it,
                )
            }
        } + listOfNotNull(byAuto.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.settings_permissions_count_auto, it, it) }),
    )

/**
 * One tool and what it may do, as a quiet word; only Ask and Deny have a colour. A tap opens the three choices under it.
 * At a large font [ChoiceRow] is such a row itself, so it stands under the name as it is.
 */
@Composable
private fun ToolPolicyRow(tool: ToolRow, byAuto: Boolean, open: Boolean, onOpen: () -> Unit, onSetPolicy: (ToolRow, ToolPolicy) -> Unit) {
    val auto = if (byAuto) stringResource(R.string.settings_permissions_auto_decides) else null
    val name = AnnotatedString(tool.name, LocusType.mono.toSpanStyle())
    val large = isLargeFont()
    ListRow(
        title = name,
        subtitle = auto,
        subtitleMaxLines = 3,
        titleMaxLines = 2,
        onClick = onOpen.takeUnless { large },
        trailing = if (large) null else ({ PolicyState(tool.policy.takeUnless { byAuto }, open) }),
    )
    AnimatedVisibility(open || large) {
        ChoiceRow(
            tool.name,
            policyLabels(),
            selected = if (byAuto) -1 else tool.policy.ordinal,
            onSelect = { onSetPolicy(tool, ToolPolicy.entries[it]); if (open) onOpen() },
            modifier = Modifier.padding(horizontal = Spacing.lg),
            onCard = true,
        )
    }
}

/** What a tool may do ([policy], null while Auto decides) and the arrow that opens its choices. */
@Composable
private fun PolicyState(policy: ToolPolicy?, open: Boolean) {
    when (policy) {
        null -> Unit
        ToolPolicy.ALLOW -> SupportingText(policyLabels()[policy.ordinal], style = LocusType.label)
        ToolPolicy.ASK -> LocusChip(policyLabels()[policy.ordinal], tone = Tone.Caution)
        ToolPolicy.DENY -> LocusChip(policyLabels()[policy.ordinal], tone = Tone.Critical)
    }
    OpenArrow(open)
}

/** The arrow of a row that opens in place. */
@Composable
private fun OpenArrow(open: Boolean) = Icon(
    LocusIcons.Disclosure,
    contentDescription = stringResource(if (open) R.string.settings_permissions_collapse else R.string.settings_permissions_expand),
    tint = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.rotate(disclosureTurn(open)),
)

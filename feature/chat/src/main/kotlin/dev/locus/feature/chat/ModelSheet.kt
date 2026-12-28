package dev.locus.feature.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SearchField
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Segmented
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.rememberLocusHaptics
import dev.locus.core.model.ModelRef
import dev.locus.core.model.PickerChange
import dev.locus.core.model.SettingsDestination
import dev.locus.core.ui.NearLimitLink

/**
 * Pick the model for this chat (docs/design/model-picker.md): the model in use pinned on top, one search, then
 * favourites, a few recent picks and each provider's models as one-line rows; "Models | Coding agents" where agents
 * are offered. A long press on a row favourites it, shows its details or makes it new chats' default.
 */
@Composable
internal fun ModelSheet(
    state: ComposerSettings,
    onPick: (providerId: String, model: String?) -> Unit,
    onOpen: () -> Unit,
    onToggleFavorite: (ModelRef) -> Unit,
    onDismiss: () -> Unit,
    /** "Your models": add one of a provider's models (a search match from outside them). */
    onChangeModels: (providerId: String, PickerChange) -> Unit = { _, _ -> },
    /** Load a provider's list again after it failed. */
    onRetryModels: (providerId: String) -> Unit = {},
    /**
     * Compare models (docs/design/compare-models.md): the sheet picks the second model for the next send instead
     * of the chat's model. The chat's own model and models known not to serve the chat can't be picked, and the
     * current second model is the one marked.
     */
    compare: Boolean = false,
    /** In [compare] mode with a second model picked: Stop comparing. */
    onClearCompare: (() -> Unit)? = null,
    /**
     * Plan mode's "Run with" (docs/design/plan-run.md): the sheet picks the model the waiting plan runs on. The
     * chat's own model can be picked (it's the default); models known not to serve the chat can't.
     */
    planRun: Boolean = false,
    /** Coding agents to offer (docs/design/unified-agent-chats.md); null where they aren't (Compare, Run with). */
    agents: AgentPickerData? = null,
    agentActions: AgentPickActions? = null,
    /** An agent's row was tapped, its Install, or where it runs. */
    onAgent: ((agentId: String, tap: AgentTap) -> Unit)? = null,
    /** `/acp`: open on Coding agents. */
    agentsFirst: Boolean = false,
    /** The pinned row's thinking chip: the composer's thinking sheet; null where the provider has no effort. */
    onEffort: (() -> Unit)? = null,
    /** A long press's "Make default for new chats" on a provider's default model; null where it isn't offered. */
    onMakeDefault: ((providerId: String) -> Unit)? = null,
) {
    // Both pick a model for something other than the chat itself, with the same requirements.
    val other = compare || planRun
    LaunchedEffect(Unit) {
        onOpen()
        agentActions?.refresh?.invoke()
    }
    val picker = state.picker
    var query by rememberSaveable { mutableStateOf("") }
    // The model whose details are open over the sheet ([PickerRow.key]), if any.
    var details by rememberSaveable { mutableStateOf<String?>(null) }
    val searching = query.isNotBlank()
    val agentPick = if (onAgent != null && agentActions != null) onAgent to agentActions else null
    val offeredAgents = agents?.takeIf { !other && agentPick != null }
    val tabs = agentsTabShown(offeredAgents)
    var tab by rememberSaveable { mutableStateOf(initialPickerTab(offeredAgents, agentsFirst)) }
    val current = remember(state.provider, picker.lists, state.controls, picker.favorites, picker.catalog, other) {
        if (other) null else currentPickerRow(state.provider, picker.lists, state.controls, picker.favorites, picker.retirementsAt) { p, id -> picker.catalog?.lookup(p.baseUrl, p.format, id) }
    }
    val sections = rememberSections(state, query, compare, planRun, pinned = current?.ref)
    val agentRows = remember(offeredAgents, query) { offeredAgents?.let { agentTab(it, query) } }
    val haptics = rememberLocusHaptics()
    val feedback = Locus.feedback
    val resources = LocalResources.current
    val menu = ModelRowMenu(
        onToggleFavorite = { onToggleFavorite(it.ref) },
        onDetails = { details = it.key },
        onMakeDefault = onMakeDefault?.let { make ->
            { row: PickerRow ->
                make(row.ref.providerId)
                feedback.show(resources.getString(R.string.chat_modelsheet_made_default, row.title))
            }
        },
        defaultProviderId = picker.defaultProviderId,
    )
    val home = state.home

    LocusSheet(
        title = stringResource(
            when {
                compare -> R.string.chat_compare_sheet_title
                planRun -> R.string.chat_plan_run_sheet_title
                else -> R.string.chat_modelsheet_title
            },
        ),
        subtitle = stringResource(
            when {
                compare -> R.string.chat_compare_sheet_subtitle
                planRun -> R.string.chat_plan_run_sheet_subtitle
                home -> R.string.chat_modelsheet_subtitle_home
                else -> R.string.chat_modelsheet_subtitle
            },
        ),
        onDismiss = onDismiss,
    ) {
        if (compare) CompareSheetHeader(onClearCompare)
        if (planRun) PlanRunSheetHeader()
        val chosenAgent = offeredAgents?.chosenAgent
        when {
            chosenAgent != null && offeredAgents != null -> CurrentAgentCard(agentPickRows(offeredAgents, "").first { it.id == chosenAgent.spec.id }, offeredAgents.where)
            current != null -> CurrentModelCard(current, state.controls, home, onEffort?.takeIf { state.provider?.supportsEffort == true })
        }
        // Reached or nearly: said where the model is picked, with the way to Usage & limits. Not under a picked agent.
        if (!other && chosenAgent == null) state.provider?.let { p ->
            if (!p.onDevice) NearLimitLink(p.id, beforeOpen = onDismiss)
        }
        // With no provider and no agents there is nothing to search; the empty state says what to do.
        val noProviders = state.providers.isEmpty()
        if (!noProviders || tabs) {
            SearchField(
                query,
                onQueryChange = { query = it },
                placeholder = stringResource(if (tabs) R.string.chat_modelsheet_search_all else R.string.chat_modelsheet_search),
            )
        }
        val modelCount = sections.sumOf { it.rows.size }
        if (tabs) {
            val models = stringResource(R.string.chat_modelsheet_tab_models)
            val coding = stringResource(R.string.agents_title)
            Segmented(
                // While searching, each tab says how many matched, so a match in the other tab isn't missed.
                options = if (searching) {
                    listOf(
                        stringResource(R.string.chat_modelsheet_tab_count, models, modelCount),
                        stringResource(R.string.chat_modelsheet_tab_count, coding, agentRows?.count ?: 0),
                    )
                } else {
                    listOf(models, coding)
                },
                selected = tab.ordinal,
                onSelect = { tab = PickerTab.entries[it] },
            )
        }
        // The tab shows only where agents are offered, so all three are there whenever it's picked.
        val agentsView = agentPick?.let { p -> offeredAgents?.let { d -> agentRows?.let { r -> Triple(p, d, r) } } }
            ?.takeIf { tabs && tab == PickerTab.Agents }
        if (agentsView != null) {
            val (agentPickPair, data, rows) = agentsView
            val (pickAgent, pickActions) = agentPickPair
            AgentsTab(
                rows, data, temporary = state.controls.temporary, searching = searching,
                onPick = { haptics.tick(); pickAgent(it.id, AgentTap.PICK) },
                onInstall = { pickAgent(it.id, AgentTap.INSTALL) },
                onPlace = { pickAgent(it.id, AgentTap.PLACE) },
                actions = pickActions.closing(onDismiss),
            )
            if (searching && rows.count == 0) {
                NoMatch(query, tabs = true, otherCount = modelCount, otherIsAgents = false) { tab = PickerTab.Models }
            }
        } else {
            ModelsTab(
                state, sections, searching, other, menu,
                inUseRes = inUseLabel(compare, planRun),
                onPick = { row -> haptics.tick(); onPick(row.ref.providerId, row.id) },
                onAdd = { row -> onChangeModels(row.ref.providerId, PickerChange.Add(row.id)) },
                onRetry = onRetryModels,
                onDismiss = onDismiss,
            )
            if (searching && modelCount == 0 && state.providers.isNotEmpty()) {
                NoMatch(query, tabs, otherCount = agentRows?.count ?: 0, otherIsAgents = true) { tab = PickerTab.Agents }
            }
            // The empty state's button already leads to Settings → Models, and there's no cache to talk about.
            if (!noProviders) ModelsFooter(other, home, compare, planRun, onDismiss)
        }
    }
    val shown = details?.split('\u0000', limit = 2)?.takeIf { it.size == 2 }?.let { (p, m) -> detailsRow(state, sections, current, ModelRef(p, m)) }
    SheetFor(shown) { ModelDetailsSheet(it, catalogOn = picker.catalogOn, onDismiss = { details = null }) }
}

/** The sheet's sections for [query], in the mode it's open in. */
@Composable
private fun rememberSections(state: ComposerSettings, query: String, compare: Boolean, planRun: Boolean, pinned: ModelRef?): List<PickerSection> {
    val picker = state.picker
    val current = state.provider
    return remember(state.providers, picker, current?.id, state.controls, query, compare, planRun, pinned) {
        val catalog = picker.catalog
        val built = buildModelPicker(
            providers = state.providers,
            lists = picker.lists,
            currentProviderId = current?.id,
            controls = state.controls,
            favorites = picker.favorites,
            recents = picker.recents,
            query = query,
            catalog = { p, id -> catalog?.lookup(p.baseUrl, p.format, id) },
            needs = if (compare || planRun) compareNeeds(picker.needs, state.controls.chatOnly) else picker.needs,
            yours = picker.yours,
            // The second model or the plan's stays listed under its provider, like the chat's own.
            keep = when {
                compare -> state.controls.compare?.ref
                planRun -> state.controls.planRun?.ref
                else -> null
            },
            pinned = pinned,
            now = picker.retirementsAt,
        )
        when {
            compare -> built.forCompare(state.controls.compare?.ref)
            planRun -> built.forPlanRun(state.controls.planRun?.ref)
            else -> built
        }
    }
}

/** The row [ref] has in the sheet (or the pinned one), for its details. */
private fun detailsRow(state: ComposerSettings, sections: List<PickerSection>, current: PickerRow?, ref: ModelRef): PickerRow? =
    sections.firstNotNullOfOrNull { s -> s.rows.firstOrNull { it.ref == ref } }
        ?: current?.takeIf { it.ref == ref }
        ?: state.providers.firstOrNull { it.id == ref.providerId }?.let { p ->
            currentPickerRow(p, state.picker.lists, state.controls.copy(model = ref.model), state.picker.favorites, now = state.picker.retirementsAt)
        }

/** The Models tab: notes, favourites, recent picks, other models (search) and each provider's group. */
@Composable
private fun ModelsTab(
    state: ComposerSettings,
    sections: List<PickerSection>,
    searching: Boolean,
    other: Boolean,
    menu: ModelRowMenu,
    inUseRes: Int,
    onPick: (PickerRow) -> Unit,
    onAdd: (PickerRow) -> Unit,
    onRetry: (providerId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (state.providers.isEmpty()) {
        NoProviders(onDismiss)
        return
    }
    val anyChatOnly = sections.any { s -> s.rows.any { it.caps.tools == dev.locus.core.llm.Support.NO } }
    if (!other) chatOnlyNote(state.controls, anyChatOnly)?.let { SectionNote(it.asString()) }
    if (!other && !searching && state.picker.favorites.isEmpty()) SectionNote(stringResource(R.string.chat_modelsheet_favourites_hint))
    // Only a name more than one provider uses says whose it is.
    val ambiguous = remember(sections) { ambiguousTitles(sections.flatMap { it.rows }) }
    val row: @Composable (PickerRow) -> Unit = { r ->
        PickerModelRow(r, showProvider = r.title.trim().lowercase() in ambiguous, onPick = { onPick(r) }, menu = menu, inUseRes = inUseRes, onAdd = { onAdd(r) })
    }
    // The chat's provider starts open, and in Compare or Run with the picked model's too, so the marked row shows.
    var expanded by rememberSaveable {
        val picked = if (other) listOfNotNull(state.controls.compare?.ref?.providerId, state.controls.planRun?.ref?.providerId) else emptyList()
        mutableStateOf((listOfNotNull(state.provider?.id) + picked).distinct())
    }
    val firstProvider = sections.indexOfFirst { it.provider != null }
    sections.forEachIndexed { index, section ->
        val provider = section.provider
        if (provider == null) {
            ListSection(section, row)
        } else {
            // Under favourites and recents, a label marks where the providers' own lists begin.
            if (index == firstProvider && index > 0) SectionLabel(stringResource(R.string.chat_modelsheet_all))
            ProviderCard(
                section = section,
                provider = provider,
                open = searching || provider.id in expanded,
                canCollapse = !searching,
                onToggle = { expanded = if (provider.id in expanded) expanded - provider.id else expanded + provider.id },
                row = row,
                searching = searching,
                onRetry = { onRetry(provider.id) },
            )
        }
    }
}

/** Favourites, Recent or Other models: a label, a card of rows, and what the rows are and how many more matched. */
@Composable
private fun ListSection(section: PickerSection, row: @Composable (PickerRow) -> Unit) {
    SectionLabel(
        when (section.key) {
            FAVORITES_KEY -> stringResource(R.string.chat_modelsheet_favourites)
            RECENT_KEY -> stringResource(R.string.chat_modelsheet_recent)
            OTHERS_KEY -> stringResource(R.string.chat_modelsheet_others)
            else -> section.title
        },
    )
    LocusCard(contentPadding = PaddingValues(0.dp)) {
        section.rows.forEachIndexed { i, r ->
            if (i > 0) GroupDivider(inset = Spacing.lg)
            row(r)
        }
    }
    if (section.key == OTHERS_KEY) SectionNote(stringResource(R.string.chat_modelsheet_others_note))
    if (section.more > 0) SectionNote(pluralStringResource(R.plurals.chat_modelsheet_more, section.more, section.more))
}

/** No provider yet: nothing to pick, and the way to add one. */
@Composable
private fun NoProviders(onDismiss: () -> Unit) {
    val links = Locus.settings
    EmptyState(
        title = stringResource(R.string.chat_modelsheet_none_title),
        body = stringResource(R.string.chat_modelsheet_none_body),
        icon = LocusIcons.Layers,
        action = links?.let {
            {
                Button(onClick = { onDismiss(); it.open(SettingsDestination.Models) }) {
                    Text(stringResource(R.string.chat_modelsheet_none_action))
                }
            }
        },
    )
}

/** Nothing in this tab matches: say so, and offer the other tab's matches. */
@Composable
private fun NoMatch(query: String, tabs: Boolean, otherCount: Int, otherIsAgents: Boolean, onShowOther: () -> Unit) {
    val said = when {
        !tabs -> R.string.chat_modelsheet_no_match
        otherCount == 0 -> R.string.chat_modelsheet_no_match_any
        // This tab has nothing; the other does, and says how many on its button.
        otherIsAgents -> R.string.chat_modelsheet_no_match
        else -> R.string.agents_pick_no_match
    }
    SectionNote(stringResource(said, query.trim()))
    if (tabs && otherCount > 0) {
        TextButton(onClick = onShowOther) {
            Text(pluralStringResource(if (otherIsAgents) R.plurals.chat_modelsheet_show_agents else R.plurals.chat_modelsheet_show_models, otherCount, otherCount))
        }
    }
}

/** One way to Settings → Models (listing, on-device models, model details), then what a switch does to the cache. */
@Composable
private fun ModelsFooter(other: Boolean, home: Boolean, compare: Boolean, planRun: Boolean, onDismiss: () -> Unit) {
    Locus.settings?.let { links ->
        LocusCard(Modifier.padding(top = Spacing.sm), contentPadding = PaddingValues(0.dp)) {
            AddRow(stringResource(R.string.chat_modelsheet_manage), icon = LocusIcons.Settings) {
                onDismiss()
                links.open(SettingsDestination.Models)
            }
        }
    }
    // A new chat has no cache to lose.
    if (home && !other) return
    SectionNote(
        stringResource(
            when {
                compare -> R.string.chat_compare_cache_note
                planRun -> R.string.chat_plan_run_cache_note
                else -> R.string.chat_modelsheet_cache_note
            },
        ),
    )
}

/** What the marked row's state says: the chat's model, the second model (Compare), or the plan's ("Runs the plan"). */
@androidx.annotation.StringRes
private fun inUseLabel(compare: Boolean, planRun: Boolean): Int = when {
    compare -> R.string.chat_compare_second_chip
    planRun -> R.string.chat_plan_run_chip
    else -> R.string.chat_modelsheet_in_use
}

/**
 * What the sheet says about tools and Chat only models: before the first message, that picking one
 * starts the chat without tools; once a chat-only chat has started, that it stays that way.
 */
internal fun chatOnlyNote(controls: ChatControls, anyChatOnly: Boolean): UiText? = when {
    controls.chatOnly && !controls.empty -> UiText.Res(R.string.chat_modelsheet_chat_only_started)
    controls.empty && anyChatOnly -> UiText.Res(R.string.chat_modelsheet_chat_only_new)
    else -> null
}

@androidx.compose.ui.tooling.preview.Preview(name = "On-device", widthDp = 360, heightDp = 900)
@Composable
private fun ModelSheetOnDevicePreview() {
    val phone = chatProvider(dev.locus.core.model.ProviderConfig("p", "On this phone", dev.locus.core.model.ApiFormat.ON_DEVICE, "", "gguf:qwen3.5-0.8b-q4_k_m", requiresKey = false))
    val anthropic = chatProvider(dev.locus.core.model.ProviderConfig("a", "Anthropic", dev.locus.core.model.ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"))
    val lists = mapOf(
        "p" to dev.locus.core.data.repository.ModelList.Loaded(
            listOf(
                dev.locus.core.llm.RemoteModel("gguf:qwen3.5-0.8b-q4_k_m", "Qwen3.5 0.8B", contextWindow = 16_384, tools = false, detail = "Q4_K_M · 0.5 GB · llama.cpp"),
                dev.locus.core.llm.RemoteModel("gguf:qwen3.5-2b-q4_k_m", "Qwen3.5 2B", contextWindow = 16_384, tools = true, detail = "Q4_K_M · 1.3 GB · llama.cpp"),
                dev.locus.core.llm.RemoteModel("gguf:gemma-3-1b-it-q8_0", "Gemma 3 1B", contextWindow = 16_384, tools = false, detail = "Q8_0 · 1.1 GB · llama.cpp"),
            ),
        ),
        "a" to dev.locus.core.data.repository.ModelList.Loaded(listOf(dev.locus.core.llm.RemoteModel("claude-opus-5-5", "Claude Opus 5.5"))),
    )
    dev.locus.core.designsystem.LocusTheme {
        ModelSheet(
            ComposerSettings(provider = phone, providers = listOf(phone, anthropic), controls = ChatControls(model = "gguf:qwen3.5-0.8b-q4_k_m", chatOnly = true), picker = ModelPickerData(lists = lists)),
            onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onDismiss = {},
        )
    }
}

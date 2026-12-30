package dev.locus.core.designsystem

import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import dev.locus.core.model.SettingsDestination
import dev.locus.core.model.TaskBudget
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/**
 * Every design-system component in every variant (docs/design/design-system.md, "Review gate"). The
 * existing previews come first, then a page per family for the components no preview shows.
 * [ComponentCoverageTest] fails when a public composable appears in none of them.
 */
class ComponentScreenshots : ScreenshotTest() {

    // The catalogue's previews (Previews.kt and beside each component).
    @Test fun tones() = snap("tones", heightDp = 200) { TonesPreview() }
    @Test fun chips() = snap("chips", heightDp = 160) { ChipsPreview() }
    @Test fun rows() = snap("rows", heightDp = 640) { RowsPreview() }
    @Test fun meters() = snap("meters", heightDp = 200) { MetersPreview() }
    @Test fun errorState() = snap("error-state", heightDp = 360) { ErrorStatePreview() }
    @Test fun errorStateRetrying() = snap("error-state-retrying", heightDp = 360) { ErrorStateRetryingPreview() }
    /** "Discard your changes?" over a form with unsaved text (#554). */
    @Test fun discardChangesSheet() = snap("discard-changes-sheet", heightDp = 400) { DiscardChangesSheet(onDiscard = {}, onKeepEditing = {}) }

    /** A page with a Save button and edits it hasn't stored: Back asks first (#554). */
    @Test fun unsavedChangesGuard() = snapAfter("unsaved-changes-guard", listOf(dev.locus.core.screenshot.Step.Tap("Back")), heightDp = 500) {
        val back = rememberUnsavedChangesGuard(dirty = true, onBack = {})
        LocusTopBar("Website redesign", onBack = back)
    }
    @Test fun confirmSheetBody() = snap("confirm-sheet-body", heightDp = 400) { ConfirmSheetPreview() }
    @Test fun timeSheet() = snap("time-sheet", heightDp = 900) {
        val title = "Starting at"
        val clear = "Right after saving"
        TimeSheet(title, minuteOfDay = 7 * 60 + 30, onPick = {}, onDismiss = {}, clearLabel = clear, onClear = {})
    }
    @Test fun dateSheet() = snap("date-sheet", heightDp = 1000) {
        val title = "Last date"
        DateSheet(title, date = java.time.LocalDate.of(2027, 3, 31), onPick = {}, onDismiss = {}, earliest = java.time.LocalDate.of(2027, 3, 10))
    }
    @Test fun feedback() = snap("feedback", heightDp = 320) { FeedbackPreview() }
    @Test fun topBar() = snap("top-bar", heightDp = 120) { TopBarPreview() }
    @Test fun chatParts() = snap("chat-parts", heightDp = 240) { ChatPartsPreview() }
    @Test fun suggestionRow() = snap("suggestion-row", heightDp = 160) { SuggestionRowPreview() }
    @Test fun imageGrid() = snap("image-grid", heightDp = 900) { ImageGridPreview() }
    @Test fun arrangements() = snap("arrangements", heightDp = 480) { ArrangementsPreview() }
    @Test fun charts() = snap("charts", heightDp = 320) { ChartsPreview() }
    @Test fun composerParts() = snap("composer-parts", heightDp = 160) { ComposerPartsPreview() }
    @Test fun proseField() = snap("prose-field", heightDp = 800) { ProseFieldPreview() }

    @Test fun proseFieldRightToLeft() = snap("prose-field-rtl", heightDp = 800) { InLayout(LayoutDirection.Rtl) { ProseFieldPreview() } }

    @Test fun searchField() = snap("search-field", heightDp = 1200) { SearchFieldPreview() }
    @Test fun browserToolbar() = snap("browser-toolbar", heightDp = 400) { BrowserToolbarPreview() }
    @Test fun shelf() = snap("shelf", heightDp = 360) { ShelfPreview() }
    @Test fun voiceOrb() = snap("voice-orb", heightDp = 260) { VoiceOrbPreview() }
    @Test fun codeSurface() = snap("code-surface", heightDp = 200) { CodeSurfacePreview() }
    @Test fun setupCard() = snap("setup-card", heightDp = 420) { Page { SetupCardPreview() } }

    // The joined look's parts (docs/design/design-system.md, "Look C parts"), in blue on pure black too.
    @Test fun stateSurface() = snap("state-surface", heightDp = 1700, variants = Variant.look) { StateSurfacePreview() }
    @Test fun joinedParts() = snap("joined-parts", heightDp = 2300, variants = Variant.look) { JoinedPartsPreview() }

    @Test fun joinedPartsRightToLeft() = snap("joined-parts-rtl", heightDp = 1500, variants = listOf(Variant.Light360)) { InLayout(LayoutDirection.Rtl) { JoinedPartsPreview() } }

    @Composable
    private fun LargeTitlePage() = LocusListScreen("Scheduled tasks", onBack = {}, largeTitle = true, actions = { CompactIconButton(LocusIcons.Settings, "Settings", onClick = {}) }) {
        joinedItems((1..20).toList(), key = { it }) { ListRow("Task $it", subtitle = "Tomorrow at about 7:00", strong = true) }
    }

    @Test fun largeTitle() = snap("large-title", heightDp = 600, variants = Variant.look) { LargeTitlePage() }

    /** Home's, which stands in the bar beside its actions. */
    @Test fun largeTitleHome() = snap("large-title-home", heightDp = 600, variants = Variant.look) {
        LocusScreen("Locus", largeTitle = true, actions = { repeat(3) { CompactIconButton(LocusIcons.Search, "Search", onClick = {}) } }) {}
    }

    // The rest, a page per family.

    @Test
    fun screen() = snap("screen") {
        LocusListScreen("Agent", onBack = {}, subtitle = "How Locus works on a task") {
            locusSection("Behaviour", note = "Applies to new chats.") {
                item {
                    CardGroup {
                        SwitchRow("Check its own work", checked = true, onCheckedChange = {}, subtitle = "A second look before it says done")
                        GroupDivider()
                        KeyValueRow("Task budget", "50k tokens · 10 min", onClick = {})
                    }
                }
            }
            locusSection("Instructions", action = "Reset", onAction = {}) {
                item { LocusCard { TextArea("Answer briefly. Ask before deleting files.", onValueChange = {}) } }
            }
            item { LocusSection("A section in a column") { LocusCard { Text("Cards inside a LocusSection line up with its header.", style = LocusType.rowSupporting) } } }
        }
    }

    @Test
    fun screenFullBleed() = snap("screen-full-bleed", heightDp = 400) {
        LocusScreen("Workspace", subtitle = "12 files", actions = { CompactIconButton(LocusIcons.Settings, "Settings", onClick = {}) }) { padding ->
            Column(Modifier.padding(screenContentPadding(padding))) {
                SectionLabel("Recent", action = "See all", onAction = {})
                SectionNote("Files Locus changed in the last week.")
                CardGroup { ListRow("notes.md", subtitle = "Edited 2 min ago", leading = { FileTypeIcon("notes.md", isDirectory = false) }) }
            }
        }
    }

    @Test
    fun cards() = snap("cards", heightDp = 720) {
        Page {
            LocusCard(glow = MaterialTheme.colorScheme.primary) {
                Text("The card a screen is about", style = LocusType.cardTitle)
                SupportingText("One glow per screen at most.", style = LocusType.rowSupporting)
            }
            LocusCard(outline = Locus.colors.caution) {
                Text("Needs attention", style = LocusType.cardTitle)
                SupportingText("An outline marks selection or attention.", style = LocusType.rowSupporting)
            }
            CardGroup {
                ListRow("Projects", subtitle = "4 projects", leading = { IconTile(LocusIcons.Folder) }, trailing = { RowChevron() }, onClick = {})
                GroupDivider(Insets.iconRow)
                KeyValueRow("Model", "claude-sonnet · Anthropic", mono = true)
                GroupDivider()
                KeyValueRow("Status", "Connected", tone = Tone.Live, dense = true)
                GroupDivider()
                AddRow("Add a machine", onClick = {})
            }
            CardGroup {
                ExpandableRow("Linux", subtitle = "Ubuntu 24.04 · 1.2 GB", icon = LocusIcons.Terminal, badge = "Update", startExpanded = true) {
                    SupportingText("Expanded content sits under the row.", Modifier.padding(Spacing.lg))
                }
                GroupDivider(Insets.iconRow)
                ListRow("Read replies aloud", trailing = { InlineSwitch(checked = true, onCheckedChange = {}, contentDescription = "Read replies aloud") })
            }
        }
    }

    /**
     * The working family (Working.kt): the line, the label and the mark, still as a render shows them, then
     * the sweep at four points of its loop (the phase a running clock would give), and the dot it replaced.
     */
    @Test
    fun working() = snap("working", heightDp = 560) {
        Page {
            WorkingStatusLine("Thinking…")
            WorkingStatusLine("Running the tests in the garden-app project before it says done", maxLines = 2)
            ShimmerText("Answering…", style = LocusType.rowSupporting)
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.md), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                WorkingMark()
                WorkingMark(compact = true)
                Text("Read notes.md", style = LocusType.rowSupporting)
            }
            for (p in listOf(0.15f, 0.4f, 0.65f, 0.9f)) {
                WorkingStatusLine("Searching the web for flights", { p })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
                WorkingMark({ 0.3f }, compact = true)
                WorkingMark({ 0.6f }, compact = true)
            }
            // Before: the pulsing dot this replaces.
            StatusLine("Thinking…", Tone.Live)
        }
    }

    @Test
    fun banners() = snap("banners", heightDp = 420) {
        Page {
            Banner("Your Anthropic key was rejected. Add a new one to keep chatting.", Tone.Critical, title = "Key rejected") {
                androidx.compose.material3.TextButton(onClick = {}) { Text("Open Models") }
            }
            Banner("Battery saver is on, so scheduled tasks wait for a charger.", Tone.Caution)
            Banner("Replies come from the model on this phone.", Tone.Info)
            StatusLine("2 running", Tone.Live)
            StatusLine("All paused", Tone.Neutral)
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
                StatusDot(Tone.Live)
                StatusDot(Tone.Caution)
                StatusPill("Paused", Tone.Caution, dot = true)
                ContextRing(0.62f)
                CountBadge(12)
            }
        }
    }

    @Test
    fun states() = snap("states", heightDp = 520) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column {
                EmptyState("No scheduled tasks", "Ask Locus to do something every morning, or add one here.", icon = LocusIcons.Clock, modifier = Modifier.weight(1f)) {
                    androidx.compose.material3.Button(onClick = {}) { Text("Add a task") }
                }
                LoadingState(Modifier.weight(0.5f))
            }
        }
    }

    @Test
    fun controls() = snap("controls", heightDp = 560) {
        Page {
            Segmented(listOf("Day", "Week", "Month"), selected = 1, onSelect = {})
            Segmented(listOf("Allow", "Ask", "Deny"), selected = 0, onSelect = {}, compact = true)
            TextArea("", onValueChange = {}, placeholder = "What should Locus always keep in mind?", size = TextAreaSize.Regular)
            DestinationLink("Library → Connectors", onNavigate = {}, hint = "Connect more apps in")
            SettingsLink(SettingsDestination.entries.first(), hint = "Change it in")
            ContinueWithChatGptButton(onClick = {})
            TaskBudgetEditor(TaskBudget(tokens = 50_000, minutes = 10), onChange = {}, costNote = "About $0.40 with this model")
        }
    }

    /** The split button closed: wrapped, stretched (the label takes the width), with no menu (a plain button), and disabled. */
    @Test
    fun splitButton() = snap("split-button", heightDp = 360) {
        Page {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { LocusSplitButton("Allow", {}, "More ways to allow", items = splitItems) }
            LocusSplitButton("Allow", {}, "More ways to allow", Modifier.fillMaxWidth(), items = splitItems)
            LocusSplitButton("Approve", {}, "More ways to allow")
            LocusSplitButton("Allow", {}, "More ways to allow", items = splitItems, enabled = false)
        }
    }

    /**
     * Its menu open, under the button at the end of a row, as on the approval card. A render can't draw the popup
     * window, so in previews and screenshots the menu opens in place, drawn as the popup draws it.
     */
    @Test
    fun splitButtonOpen() = snap("split-button-open", heightDp = 360) {
        Page {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                LocusSplitButton("Allow", {}, "More ways to allow", items = splitItems, expanded = true)
            }
        }
    }

    private val splitItems = listOf(
        SplitButtonItem(AnnotatedString("Allow in this chat"), {}),
        SplitButtonItem(buildAnnotatedString { append("Always allow "); withStyle(InlineCode) { append("npm test\u00A0…") } }, {}),
        SplitButtonItem(AnnotatedString("Allow images.unsplash.com for the rest of this task"), {}),
    )

    /** Choice rows: the row is the control; the radio button or checkbox in it only shows the state. */
    @Test
    fun choiceRows() = snap("choice-rows", heightDp = 420) {
        Page {
            CardGroup {
                RadioRow("Balanced", selected = true, onSelect = {}, subtitle = "Asks before anything risky")
                GroupDivider()
                RadioRow("OpenAI-compatible (Chat Completions)", selected = false, onSelect = {}, controlAtStart = true, titleMaxLines = Int.MAX_VALUE)
                GroupDivider()
                CheckRow("Use the saved key", checked = true, onCheckedChange = {}, subtitle = "From Settings → Integrations")
                GroupDivider()
                CheckRow("Trusted by every provider", checked = true, onCheckedChange = {}, enabled = false)
            }
            // The bare controls, as a custom row lays them out; a real row says what it turns on (its text).
            androidx.compose.foundation.layout.Row(Modifier.checkChoice(false) {}.semantics { contentDescription = "Bare controls" }) { RowCheckbox(false); RowRadio(true) }
        }
    }

    /** "Fix with …" beside a failure's Try again, with an agent ready, and for Linux itself, which goes to Locus (docs/design/fix-with-agent.md). */
    @Test
    fun fixWithAgent() = snap("fix-with-agent", heightDp = 420) {
        val links = FixWithAgentLinks(kotlinx.coroutines.flow.MutableStateFlow("Codex"), locusFor = setOf(dev.locus.core.model.FixRequest.Kind.LINUX_SETUP), fix = {})
        val request = { dev.locus.core.model.FixRequest(dev.locus.core.model.FixRequest.Kind.SERVICE, "web: Crashed") }
        ProvideFixWithAgent(links) {
            Page {
                Banner("A step failed. The output below says why; check the phone's connection and try again.", Tone.Critical, actionsBelow = true) {
                    androidx.compose.material3.TextButton(onClick = {}) { Text("Try again") }
                    FixWithAgentButton(dev.locus.core.model.FixRequest.Kind.AGENT_INSTALL, request)
                }
                FixWithAgentButton(dev.locus.core.model.FixRequest.Kind.LINUX_SETUP, request)
            }
        }
    }

    @Test
    fun icons() = snap("icons", heightDp = 260) {
        Page {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Accent.entries.forEach { AccentTile(it, LocusIcons.Sparkle) }
            }
            AccentTileStack(listOf(Accent.Files to LocusIcons.Folder, Accent.Web to LocusIcons.Globe, Accent.Linux to LocusIcons.Terminal))
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                FileTypeIcon("README.md", isDirectory = false)
                FileTypeIcon("src", isDirectory = true)
                FileTypeIcon("build.gradle.kts", isDirectory = false)
                IconTile(LocusIcons.Folder)
                ProviderBadge("Anthropic", "https://api.anthropic.com", onDevice = false)
                ProviderBadge("On this phone", "", onDevice = true)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                IconTile(LocusIcons.Calendar)
                IconTile(LocusIcons.Sunrise)
                IconTile(LocusIcons.Check, tint = Tone.Live.color())
                IconTile(LocusIcons.Skip)
                IconTile(LocusIcons.Error, tint = Tone.Critical.color())
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                LogoTile(BrandLogo.entries.first())
                ModelLogo("claude-sonnet-4")
                ConnectorIcon("github", name = "GitHub")
                IntegrationIcon("telegram")
            }
        }
    }

    @Test
    fun diff() = snap("diff", heightDp = 200) {
        Page {
            CodeSurface {
                Column {
                    listOf("@@ -1,3 +1,3 @@", " fun greet() {", "-    println(\"Hi\")", "+    println(\"Hello\")", " }").forEach { DiffLine(it) }
                }
            }
        }
    }

    @Test
    fun sheet() = snap("sheet", heightDp = 520) {
        LocusSheet("Add a machine", onDismiss = {}, subtitle = "Locus connects over SSH", action = "Save", onAction = {}) {
            KeyValueRow("Host", "build.example.com", mono = true)
            SupportingText("Locus keeps the key on this phone, encrypted.")
        }
    }

    @Test
    fun sheetProblem() = snap("sheet-problem", heightDp = 520) {
        LocusSheet(
            "Add a machine", onDismiss = {}, subtitle = "Locus connects over SSH", action = "Save", onAction = {},
            problem = "Locus can't open your saved keys right now. Try again in a moment; details are in Settings → About & privacy → Diagnostics.",
        ) {
            KeyValueRow("Host", "build.example.com", mono = true)
            SupportingText("Locus keeps the key on this phone, encrypted.")
        }
    }

    @Test
    fun confirmSheet() = snap("confirm-sheet", heightDp = 360) {
        ConfirmSheet("Delete this chat?", "Delete", onConfirm = {}, onDismiss = {}, message = "Its files stay in Workspace.", tone = Tone.Critical)
    }

    @Test
    fun sheetLongAction() = snap("sheet-long-action", heightDp = 560) {
        LocusSheet("Restore a backup", onDismiss = {}, subtitle = "Replaces this phone's chats, settings and keys", action = "Restore and restart", onAction = {}) {
            SectionLabel("What's in it")
            KeyValueRow("Chats", "214", dense = true)
            SectionNote("Locus restarts when it's done.")
        }
    }

    /** The Linux install notice (docs/design/linux-setup.md, "Consent"): shown once before Linux is downloaded. */
    @Test
    fun linuxConsentSheet() = snap("linux-consent-sheet", heightDp = 1400) {
        LinuxConsentSheet("About 20 MB to download, 54 MB on the phone. Usually about 2 minutes on Wi-Fi.", onAccept = {}, onDismiss = {})
    }

    /** The same notice before a coding agent's install, which downloads its npm package. */
    @Test
    fun agentInstallConsentSheet() = snap("agent-install-consent-sheet", heightDp = 1400) {
        AgentInstallConsentSheet("Claude Code", onAccept = {}, onDismiss = {})
    }

    @Test
    fun confirmSheetLongLabel() = snap("confirm-sheet-long-label", heightDp = 360) {
        ConfirmSheet("Trust this certificate for every provider?", "Trust for every provider", onConfirm = {}, onDismiss = {}, message = "Locus will accept it on any connection.", tone = Tone.Caution)
    }

    @Test
    fun sideOrBelow() = snap("side-or-below", heightDp = 240) {
        Page {
            SideOrBelow(main = { Text("Short title") }) { LocusChip("Ready", tone = Tone.Live) }
            SideOrBelow(main = { Text("A much longer title that needs the room") }) { LocusChip("Waiting for your approval", tone = Tone.Caution) }
        }
    }

    @Test
    fun actionRow() = snap("action-row", heightDp = 200) {
        Page {
            CardGroup {
                ListRow(title = "Qwen3.5 2B", subtitle = "Paused at 0.8 of 1.9 GB")
                ActionRow {
                    androidx.compose.material3.TextButton(onClick = {}) { Text("Resume") }
                    androidx.compose.material3.TextButton(onClick = {}) { Text("Cancel download") }
                }
            }
        }
    }

    /** The list and the open item side by side at expanded width (docs/design/adaptive-layout.md). */
    @Test
    fun listDetailPanes() = snap("list-detail-panes", variants = dev.locus.core.screenshot.Variant.wide.drop(1)) {
        ListDetailPanes(
            list = {
                Page {
                    CardGroup {
                        ListRow(title = "Fix checkout tests", subtitle = "Anthropic · 2 min ago")
                        GroupDivider()
                        ListRow(title = "Plan a 3-day trip to Lisbon", subtitle = "OpenRouter · 3 h ago")
                    }
                }
            },
            detail = {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    EmptyState("Pick a chat, or start a new one", "The chat you open shows here, beside the list.", icon = LocusIcons.Chats)
                }
            },
        )
    }

    /** The row of the item open beside the list: on the secondary container, clipped by its card (first, middle and last). */
    @Test
    fun listRowSelected() = snap("list-row-selected") {
        Page {
            CardGroup {
                ListRow(title = "Fix checkout tests", subtitle = "Anthropic · 2 min ago", onClick = {}, selected = true)
                GroupDivider()
                ListRow(title = "Plan a 3-day trip to Lisbon", subtitle = "OpenRouter · 3 h ago", onClick = {})
            }
            CardGroup {
                ListRow(title = "Debounce a search field", subtitle = "Anthropic · 5 h ago", onClick = {})
                GroupDivider()
                ListRow(title = "Rename photos by date", subtitle = "On device · yesterday", onClick = {}, selected = true)
                GroupDivider()
                ListRow(title = "Plan a 3-day trip to Lisbon", subtitle = "OpenRouter · 3 h ago", onClick = {})
            }
        }
    }

    /** A page of components on the background, at the screen inset. */
    @Composable
    private fun Page(content: @Composable ColumnScope.() -> Unit) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md), content = content)
        }
    }
}

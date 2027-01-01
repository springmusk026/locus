package dev.locus.core.designsystem

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesignGuardRulesTest {

    @Test
    fun `raw colours and dark checks are found, comments are not`() {
        val code = """
            val a = Color(0xFF112233)
            val b = Color( 0x80FFFFFF )
            // Color(0xFF000000) in a comment is fine
            val dark = isSystemInDarkTheme()
            val alsoDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        """.trimIndent()
        val counts = DesignGuard.countText(code)
        assertEquals(2, counts["raw-colour"])
        assertEquals(2, counts["system-dark-check"])
    }

    @Test
    fun `raw dp and sp count everything but zero, and token arithmetic is not a literal`() {
        val code = """
            Modifier.padding(0.dp).size(36.dp).height(0.5.dp)
            val x = Spacing.lg + Spacing.xs
            val y = 10.dp
            val z = TextStyle(fontSize = 12.sp, lineHeight = 0.sp)
        """.trimIndent()
        assertEquals(4, DesignGuard.countText(code)["raw-dp"])
    }

    @Test
    fun `parts of the old look are counted, the joined ones are not`() {
        val code = """
            CardGroup { ListRow(title) }
            GroupDivider(inset = Insets.iconRow)
            Segmented(choices, selected, onSelect)
            OutlinedButton(onClick = onEdit) { Text(label) }
            Row(Modifier.cardSegment(i, count)) { }
            JoinedList { piece { ListRow(title) } }
            ChoiceRow(label, choices, selected, onSelect)
            MainButton(label, onClick, tonal = true)
            // CardGroup { } in a comment is fine
        """.trimIndent()
        assertEquals(5, DesignGuard.countText(code)["old-look"])
    }

    @Test
    fun `a radio button or checkbox with a handler of its own is counted`() {
        val code = """
            trailing = { RadioButton(selected = selected, onClick = onClick) },
            Checkbox(checked = consent, onCheckedChange = viewModel::agree)
            RadioButton(selected = chosen, onClick = null, enabled = usable)
            Checkbox(checked = checked, onCheckedChange = null)
            RadioRow(title, selected, onSelect = { pick() })
        """.trimIndent()
        assertEquals(2, DesignGuard.countText(code)["control-own-handler"])
    }

    @Test
    fun `a masked field outside PasswordField is counted`() {
        val code = """
            OutlinedTextField(token, { token = it }, visualTransformation = PasswordVisualTransformation())
            OutlinedTextField(key, { key = it }, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation( ))
            PasswordField(token, { token = it }, label = tokenLabel)
            // PasswordVisualTransformation() in a comment is fine
        """.trimIndent()
        assertEquals(2, DesignGuard.countText(code)["raw-secret-field"])
    }

    @Test
    fun `a text field of its own is counted, the shared ones and one that says what it takes are not`() {
        val code = """
            OutlinedTextField(name, { name = it }, label = { Text(nameLabel) })
            BasicTextField(value = note, onValueChange = onNote)
            androidx.compose.material3.TextField(note, onNote)
            ProseField(name, { name = it }, label = nameLabel)
            PasswordField(token, { token = it }, label = tokenLabel)
            SearchField(query, onQuery, hint)
            // design-exception: a server's address reads left to right
            OutlinedTextField(url, { url = it.trim() }, label = { Text(urlLabel) })
        """.trimIndent()
        assertEquals(3, DesignGuard.countText(code)["raw-text-field"])
    }

    @Test
    fun `the system's monospace is counted, the code font is not`() {
        val code = """
            Text(label, fontFamily = FontFamily.Monospace)
            paint.typeface = Typeface.MONOSPACE
            Text(label, fontFamily = CodeFont.family)
        """.trimIndent()
        assertEquals(2, DesignGuard.countText(code)["system-monospace"])
    }

    @Test
    fun `the Markdown library's default type is counted, one with styles of its own is not`() {
        val code = """
            Markdown(text, typography = markdownTypography())
            Markdown(text, typography = markdownTypography(code = LocusType.code, inlineCode = LocusType.code))
            Markdown(text, typography = documentTypography())
        """.trimIndent()
        assertEquals(1, DesignGuard.countText(code)["markdown-default-type"])
    }

    @Test
    fun `alpha literals and named colours are counted`() {
        val code = "color.copy(alpha = 0.6f); tint = Color.White; x.copy(alpha = Emphasis.muted); Color.Transparent"
        val counts = DesignGuard.countText(code)
        assertEquals(1, counts["alpha-literal"])
        assertEquals(1, counts["named-colour"])
    }

    @Test
    fun `material components with a Locus counterpart are counted, the Locus ones are not`() {
        val code = """
            AlertDialog(onDismissRequest = {}, confirmButton = {})
            BasicAlertDialog(onDismissRequest = {}) {}
            Switch(checked = on, onCheckedChange = set)
            SwitchRow(title = "On", checked = on, onCheckedChange = set)
            TopAppBar(title = {})
            CenterAlignedTopAppBar(title = {})
            LocusTopBar(title = "Tasks")
            SnackbarHost(hostState)
            Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show()
            LinearProgressIndicator(progress = { 0.5f })
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            FilterChip(selected = true, onClick = {}, label = {})
            AssistChip(onClick = {}, label = {})
            LocusChip("Done", tone = Tone.Live)
            RoundedCornerShape(50)
            Modifier.clip(RoundedCornerShape(topStart = 12.dp))
            Modifier.clip(MaterialTheme.shapes.medium)
        """.trimIndent()
        val counts = DesignGuard.countText(code)
        assertEquals(2, counts["material-dialog"])
        assertEquals(1, counts["material-switch"])
        assertEquals(2, counts["material-top-bar"])
        assertEquals(2, counts["material-feedback"])
        assertEquals(2, counts["material-progress"])
        assertEquals(2, counts["material-chip"])
        assertEquals(2, counts["raw-shape"])
    }

    @Test
    fun `type slots with a LocusType role and hand-rolled muted text are counted`() {
        val code = """
            Text(t, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(t, style = LocusType.supporting)
            Text(t, style = MaterialTheme.typography.headlineSmall)
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = Emphasis.muted))
            SupportingText(t)
        """.trimIndent()
        val counts = DesignGuard.countText(code)
        // bodySmall and headlineSmall: every Material slot is a role now (#550).
        assertEquals(2, counts["material-type"])
        assertEquals(2, counts["muted-text"])
    }

    @Test
    fun `labelSmall, headline and display slots are counted as Material type (#550)`() {
        val code = """
            Text(t, style = MaterialTheme.typography.labelSmall)
            Text(t, style = MaterialTheme.typography.headlineLarge)
            Text(t, style = MaterialTheme.typography.headlineMedium)
            Text(t, style = MaterialTheme.typography.headlineSmall)
            Text(t, style = MaterialTheme.typography.displayLarge)
            Text(t, style = MaterialTheme.typography.displayMedium)
            Text(t, style = MaterialTheme.typography.displaySmall)
            Text(t, style = LocusType.figure)
            Text(t, style = LocusType.heroFigure)
        """.trimIndent()
        assertEquals(7, DesignGuard.countText(code)["material-type"])
        val hints = DesignGuard.hints(listOf("feature/x/A.kt: material-type 7 (baseline 0)"))
        assertTrue("figure" in hints && "heroFigure" in hints, hints)
    }

    @Test
    fun `a design exception with a reason excuses its line or the next one, without a reason it excuses nothing`() {
        val code = """
            val paper = Color.White // design-exception: PDF paper is white in both themes
            // design-exception: the composer's shadow is a real shadow
            val shadow = Color.Black
            val stray = Color.White // design-exception:
            // design-exception:
            val alsoStray = Color.Black
            val afterwards = Color.White
        """.trimIndent()
        assertEquals(3, DesignGuard.countText(code)["named-colour"])
    }

    @Test
    fun `only growth past the baseline is a regression, and an unlisted file must be clean`() {
        val a = "raw-dp" to "feature/a/src/main/A.kt"
        val b = "raw-dp" to "feature/b/src/main/B.kt"
        val baseline = DesignGuard.parseBaseline(DesignGuard.formatBaseline(mapOf(a to 2)))
        assertEquals(2, baseline[a])
        assertTrue(DesignGuard.regressions(mapOf(a to 1), baseline).isEmpty())
        assertTrue(DesignGuard.regressions(mapOf(a to 2), baseline).isEmpty())
        assertEquals(1, DesignGuard.regressions(mapOf(a to 3), baseline).size)
        assertEquals(1, DesignGuard.regressions(mapOf(b to 1), baseline).size)
        assertNull(baseline[b])
    }

    @Test
    fun `the failure names the fix for each rule that regressed`() {
        val problems = DesignGuard.regressions(
            mapOf(("raw-dp" to "feature/a/src/main/A.kt") to 1, ("material-dialog" to "feature/a/src/main/A.kt") to 1),
            emptyMap(),
        )
        val hints = DesignGuard.hints(problems)
        assertTrue("raw-dp → use Spacing" in hints, hints)
        assertTrue("material-dialog → use ConfirmSheet" in hints, hints)
    }

    @Test
    fun `a baseline above the code is reported as slack, not a failure`() {
        val a = "raw-dp" to "feature/a/src/main/A.kt"
        val baseline = mapOf(a to 5)
        assertTrue(DesignGuard.regressions(mapOf(a to 3), baseline).isEmpty())
        assertTrue("A.kt: raw-dp 3 (baseline 5)" in DesignGuard.formatSlack(mapOf(a to 3), baseline))
        assertEquals("", DesignGuard.formatSlack(mapOf(a to 5), baseline))
    }

    @Test
    fun `structure rules find hand-made screens, sections, backgrounds and raw ids`() {
        val code = """
            Scaffold(topBar = { LocusTopBar("Tasks") }) { }
            LocusScreen("Tasks") { }
            BottomSheetScaffold(sheetContent = {}) { }
            Column(Modifier.fillMaxSize().systemBarsPadding())
            Box(Modifier.background(MaterialTheme.colorScheme.background))
            Surface(color = MaterialTheme.colorScheme.background) { }
            SupportingText("Recent", style = LocusType.cardTitle)
            Text("Models", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(model.name, style = LocusType.rowTitle)
            SupportingText("Saved as ${'$'}{model.id}")
            Text("gguf:qwen3-0.6b")
        """.trimIndent()
        val counts = DesignGuard.countText(code)
        assertEquals(2, counts["screen-scaffold"]) // Scaffold( and LocusTopBar(, not BottomSheetScaffold or LocusScreen
        assertEquals(1, counts["adhoc-insets"])
        assertEquals(1, counts["background-not-surface"])
        assertEquals(2, counts["adhoc-section-header"])
        assertEquals(2, counts["raw-identifier"])
    }

    @Test
    fun `text in a colour that isn't a theme role is counted`() {
        val code = """
            Text("Ready", color = MaterialTheme.colorScheme.onSurface)
            Text("Live", color = Locus.colors.live)
            Text("Inherited", color = LocalContentColor.current)
            Text("Plain")
            Text("Picked", color = accent)
            Text("Black", color = Color.Black)
        """.trimIndent()
        val counts = DesignGuard.countText(code)
        assertEquals(2, counts["text-colour"])
        assertEquals(1, counts["named-colour"])
    }

    @Test
    fun `fixed date patterns and dollar formats are counted in screens, not in the core`() {
        val code = """
            private val DAY = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ROOT)
            val month = ofPattern("MMMM")
            val stamp = java.text.SimpleDateFormat("HH:mm", Locale.getDefault())
            val cost = "≈" + String.format(Locale.US, "$%.2f", usd)
            val fine = formatDateTime(millis, DateSkeleton.DAY_MONTH, locale)
            val alsoFine = SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "dMMM"), locale)
            val file = DateTimeFormatter.ofPattern("yyyy-MM-dd") // design-exception: machine format for file names
        """.trimIndent()
        assertEquals(4, DesignGuard.countText(code)["fixed-format"])
        val rule = DesignGuard.rules.single { it.id == "fixed-format" }
        assertEquals(listOf("feature/", "core/ui/"), rule.only)
    }
}

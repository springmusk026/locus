package dev.locus.core.designsystem

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Keeps feature code on the design system (docs/design/design-system.md, "Rules"). Scans every
 * module's `src/main` Kotlin except this one and counts, per file, each kind of thing a screen must not
 * invent for itself: raw dp, alpha and colour literals, dark-mode checks, corner shapes, Material
 * components that have a Locus counterpart, Material type slots that have a `LocusType` role, and
 * hand-rolled muted text.
 *
 * Every count is enforced against design-guard-baseline.txt (one line per rule and file). A file may
 * not go above its line, and a file that isn't listed must be clean. Counts going down are the point:
 * each migration PR lowers the baseline with
 * `LOCUS_DESIGN_GUARD_UPDATE=1 ./gradlew :core:designsystem:testDebugUnitTest --tests '*DesignGuardTest*'`,
 * never to let something new in.
 *
 * A line that genuinely needs a literal says why: `// design-exception: PDF paper is white`. The
 * marker excuses its own line, or the line after it when it stands alone. A marker with no reason
 * excuses nothing.
 */
class DesignGuardTest {

    private val root: File = findRoot()
    private val baselineFile = File(root, "core/designsystem/design-guard-baseline.txt")

    @Test
    fun featureCodeStaysOnTheDesignSystem() {
        val sources = DesignGuard.sources(root)
        assertTrue(sources.isNotEmpty(), "found no sources under $root")
        val counts = DesignGuard.count(root, sources)
        if (System.getenv("LOCUS_DESIGN_GUARD_UPDATE") == "1") {
            baselineFile.writeText(DesignGuard.formatBaseline(counts))
            println("Design guard: baseline rewritten with ${counts.values.sum()} entries.")
            return
        }
        val baseline = DesignGuard.parseBaseline(baselineFile.takeIf { it.exists() }?.readText().orEmpty())
        writeReport(counts, baseline)
        val problems = DesignGuard.regressions(counts, baseline)
        if (problems.isNotEmpty()) {
            fail(
                "Design guard: feature code outside core/designsystem went off the design system.\n" +
                    problems.joinToString("\n") { "  $it" } +
                    "\n\nFix: ${DesignGuard.hints(problems)}" +
                    "\nIf a line really needs the literal, end it with `// design-exception: <reason>`." +
                    "\nSee docs/design/design-system.md, \"Rules\".",
            )
        }
    }

    /** The terminal's view takes the system's monospace by itself when it's given no font, which no line of Kotlin shows. */
    @Test
    fun terminalsUseTheCodeFont() {
        val without = DesignGuard.sources(root).filter { file ->
            val code = DesignGuard.codeLines(file.readText())
            code.any { TERMINAL_NAME in it && TERMINAL.containsMatchIn(it) } && code.none { "setTypeface(CodeFont.typeface)" in it }
        }
        assertEquals(emptyList(), without.map { it.name }, "TerminalView without setTypeface(CodeFont.typeface)")
        assertTrue(DesignGuard.sources(root).any { file -> TERMINAL.containsMatchIn(file.readText()) }, "found no TerminalView")
    }

    /** Material's shapes are still experimental: when they change, one file changes (docs/design/design-system.md, "Look C parts"). */
    @Test
    fun experimentalShapesStayInOneFile() {
        assertEquals(listOf("ShapedIcon.kt"), DesignGuard.sources(root).filter { "ExperimentalMaterial3ExpressiveApi" in it.readText() }.map { it.name }, "use ShapedIcon and IconShape")
    }

    private companion object {
        /** In every line [TERMINAL] matches, and much quicker to look for. */
        const val TERMINAL_NAME = "TerminalView("
        val TERMINAL = Regex("""(?<![\w.])TerminalView\(""")
    }

    private fun writeReport(counts: Map<Pair<String, String>, Int>, baseline: Map<Pair<String, String>, Int>) {
        val report = DesignGuard.formatReport(counts) + DesignGuard.formatSlack(counts, baseline)
        File("build/reports/design-guard").apply { mkdirs() }.resolve("report.txt").writeText(report)
        println(report)
    }

    private fun findRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return dir ?: error("no settings.gradle.kts above ${File("").absolutePath}")
    }
}

/** The guard's rules and bookkeeping, separate from the file walk so they can be tested on strings. */
internal object DesignGuard {
    /** [only]: path prefixes the rule applies to; null for every file. */
    class Rule(val id: String, val pattern: Regex, val fix: String, val only: List<String>? = null)

    val rules = listOf(
        Rule("raw-colour", Regex("""\bColor\(\s*0[xX]"""), "take colours from MaterialTheme.colorScheme, Locus.colors or a Tone"),
        Rule(
            "named-colour",
            Regex("""\bColor\.(White|Black|Red|Green|Blue|Yellow|Gray|DarkGray|LightGray|Cyan|Magenta)\b"""),
            "use a theme colour (onPrimary rather than Color.White)",
        ),
        Rule("system-dark-check", Regex("""isSystemInDarkTheme\(|luminance\(\)\s*<\s*0?\.5"""), "read Locus.isDark"),
        // 0.dp and 0.sp are harmless (no padding, no size); anything else is a token.
        Rule(
            "raw-dp",
            Regex("""(?<![\w.])(?!0\.(dp|sp)\b)\d+(\.\d+)?\.(dp|sp)\b"""),
            "use Spacing, IconSize, Stroke, Sizes or Radius for dp and a LocusType role for sp",
        ),
        Rule("alpha-literal", Regex("""alpha\s*=\s*0?\.\d+f"""), "use an Emphasis level"),
        Rule("raw-shape", Regex("""\bRoundedCornerShape\("""), "use MaterialTheme.shapes or Radius.pill"),
        Rule("material-dialog", Regex("""\b(Basic)?AlertDialog\s*\("""), "use ConfirmSheet, or LocusSheet for anything bigger"),
        Rule("material-switch", Regex("""\bSwitch\s*\("""), "use SwitchRow"),
        Rule(
            "control-own-handler",
            // A radio button or checkbox with its own handler inside a tappable row is a second TalkBack stop,
            // read with no name; the row should be the control.
            Regex("""\bRadioButton\([^\n]*\bonClick\s*=\s*+(?!null\b)|\bCheckbox\([^\n]*\bonCheckedChange\s*=\s*+(?!null\b)"""),
            "use RadioRow / CheckRow, or radioChoice / checkChoice on the row with RowRadio / RowCheckbox in it",
        ),
        Rule("material-top-bar", Regex("""\b(CenterAligned|Medium|Large)?TopAppBar\s*\("""), "use LocusTopBar"),
        Rule(
            "material-feedback",
            Regex("""\bSnackbar(Host)?\s*\(|\bToast\.makeText\s*\("""),
            "use Locus.feedback for transient messages and Banner for persistent ones",
        ),
        Rule(
            "material-progress",
            Regex("""\b(Linear|Circular)(Wavy)?ProgressIndicator\s*\("""),
            "use Meter for progress, InlineSpinner or LoadingState for waiting",
        ),
        Rule(
            "material-chip",
            Regex("""\b(Elevated)?(Assist|Filter|Suggestion|Input)Chip\s*\("""),
            "use LocusChip (variant Status, Filter or Count)",
        ),
        Rule(
            "material-type",
            // Every Material slot: labelSmall (11sp) is a size the type scale doesn't have, and headline and display
            // sizes are figures or titles that have a role (#550).
            Regex(
                """MaterialTheme\.typography\.(titleLarge|titleMedium|titleSmall|bodyLarge|bodyMedium|bodySmall|labelLarge|labelMedium|labelSmall""" +
                    """|headlineLarge|headlineMedium|headlineSmall|displayLarge|displayMedium|displaySmall)\b""",
            ),
            "use the LocusType role (screenTitle, stateTitle, cardTitle, rowTitle, rowSupporting, supporting, label, chip; " +
                "figure or heroFigure for a number, chip or supporting for labelSmall)",
        ),
        Rule(
            "muted-text",
            Regex("""color\s*=\s*MaterialTheme\.colorScheme\.onSurfaceVariant\b|onSurfaceVariant\.copy\(\s*alpha"""),
            "use SupportingText (or LocusType + onSurfaceVariant only inside a shared component)",
        ),
        Rule(
            "raw-secret-field",
            // A masked OutlinedTextField of its own lets the keyboard learn and correct the secret, and has no
            // way to show it to check a paste.
            Regex("""\bPasswordVisualTransformation\s*\("""),
            "use PasswordField (compact = true beside another field in a row): show/hide, no keyboard learning or autocorrect, a secure window",
        ),
        Rule(
            "raw-text-field",
            // On its own, a field reads in the screen's direction: English typed in an Arabic app has its full stop at the
            // wrong end. The baseline holds the fields that take a key, an address, a path, a model's id or a number.
            Regex("""(?<!\w)(Outlined|Basic)?TextField\s*\("""),
            "use ProseField for words (a name, a prompt, a note), PasswordField for a secret; a field for an address, a path, a command, " +
                "an id or a number says so: `// design-exception: a server's address`",
        ),
        Rule(
            "system-monospace",
            // On a Samsung phone with a font of the user's own, the system's monospace may not be fixed-width.
            Regex("""\bFontFamily\.Monospace\b|\bTypeface\.MONOSPACE\b"""),
            "use LocusType.code, mono, path or figure, or CodeFont.family (CodeFont.typeface for a Paint or a View)",
        ),
        Rule(
            "markdown-default-type",
            // The Markdown library's own styles ask for the system's monospace inside the library, where no other rule sees it.
            Regex("""\bmarkdownTypography\(\s*\)"""),
            "use documentTypography(), or give markdownTypography its code and inlineCode from LocusType",
        ),
        // Structure (docs/design/design-system.md, "Review gate"): one screen frame, one section, theme-role text.
        Rule(
            "screen-scaffold",
            Regex("""(?<![\w.])Scaffold\s*\(|\bLocusTopBar\s*\("""),
            "use LocusScreen (or LocusListScreen): it draws LocusTopBar, the system-bar insets, the background and the content inset",
        ),
        Rule(
            "adhoc-insets",
            Regex("""\.(systemBars|statusBars|navigationBars|safeDrawing|safeContent)Padding\(\)"""),
            "put the screen in LocusScreen, which handles the status and navigation bars",
        ),
        Rule(
            "background-not-surface",
            Regex("""\.background\(\s*MaterialTheme\.colorScheme\.(background|surface)\b"""),
            "use Surface(color = …) or LocusScreen: a painted background doesn't set the content colour, so text falls back to black",
        ),
        Rule(
            "adhoc-section-header",
            // A muted card title is what a section header looks like; drawn by hand it never lines up with its card.
            Regex(
                """\bText\([^\n]*style\s*=\s*(LocusType\.cardTitle|MaterialTheme\.typography\.titleSmall)[^\n]*color\s*=\s*MaterialTheme\.colorScheme\.onSurfaceVariant""" +
                    """|\bSupportingText\([^\n]*style\s*=\s*(LocusType\.cardTitle|MaterialTheme\.typography\.titleSmall)""",
            ),
            "use LocusSection (or SectionLabel in a lazy list): its header lines up with its card",
        ),
        Rule(
            "text-colour",
            // Text takes a theme role (or a Tone, through a shared component); a colour picked by hand is
            // how text ends up unreadable in one of the two themes.
            Regex("""\b(Text|BasicText)\([^\n]*\bcolor\s*=\s*(?!MaterialTheme\.colorScheme\.|Locus\.|LocalContentColor\b|Color\.Unspecified\b)[A-Za-z_]"""),
            "use SupportingText, a LocusType role in the default content colour, or MaterialTheme.colorScheme / Locus.colors",
        ),
        Rule(
            "state-colour-text",
            // A state colour as a text colour falls under 4.5:1 in the light theme (critical 4.1, caution 3.4);
            // its on-container shade is the readable one (#720).
            Regex("""\b(Text|BasicText)\([^\n]*\bcolor\s*=\s*Locus\.colors\.(critical|caution|live|info)\b"""),
            "use Locus.colors.onCriticalContainer / onCautionContainer / onLiveContainer / onInfoContainer (or tone.onContainer())",
        ),
        Rule(
            "raw-identifier",
            Regex("""\b(Text|SupportingText|ListRow|KeyValueRow|LocusChip)\([^\n]*"[^"\n]*(\$\{?[\w.]*\.(id|key|hash|sha256|digest|callId)\}?|gguf:|sha256:)"""),
            "name the thing in words; an id or hash belongs in a labelled, mono details row, not in a title or body text",
        ),
        Rule(
            "fixed-format",
            // A fixed pattern puts fields in English order on a 24-hour clock whatever the language ("11月 10"
            // for "11月10日"); "$%.2f" writes money the US way. Screens only: the core's machine formats are fine.
            Regex("""(?<![\w])ofPattern\(|\bSimpleDateFormat\(\s*"|"\$%"""),
            "use formatDateTime with a DateSkeleton, and usdText / usdEstimate / usdAmount for money (LocaleFormats.kt)",
            only = listOf("feature/", "core/ui/"),
        ),
        Rule(
            "old-look",
            // Every screen has the joined look ("Look C parts"). The first three parts are gone and don't come back under
            // their old names; the others are Material's, which look like them.
            Regex("""\b(CardGroup|GroupDivider|Segmented|(Critical)?OutlinedButton|SegmentedButton|SingleChoiceSegmentedButtonRow)\b\s*[({]|\.cardSegment\("""),
            "use JoinedList / joinedItems for rows, ChoiceRow for a choice, and MainButton(tonal = true) or JoinedButtons for a second button",
        ),
    )

    private val byId = rules.associateBy { it.id }

    /**
     * The design system defines the palette, so most rules don't apply inside it; named colours do, so
     * `Color.White` and `Color.Black` can't hide in a component either, and so does the system's monospace: on a JVM it
     * is what `CodeFont` falls back to, so no test of the type roles could tell the two apart.
     */
    val designSystemRules = setOf("named-colour", "system-monospace")

    private const val DESIGN_SYSTEM = "core/designsystem/"

    /** `// design-exception: <reason>`; the reason is required. */
    private val exception = Regex("""design-exception:\s*\S""")
    private const val EXCEPTION = "design-exception:"

    /** Main Kotlin sources of every module; the design system only answers to [designSystemRules]. */
    fun sources(root: File): List<File> =
        listOf("app", "core", "feature").map { File(root, it) }.filter { it.isDirectory }
            // Not into the build folders: they hold many times more files than the sources.
            .flatMap { dir -> dir.walkTopDown().onEnter { it.name != "build" }.filter { it.isFile && it.extension == "kt" }.toList() }
            .filter { f ->
                val path = f.relativeTo(root).invariantSeparatorsPath
                "/src/main/" in path
            }
            .sortedBy { it.path }

    /** (rule id, path) → count, skipping comment lines and excused lines. */
    fun count(root: File, files: List<File>, rules: List<Rule> = this.rules): Map<Pair<String, String>, Int> {
        val out = sortedMapOf<Pair<String, String>, Int>(compareBy({ it.first }, { it.second }))
        for (f in files) {
            val path = f.relativeTo(root).invariantSeparatorsPath
            val applicable = (if (path.startsWith(DESIGN_SYSTEM)) rules.filter { it.id in designSystemRules } else rules)
                .filter { rule -> rule.only == null || rule.only.any { path.startsWith(it) } }
            countText(f.readText(), applicable).forEach { (rule, n) -> out[rule to path] = n }
        }
        return out
    }

    fun countText(text: String, rules: List<Rule> = this.rules): Map<String, Int> {
        val code = codeLines(text)
        return rules.associate { rule -> rule.id to code.sumOf { rule.pattern.findAll(it).count() } }.filterValues { it > 0 }
    }

    /** The lines that count: not comments, and not excused by a `design-exception:` marker with a reason. */
    fun codeLines(text: String): List<String> {
        val out = ArrayList<String>()
        var excuseNext = false
        for (raw in text.lineSequence()) {
            val line = raw.trimStart()
            val isComment = line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")
            val excused = EXCEPTION in line && exception.containsMatchIn(line)
            when {
                isComment -> if (excused) excuseNext = true
                excused -> excuseNext = false
                excuseNext -> excuseNext = false
                else -> out += raw
            }
        }
        return out
    }

    fun formatBaseline(counts: Map<Pair<String, String>, Int>): String = buildString {
        appendLine("# Design guard baseline: what feature code outside core/designsystem still does by hand.")
        appendLine("# rule<TAB>file<TAB>count. A file may not exceed its count, and a file not listed must have none.")
        appendLine("# Regenerate only to lower it: LOCUS_DESIGN_GUARD_UPDATE=1 ./gradlew :core:designsystem:testDebugUnitTest --tests '*DesignGuardTest*'")
        counts.forEach { (key, n) -> appendLine("${key.first}\t${key.second}\t$n") }
    }

    fun parseBaseline(text: String): Map<Pair<String, String>, Int> =
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size == 3) (parts[0] to parts[1]) to (parts[2].toIntOrNull() ?: return@mapNotNull null) else null
            }
            .toMap()

    /** Lines describing every (rule, file) whose count went above its baseline. */
    fun regressions(counts: Map<Pair<String, String>, Int>, baseline: Map<Pair<String, String>, Int>): List<String> =
        counts.mapNotNull { (key, n) ->
            val allowed = baseline[key] ?: 0
            if (n > allowed) "${key.second}: ${key.first} $n (baseline $allowed)" else null
        }

    /** One fix hint per rule named in [problems]. */
    fun hints(problems: List<String>): String =
        problems.mapNotNull { p -> byId.keys.firstOrNull { ": $it " in p } }.distinct()
            .joinToString("; ") { id -> "$id → ${byId.getValue(id).fix}" }

    fun formatReport(counts: Map<Pair<String, String>, Int>): String = buildString {
        appendLine("Design guard report (outside core/designsystem): ${counts.values.sum()} in ${counts.keys.map { it.second }.distinct().size} files")
        val byRule = counts.entries.groupBy { it.key.first }
        for (rule in rules) {
            val entries = byRule[rule.id] ?: continue
            appendLine()
            appendLine("${rule.id}: ${entries.sumOf { it.value }} in ${entries.size} files")
            val byModule = entries.groupBy { moduleOf(it.key.second) }
            byModule.entries.sortedByDescending { e -> e.value.sumOf { it.value } }.forEach { (module, es) ->
                appendLine("  $module: ${es.sumOf { it.value }}")
            }
        }
    }

    /** Baseline entries that are now higher than the code: the migration PR should lower them. */
    fun formatSlack(counts: Map<Pair<String, String>, Int>, baseline: Map<Pair<String, String>, Int>): String {
        val slack = baseline.filter { (key, allowed) -> (counts[key] ?: 0) < allowed }
        if (slack.isEmpty()) return ""
        return buildString {
            appendLine()
            appendLine("Baseline can be lowered (${slack.size} entries): run with LOCUS_DESIGN_GUARD_UPDATE=1.")
            slack.entries.sortedBy { it.key.second }.forEach { (key, allowed) ->
                appendLine("  ${key.second}: ${key.first} ${counts[key] ?: 0} (baseline $allowed)")
            }
        }
    }

    fun moduleOf(path: String): String =
        path.split('/').take(if (path.startsWith("app/")) 1 else 2).joinToString("/")
}

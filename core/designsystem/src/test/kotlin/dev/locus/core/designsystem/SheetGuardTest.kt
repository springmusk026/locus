package dev.locus.core.designsystem

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A sheet that comes and goes is shown by a host ([SheetFor], [SheetWhen] or [SheetPages]; docs/design/design-system.md,
 * "How a sheet comes and goes"). Under a bare `if` or `?.let` it is dropped in one frame when its own button closes it.
 */
class SheetGuardTest {

    @Test
    fun `sheets are shown by a host, not under a bare if or let`() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val sources = DesignGuard.sources(root)
        assertTrue(sources.isNotEmpty(), "found no sources under $root")
        val guard = SheetGuard(sources.associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() })
        assertEquals(
            emptyList(), guard.bare(),
            "Show it with SheetFor(value) { … } or SheetWhen(open) { … }: under `if`, `else` or `?.let`, or after an early return, the sheet vanishes in one frame when its own button closes it.",
        )
    }

    @Test
    fun `an if or let that drops its sheet is found`() {
        val code = """
            if (confirming) {
                ConfirmSheet(title)
            }
            if (open) LocusSheet(title)
            pending?.let { DeleteSheet(it) }
            pending?.let { chat ->
                dev.locus.core.ui.RenameSheet(chat)
            }
        """.trimIndent()
        assertEquals(listOf("ConfirmSheet", "LocusSheet", "DeleteSheet", "RenameSheet"), bareSheets(code))
    }

    @Test
    fun `a host, and an if that only picks which sheet to show, are fine`() {
        val code = """
            SheetWhen(confirming) { ConfirmSheet(title) }
            SheetFor(pending) { DeleteSheet(it) }
            if (matrix) {
                MatrixSheet()
                return
            }
            if (onMachine) {
                MachineSheet()
            } else {
                PhoneSheet()
            }
            when (open) {
                Page.Backups -> backups?.let { BackupSheet(it) }
            }
            // if (open) LocusSheet(title)
            if (loading) Spinner()
            LocusSheet(title)
        """.trimIndent()
        assertEquals(emptyList(), bareSheets(code))
    }

    @Test
    fun `a sheet after something else in the block, in an else, or after an early return is found`() {
        val code = """
            @Composable
            private fun CloseAsk() {
                askClose?.let { id ->
                    val tab = tabs.firstOrNull { it.id == id }
                    if (tab == null) {
                        LaunchedEffect(id) { askClose = null }
                    } else {
                        CloseSheet(tab)
                    }
                }
            }

            @Composable
            private fun Consent() {
                val agent = asking ?: return
                ConsentSheet(agent)
            }

            @Composable
            private fun Password() {
                if (sheet == None) return
                PasswordSheet()
            }

            @Composable
            private fun Screen() {
                CloseAsk()
                Password()
            }

            override fun onCreate(state: Bundle?) {
                super.onCreate(state)
                setContent { Consent() }
            }
        """.trimIndent()
        assertEquals(listOf("CloseSheet", "ConsentSheet", "PasswordSheet"), bareSheets(code))
    }

    @Test
    fun `a function that picks a sheet is fine when every caller hosts it`() {
        val picks = """
            @Composable
            private fun Install(install: Install?) {
                val spec = install?.spec ?: return
                InstallSheet(spec)
            }
        """.trimIndent()
        val hosted = "\n@Composable\nprivate fun Screen() {\n    SheetFor(install) { Install(it) }\n}"
        assertEquals(emptyList(), bareSheets(picks + hosted))
        assertEquals(listOf("InstallSheet"), bareSheets("$picks$hosted\n@Composable\nprivate fun Other() {\n    Install(install)\n}"))
    }

    private fun bareSheets(code: String): List<String> = SheetGuard(mapOf("Screen.kt" to code)).bare().map { it.substringAfter(": ") }
}

package dev.locus.feature.workspace.preview

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.feature.workspace.R
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.file.Files
import kotlin.test.assertEquals

/**
 * What the file viewers show before their content is ready and when it can't be (#720): the shared
 * loading and error states, not a blank area or an empty-state card with no way to try again.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class PreviewStatesUiTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir: File = Files.createTempDirectory("preview-states").toFile()

    @After
    fun tearDown() {
        scenario?.close()
        dir.deleteRecursively()
    }

    /** Work that never finishes: the viewer stays loading. */
    private object Stalled : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
    }

    /** Runs work in place and counts how many times a viewer asked for it. */
    private class Counting : CoroutineDispatcher() {
        var runs = 0
        override fun isDispatchNeeded(context: CoroutineContext): Boolean {
            runs++
            return false
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }

    private fun show(io: CoroutineDispatcher, compute: CoroutineDispatcher = Dispatchers.Unconfined, content: @Composable () -> Unit) {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    CompositionLocalProvider(LocalPreviewDispatchers provides PreviewDispatchers(io, compute), content = content)
                }
            }
        }
        compose.waitForIdle()
    }

    private fun assertSpinner() {
        // LoadingState shows nothing for 300 ms.
        compose.mainClock.advanceTimeBy(LOADING_DELAY_MS)
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)).assertExists()
    }

    private fun assertErrorState(title: String) {
        compose.onNodeWithText(title).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()
    }

    private fun tryAgain() = compose.onNodeWithText(context.getString(dev.locus.core.designsystem.R.string.common_try_again))

    private fun brokenFile(name: String) = File(dir, name).apply { writeText("this is not a file of that kind") }

    @Test
    fun `an image still decoding shows the loading spinner`() {
        val file = brokenFile("a.png")
        show(Stalled) { ImageViewer(file) }
        assertSpinner()
    }

    @Test
    fun `an image that can't be decoded shows the error state and Try again decodes it again`() {
        val file = brokenFile("a.png")
        val io = Counting()
        show(io) { ImageViewer(file) }
        assertErrorState(context.getString(R.string.workspace_preview_image_failed_title))
        val before = io.runs
        tryAgain().performClick()
        compose.waitForIdle()
        assertEquals(before + 1, io.runs, "Try again decodes the file once more")
    }

    @Test
    fun `code still being prepared shows the loading spinner`() {
        show(Dispatchers.Unconfined, compute = Stalled) { CodeViewer("val x = 1", null) }
        assertSpinner()
    }

    /** The one colour of [part] in the shown [line]. */
    private fun colour(line: String, part: String) = compose.onNodeWithText(line).fetchSemanticsNode().config[SemanticsProperties.Text].single().let { text ->
        val at = text.text.indexOf(part)
        (at until at + part.length).map { i -> text.spanStyles.lastOrNull { i in it.start until it.end }?.item?.color }.toSet().single()
    }

    /** App.jsx as it was seen on a phone: the `#` of a link made the rest of its line a comment, and every line after it wrong. */
    @Test
    fun `a link's hash doesn't end its string`() {
        val lines = listOf("  { label: 'Features', href: '#features' },", "  { label: 'Pricing', href: '#pricing' },", "<a href=\"#top\" className=\"flex items-center gap-2\">")
        show(Dispatchers.Unconfined, compute = Dispatchers.Unconfined) { CodeViewer(lines.joinToString("\n"), syntaxFor("App.jsx")) }
        val string = colour(lines[0], "'Features'")
        assertEquals(listOf(string, string, string, string), listOf(colour(lines[0], "'#features'"), colour(lines[1], "'Pricing'"), colour(lines[2], "\"#top\""), colour(lines[2], "\"flex")))
    }

    /** An image inside a page: the shown line is cut before its string ends, but the string ends all the same. */
    @Test
    fun `a line cut for display leaves the colours after it alone`() {
        val after = "<p class=\"note\">Hello</p>"
        val image = "<img src=\"data:image/png;base64," + "A".repeat(3_000) + "\">"
        show(Dispatchers.Unconfined, compute = Dispatchers.Unconfined) { CodeViewer("$after \n$image\n$after", syntaxFor("a.html")) }
        compose.onNodeWithText(image.take(2_000) + " …").assertExists()
        for (part in listOf("class", "\"note\"", "Hello")) assertEquals(colour("$after ", part), colour(after, part), part)
    }

    @Test
    fun `a table still being parsed shows the loading spinner`() {
        show(Dispatchers.Unconfined, compute = Stalled) { TableViewer("a,b\n1,2", ',') }
        assertSpinner()
    }

    @Test
    fun `a pdf still opening shows the loading spinner`() {
        val file = brokenFile("a.pdf")
        show(Stalled) { PdfViewer(file, password = null, onPassword = {}) }
        assertSpinner()
    }

    @Test
    fun `a pdf that can't be opened shows the error state and Try again opens it again`() {
        // A file that isn't there: opening it throws before PdfRenderer (which Robolectric can't run) is reached.
        val file = File(dir, "gone.pdf")
        val io = Counting()
        show(io) { PdfViewer(file, password = null, onPassword = {}) }
        assertErrorState(context.getString(R.string.workspace_preview_pdf_failed_title))
        val before = io.runs
        tryAgain().performClick()
        compose.waitForIdle()
        assertEquals(before + 1, io.runs, "Try again opens the file once more")
    }

    private companion object {
        const val LOADING_DELAY_MS = 400L
    }
}

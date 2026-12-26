package dev.locus.feature.library

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.style.TextDirection
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.mikepenz.markdown.model.MarkdownTypography
import dev.locus.core.designsystem.CodeFont
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.LocusType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** A skill's code is in Locus's own code style, not the Markdown library's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SourceMarkdownTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun `code blocks and inline code have the design system's code style`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        lateinit var type: MarkdownTypography
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { LocusTheme(darkTheme = false) { type = sourceTypography() } } }
            compose.waitForIdle()
        }
        for (style in listOf(type.code, type.inlineCode)) {
            assertEquals(LocusType.code.fontSize to LocusType.code.lineHeight, style.fontSize to style.lineHeight)
            assertEquals(CodeFont.family, style.fontFamily)
        }
        assertEquals(TextDirection.Ltr, type.code.textDirection)
    }
}

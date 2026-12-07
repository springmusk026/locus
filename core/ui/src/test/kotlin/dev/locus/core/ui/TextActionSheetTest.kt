package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.SelectedText
import dev.locus.core.agent.TextAction
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals

/** The result sheet's Replace sits with Copy and Share, as a button like them (docs/design/everyday-tools.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h900dp")
class TextActionSheetTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val replaced = mutableListOf<String>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private val on = object : TextActionCallbacks {
        override fun run(action: TextAction) = Unit
        override fun pickLanguage() = Unit
        override fun chooseLanguage(language: TranslateLanguage) = Unit
        override fun ask() = Unit
        override fun cancel() = Unit
        override fun back() = Unit
        override fun replace(text: String) { replaced += text }
        override fun copy(text: String) = Unit
        override fun share(text: String) = Unit
        override fun openSettings() = Unit
        override fun dismiss() = Unit
    }

    @Test
    fun `Replace is in the row with Copy and Share and puts the text back`() {
        val ui = TextActionUi(
            SelectedText("i has a dog", 11), editable = true, language = TranslateLanguage("es"),
            languages = TranslateLanguage.choices(Locale.ENGLISH), step = TextActionStep.Done(TextAction.FIX_GRAMMAR, "I have a dog."),
        )
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            // In inspection mode the sheet draws in place, as in a render.
            it.setContent { LocusTheme(darkTheme = false) { androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalInspectionMode provides true) { Column { TextActionSheet(ui, on) } } } }
        }
        val copy = compose.onNodeWithText("Copy").getUnclippedBoundsInRoot()
        val share = compose.onNodeWithText("Share").getUnclippedBoundsInRoot()
        val replace = compose.onNodeWithText("Replace").getUnclippedBoundsInRoot()
        assertEquals(copy.top, replace.top)
        assertEquals(copy.bottom, replace.bottom)
        assertEquals(share.top, replace.top)
        compose.onNodeWithText("Replace").performClick()
        assertEquals(listOf("I have a dog."), replaced)
    }
}

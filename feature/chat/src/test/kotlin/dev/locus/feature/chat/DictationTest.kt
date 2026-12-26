package dev.locus.feature.chat

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The mic in the message box: which language it asks the recognizer for, and a recognizer that fails because of it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "es")
class DictationTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After
    fun close() {
        scenario?.close()
    }

    @Before
    fun host() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    private val asked = mutableListOf<Intent>()

    /** What the recognizer's screen answers, in order. */
    private val answers = ArrayDeque<Pair<Int, Intent?>>()

    private val registry = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            asked += input as Intent
            val (code, data) = answers.removeFirst()
            dispatchResult(requestCode, code, data)
        }
    }

    private val languages get() = asked.map { it.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE) }

    private fun heard(text: String) = Activity.RESULT_OK to Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(text))

    private fun dictate(inAppLanguage: Boolean, onText: (String) -> Unit): () -> Unit {
        var start = {}
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) { start = rememberDictation("", inAppLanguage, onText) }
            }
        }
        compose.waitForIdle()
        return { compose.runOnIdle { start() }; compose.waitForIdle() }
    }

    @Test
    fun `it leaves the language to the recognizer unless Settings says Locus's`() {
        answers += heard("hola")
        var text = ""
        dictate(inAppLanguage = false) { text = it }()
        assertEquals("hola", text)
        assertEquals(listOf<String?>(null), languages)
    }

    @Test
    fun `a recognizer that fails with Locus's language is asked again without it`() {
        answers += RecognizerIntent.RESULT_CLIENT_ERROR to null
        answers += heard("hello")
        answers += heard("again")
        var text = ""
        val start = dictate(inAppLanguage = true) { text = it }
        start()
        assertEquals("hello", text)
        start()
        assertEquals("again", text)
        assertEquals(listOf("es-ES", null, null), languages.map { it?.let { tag -> if (tag.startsWith("es-")) "es-ES" else tag } })
    }

    @Test
    fun `cancelled, or failed without a language, it stops there`() {
        answers += Activity.RESULT_CANCELED to null
        val start = dictate(inAppLanguage = true) {}
        start()
        assertEquals(1, asked.size)
    }
}

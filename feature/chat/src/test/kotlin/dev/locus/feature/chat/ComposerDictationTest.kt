package dev.locus.feature.chat

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.AppInFront
import dev.locus.core.designsystem.LocalAppInFront
import dev.locus.core.designsystem.LocusTheme
import dev.locus.feature.chat.agents.ComposerOffer
import dev.locus.feature.chat.agents.ExternalChatHeader
import dev.locus.feature.chat.agents.ExternalComposer
import dev.locus.feature.chat.voice.MicTurn
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** The mic in both message boxes, on Robolectric's recognizer (docs/design/voice-mode.md, "Dictation in the message box"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ComposerDictationTest {
    @get:Rule val compose = createEmptyComposeRule()

    private lateinit var scenario: ActivityScenario<ComponentActivity>
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var text by mutableStateOf("")
    private val sent = mutableListOf<String>()
    private val front = AppInFront(true)

    /** What Android answers when asked for the microphone, and what was launched. */
    private var allows = true
    private val launched = mutableListOf<Any?>()

    private val registry = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            launched += input
            if (contract is ActivityResultContracts.RequestPermission) {
                if (allows) allowMic()
                dispatchResult(requestCode, allows)
            }
        }
    }

    private fun allowMic() = shadowOf(context as Application).grantPermissions(Manifest.permission.RECORD_AUDIO)

    @Before
    fun phone() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
        shadowOf(context.packageManager).run {
            addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
            val service = ComponentName(context, "Recognizer")
            addServiceIfNotPresent(service)
            addIntentFilterForService(service, IntentFilter(RecognitionService.SERVICE_INTERFACE))
        }
        allowMic()
    }

    @After
    fun close() {
        scenario.close()
        assertFalse(MicTurn.dictating.value)
    }

    private fun send() {
        sent += text
        text = ""
    }

    private val locus: @Composable () -> Unit = {
        LocusComposer(
            text = text, onTextChange = { text = it }, settings = ComposerSettings(), actions = ComposerActions(currentText = { text }),
            sheet = null, onSheet = {}, onSend = ::send,
        )
    }

    private val agent: @Composable () -> Unit = {
        ExternalComposer(
            text, { text = it }, ExternalChatState(phase = ExternalPhase.Ready),
            ExternalChatHeader("Fix the build", AgentCatalog.builtIn.first { it.id == "claude-acp" }, ExternalWhere.Phone("app")),
            onSend = ::send, onStop = {}, offer = ComposerOffer(currentText = { text }),
        )
    }

    private fun content(composer: @Composable () -> Unit) = scenario.onActivity {
        it.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry, LocalAppInFront provides front) {
                LocusTheme(darkTheme = false) { composer() }
            }
        }
    }

    private fun show(composer: @Composable () -> Unit = locus) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        content(composer)
        compose.waitForIdle()
    }

    private val latest: SpeechRecognizer get() = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
    private val recognizer get() = shadowOf(latest)

    private fun tapMic() {
        compose.onNodeWithContentDescription("Speak").performClick()
        settle()
        ready()
    }

    private fun settle() {
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    private fun ready() = onMain { recognizer.triggerOnReadyForSpeech(Bundle()) }

    private fun onMain(act: () -> Unit) {
        compose.runOnIdle(act)
        settle()
    }

    private fun bundle(words: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(words)) }
    private fun shows(words: String) = onMain { recognizer.triggerOnPartialResults(bundle(words)) }
    private fun hears(words: String) = onMain { recognizer.triggerOnResults(bundle(words)) }

    private fun assertListening() = compose.onNodeWithText("Microphone on").assertIsDisplayed()
    private fun assertOff() = compose.onAllNodesWithTag(DICTATION_TAG).assertCountEquals(0)

    @Test
    fun `it listens in place, through pauses, until Stop`() {
        show()
        tapMic()
        assertListening()
        assertEquals(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, recognizer.lastRecognizerIntent.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION))
        shows("call mum")
        compose.onNodeWithText("call mum").assertIsDisplayed()
        assertEquals("", text)
        hears("Call mum")
        assertEquals("Call mum", text)
        ready()
        assertListening()
        shows("and dad")
        hears("and dad")
        assertEquals("Call mum and dad", text)
        ready()
        shows("tomorrow")
        compose.onNodeWithContentDescription("Stop dictation").performClick()
        hears("tomorrow")
        assertEquals("Call mum and dad tomorrow", text)
        assertOff()
        assertTrue(launched.isEmpty())
        // On again, to add to what's there.
        tapMic()
        assertListening()
    }

    @Test
    fun `typing meanwhile stays, and words land at the cursor`() {
        show()
        tapMic()
        compose.onNodeWithTag(COMPOSER_TAG).performTextInput("Hi team. Thanks!")
        compose.onNodeWithTag(COMPOSER_TAG).performTextInputSelection(TextRange(8))
        shows("the build is green")
        assertEquals("Hi team. Thanks!", text)
        hears("The build is green.")
        assertEquals("Hi team. The build is green. Thanks!", text)
        compose.onNodeWithTag(COMPOSER_TAG).performTextInput(" Finally.")
        settle()
        assertEquals("Hi team. The build is green. Finally. Thanks!", text)
    }

    private fun sendsWhatIsBeingSaid() {
        tapMic()
        hears("Fix the")
        ready()
        shows("login page")
        compose.onNodeWithContentDescription("Send").performClick()
        settle()
        assertEquals(listOf("Fix the login page"), sent)
        assertEquals("", text)
        compose.onAllNodesWithTag(COMPOSER_TAG).assertCountEquals(1)
        compose.onNodeWithText("login page", substring = true).assertDoesNotExist()
        assertOff()
        assertTrue(recognizer.isDestroyed)
    }

    @Test
    fun `Send takes what is being said`() {
        show()
        sendsWhatIsBeingSaid()
    }

    @Test
    fun `Send takes what is being said in a coding agent's chat`() {
        show(agent)
        sendsWhatIsBeingSaid()
    }

    @Test
    fun `Send with nothing in the box yet takes only the words being said`() {
        show()
        tapMic()
        shows("hello there")
        compose.onNodeWithContentDescription("Send").performClick()
        settle()
        assertEquals(listOf("hello there"), sent)
        compose.onNodeWithText("hello there").assertDoesNotExist()
    }

    private fun keepsWhatIsGivenBack() {
        tapMic()
        hears("and the tests")
        ready()
        // Given back, and a part heard before the composer has drawn it.
        onMain {
            text = "Fix the login page and the tests"
            recognizer.triggerOnResults(bundle("please"))
        }
        assertEquals("Fix the login page and the tests please", text)
        compose.onNodeWithText("Fix the login page and the tests please").assertIsDisplayed()
        assertListening()
    }

    @Test
    fun `a message given back meanwhile stays`() {
        show()
        keepsWhatIsGivenBack()
    }

    @Test
    fun `a message given back meanwhile stays in a coding agent's chat`() {
        show(agent)
        keepsWhatIsGivenBack()
    }

    @Test
    fun `two parts before the composer is drawn again both stay`() {
        show()
        tapMic()
        onMain {
            recognizer.triggerOnSegmentResults(bundle("one"))
            recognizer.triggerOnSegmentResults(bundle("two"))
        }
        assertEquals("one two", text)
    }

    @Test
    fun `leaving Locus stops it with the words kept, and coming back doesn't turn it on`() {
        show()
        tapMic()
        shows("half a sentence")
        val used = latest
        scenario.moveToState(Lifecycle.State.CREATED)
        assertEquals("half a sentence", text)
        assertTrue(shadowOf(used).isDestroyed)
        scenario.moveToState(Lifecycle.State.RESUMED)
        settle()
        assertOff()
    }

    @Test
    fun `another app in front stops it`() {
        show()
        tapMic()
        shows("half")
        onMain { front.inFront = false }
        assertEquals("half", text)
        assertOff()
    }

    @Test
    fun `a rotation keeps the words and listens on`() {
        show()
        tapMic()
        shows("before the turn")
        val used = latest
        scenario.recreate()
        content(locus)
        settle()
        assertEquals("before the turn", text)
        assertNotSame(used, latest)
        assertListening()
        ready()
        hears("and after")
        assertEquals("before the turn and after", text)
    }

    @Test
    fun `voice mode and reading aloud take the microphone`() {
        show()
        tapMic()
        shows("wait")
        onMain { MicTurn.giveWay() }
        assertEquals("wait", text)
        assertOff()
    }

    @Test
    fun `a call stops it and says why`() {
        show()
        tapMic()
        shows("one moment")
        context.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_CALL
        compose.mainClock.advanceTimeBy(1_000)
        settle()
        assertEquals("one moment", text)
        compose.onNodeWithText("Dictation stopped because another app needs the sound or the microphone. What you said is kept.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        assertOff()
    }

    @Test
    fun `it asks for the microphone, and says so when refused`() {
        shadowOf(context as Application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        allows = false
        show()
        compose.onNodeWithContentDescription("Speak").performClick()
        settle()
        assertEquals(listOf<Any?>(Manifest.permission.RECORD_AUDIO), launched)
        compose.onNodeWithText("Allow microphone").assertIsDisplayed()
        // Nothing else on this phone takes dictation.
        compose.onNodeWithText("Use the phone's dictation").assertDoesNotExist()
        allows = true
        compose.onNodeWithContentDescription("Speak").performClick()
        settle()
        assertListening()
    }

    private fun aSpeechScreen() = shadowOf(context.packageManager).run {
        val screen = ComponentName("com.example.speech", "Screen")
        addActivityIfNotPresent(screen)
        addIntentFilterForActivity(screen, IntentFilter(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply { addCategory(Intent.CATEGORY_DEFAULT) })
    }

    private val screensOpened get() = launched.filterIsInstance<Intent>().count { it.action == RecognizerIntent.ACTION_RECOGNIZE_SPEECH }

    @Test
    fun `without the microphone the phone's own screen is still there`() {
        aSpeechScreen()
        shadowOf(context as Application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        allows = false
        show()
        compose.onNodeWithContentDescription("Speak").performClick()
        settle()
        compose.onNodeWithText("Use the phone's dictation").performClick()
        settle()
        assertEquals(1, screensOpened)
        assertOff()
    }

    @Test
    fun `a phone without a recognizer opens its own screen, without asking for the microphone`() {
        aSpeechScreen()
        shadowOf(context.packageManager).removeService(ComponentName(context, "Recognizer"))
        shadowOf(context as Application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        show()
        compose.onNodeWithContentDescription("Speak").performClick()
        settle()
        assertEquals(1, screensOpened)
        assertEquals(1, launched.size)
    }

    @Test
    fun `a recognizer that has no language at all is left for the phone's screen`() {
        aSpeechScreen()
        show()
        tapMic()
        // The system's recognizer offline, then online.
        repeat(2) { onMain { recognizer.triggerOnError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) } }
        assertEquals(1, screensOpened)
        assertOff()
        compose.onNodeWithContentDescription("Speak").performClick()
        settle()
        assertEquals(2, screensOpened)
    }
}

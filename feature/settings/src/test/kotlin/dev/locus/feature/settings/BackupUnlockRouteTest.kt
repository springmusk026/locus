package dev.locus.feature.settings

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.chatimport.ChatImporter
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Backup & restore with a locked chat (docs/design/app-lock.md, "Backups"): making a backup and setting up automatic ones
 * ask for the unlock first. On Android 9, where the prompt is an activity the test can answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w360dp-h2400dp-mdpi")
class BackupUnlockRouteTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val graph by lazy { TestGraph(scope) }
    private val host = ViewModelHost()
    private val actions = FakeBackupActions()
    private val auto = FakeAutoBackups()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private lateinit var activity: ComponentActivity
    private lateinit var lock: AppLock

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
    }

    @After
    fun close() {
        scenario?.close()
        runBlocking { host.clear() }
        scope.cancel()
    }

    private fun show(locked: Boolean, secure: Boolean = true) {
        lock = AppLock.forTest(graph.settingsRepository, DeviceSecurity { secure }, scope)
        if (locked) lockChat()
        val backup = host.add(BackupViewModel(actions))
        val imports = host.add(ImportChatsViewModel(ApplicationProvider.getApplicationContext(), ChatImporter(graph.conversations)))
        val automatic = host.add(AutoBackupViewModel(auto.autoBackups))
        val appLock = host.add(AppLockSettingsViewModel(lock))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            activity = it
            it.setContent { LocusTheme(darkTheme = false) { BackupRoute(onBack = {}, viewModel = backup, imports = imports, auto = automatic, lock = appLock) } }
        }
        compose.waitForIdle()
    }

    private fun lockChat() = runBlocking {
        lock.setChatLocked("chat", true)
        lock.status.first { it?.settings?.lockedChats?.isNotEmpty() == true }
    }

    /** What the screen has opened since the last look: the unlock, or a system picker. */
    private fun opened(): Intent? {
        compose.waitForIdle()
        return shadowOf(activity).nextStartedActivityForResult?.intent
    }

    private fun assertAsked(): Intent {
        val prompt = assertNotNull(opened(), "the unlock is asked for")
        assertEquals("Unlock to back up locked chats", prompt.getCharSequenceExtra("android.app.extra.TITLE")?.toString())
        return prompt
    }

    private fun answer(prompt: Intent, unlocked: Boolean) {
        compose.runOnUiThread { shadowOf(activity).receiveResult(prompt, if (unlocked) Activity.RESULT_OK else Activity.RESULT_CANCELED, null) }
        compose.waitForIdle()
    }

    private fun tap(text: String) = compose.onNodeWithText(text).performClick().also { compose.waitForIdle() }

    private fun typePassword() {
        listOf("Password", "Password again").forEach { compose.onNode(hasSetTextAction() and hasText(it)).performTextInput("tram twenty eight lisbon") }
    }

    @Test
    fun `backing out of the unlock makes nothing, unlocking goes on to the password and then the file`() {
        show(locked = true)
        tap("Back up now")
        val prompt = assertAsked()
        compose.onNodeWithText("Choose where to save").assertDoesNotExist()
        answer(prompt, unlocked = false)
        compose.onNodeWithText("Choose where to save").assertDoesNotExist()
        assertNull(opened())

        tap("Back up now")
        answer(assertAsked(), unlocked = true)
        typePassword()
        tap("Choose where to save")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, opened()?.action)
    }

    @Test
    fun `it is checked again before a file is made`() {
        show(locked = false)
        tap("Back up now")
        typePassword()
        lockChat()
        tap("Choose where to save")
        answer(assertAsked(), unlocked = false)
        assertNull(opened())
        compose.onNodeWithText("Choose where to save").assertExists()
    }

    @Test
    fun `switching on automatic backups asks first`() {
        show(locked = true)
        tap("Back up automatically")
        val prompt = assertAsked()
        compose.onNodeWithText("Backup password").assertDoesNotExist()
        answer(prompt, unlocked = true)
        compose.onNodeWithText("Backup password").assertExists()
    }

    @Test
    fun `without a locked chat, or a screen lock on the phone, nothing is asked`() {
        show(locked = false)
        tap("Back up now")
        assertNull(opened())
        compose.onNodeWithText("Choose where to save").assertExists()
    }

    @Test
    fun `a phone without a screen lock isn't asked`() {
        show(locked = true, secure = false)
        tap("Back up now")
        assertNull(opened())
        compose.onNodeWithText("Choose where to save").assertExists()
    }
}

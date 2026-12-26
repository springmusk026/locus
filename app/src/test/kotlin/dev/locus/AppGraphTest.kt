package dev.locus

import android.content.Intent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.hilt.work.HiltWorkerFactory
import androidx.test.core.app.ApplicationProvider
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dev.locus.core.data.automation.AutomationBridge
import dev.locus.core.data.automation.AutomationContract
import dev.locus.core.data.backup.BackupManager
import dev.locus.core.data.diagnostics.DiagnosticsRepository
import dev.locus.core.data.integrity.PolicyIntegrity
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.shortcuts.ChatShortcuts
import dev.locus.core.data.updates.UpdateBuild
import dev.locus.core.model.LockSession
import dev.locus.core.model.LockSessions
import dev.locus.core.terminal.TerminalSessions
import dev.locus.widget.LocusWidgetUpdater
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.inject.Inject
import javax.inject.Provider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The app's Hilt graph, as the app module wires it: every @InstallIn module on the app's classpath,
 * plus UpdateBuildModule. Hilt checks the whole graph when it generates this test's components, so a
 * binding the app's entry points need (LocusApplication's fields, MainActivity's, AutomationActivity's,
 * every @HiltViewModel) that nothing provides fails the build of this test. The providers below are
 * the ones LocusApplication and the activities inject; most aren't built, only proven to exist.
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = HiltTestApplication::class)
class AppGraphTest {
    @get:Rule
    val hilt = HiltAndroidRule(this)

    @Inject lateinit var updateBuild: UpdateBuild
    @Inject lateinit var settings: Provider<SettingsRepository>
    @Inject lateinit var appLock: Provider<AppLock>
    @Inject lateinit var shortcuts: Provider<ChatShortcuts>
    @Inject lateinit var bridge: Provider<AutomationBridge>
    @Inject lateinit var workerFactory: Provider<HiltWorkerFactory>
    @Inject lateinit var backup: Provider<BackupManager>
    @Inject lateinit var integrity: Provider<PolicyIntegrity>
    @Inject lateinit var diagnostics: Provider<DiagnosticsRepository>
    @Inject lateinit var widget: Provider<LocusWidgetUpdater>
    @Inject lateinit var terminals: Provider<TerminalSessions>
    @Inject lateinit var storeUpdates: java.util.Optional<dev.locus.core.data.updates.StoreUpdates>
    @Inject lateinit var storeCoordinator: Provider<dev.locus.core.data.updates.StoreUpdateCoordinator>
    @Inject lateinit var stagedDeletes: Provider<dev.locus.feature.chat.StagedChatDeletes>

    @Before
    fun inject() {
        // Robolectric's app has no native library directory; Linux then reports "not installed", as
        // TestContext arranges for the other modules' tests.
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        app.applicationInfo.nativeLibraryDir = File(app.cacheDir, "native").apply { mkdirs() }.path
        hilt.inject()
    }

    @Test
    fun `the update check is told what this build is`() {
        assertEquals(UpdateBuild(enabled = BuildConfig.UPDATE_CHECK_ENABLED, debug = BuildConfig.DEBUG, versionName = BuildConfig.VERSION_NAME), updateBuild)
        // Unit tests run the debug build: dev.locus.debug, which a release APK installs beside.
        assertTrue(updateBuild.debug)
    }

    @Test
    fun `the lock and the shortcuts are one per app`() {
        // Two locks would let one screen unlock while another stays locked (docs/design/app-lock.md).
        assertSame(appLock.get(), appLock.get())
        assertSame(settings.get(), settings.get())
        assertSame(shortcuts.get(), shortcuts.get())
    }

    @Test
    fun `the staged chat deletes are built with no activity, off the main thread, once per app`() {
        // LocusApplication builds them at every start, from Dispatchers.IO, so a restore runs before any chat list (#748).
        var built: Any? = null
        val thread = Thread { built = stagedDeletes.get() }.apply { start(); join() }
        assertFalse(thread.isAlive)
        assertSame(built, stagedDeletes.get())
    }

    @Test
    fun `an automation request that doesn't parse is refused at once`() {
        // START_CHAT without its prompt: refused before anything is shown or run.
        val intent = Intent(AutomationContract.ACTION_START_CHAT)
        val controller = Robolectric.buildActivity(AutomationActivity::class.java, intent)
        try {
            assertTrue(controller.setup().get().isFinishing)
        } finally {
            controller.destroy()
        }
    }

    /** The status and error of each result sent for [request], a START_CHAT from an app Android doesn't name. */
    private fun automationResults(request: (org.robolectric.android.controller.ActivityController<AutomationActivity>) -> Unit): List<Pair<String?, String?>> {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val seen = mutableListOf<Pair<String?, String?>>()
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: Intent) {
                seen += intent.getStringExtra(AutomationContract.EXTRA_STATUS) to intent.getStringExtra(AutomationContract.EXTRA_REQUEST_ID)
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(app, receiver, android.content.IntentFilter("test.RESULT"), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        val result = android.app.PendingIntent.getBroadcast(app, 0, Intent("test.RESULT").setPackage(app.packageName), android.app.PendingIntent.FLAG_MUTABLE)
        val intent = Intent(AutomationContract.ACTION_START_CHAT).putExtra(AutomationContract.EXTRA_PROMPT, "Hello")
            .putExtra(AutomationContract.EXTRA_REQUEST_ID, "r1").putExtra(AutomationContract.EXTRA_RESULT_INTENT, result)
        try {
            request(Robolectric.buildActivity(AutomationActivity::class.java, intent))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        } finally {
            app.unregisterReceiver(receiver)
        }
        return seen
    }

    /** Waits (in real time: the settings are read on another thread) until [ok]. */
    private fun until(ok: () -> Boolean) {
        val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20)
        while (!ok() && System.nanoTime() < end) org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
        assertTrue(ok())
    }

    private fun AutomationActivity.shown() = androidx.lifecycle.ViewModelProvider(this)[AutomationViewModel::class.java].prompt

    @Test
    fun `an automation request's sheet stays through a rotation, and leaving it answers refused once`() {
        val results = automationResults { controller ->
            controller.setup()
            until { controller.get().shown() != null }
            controller.recreate()
            assertFalse(controller.get().isFinishing)
            assertEquals("Hello", (controller.get().shown()?.request as dev.locus.core.data.automation.AutomationRequest.StartChat).prompt)
            controller.pause().stop()
            assertTrue(controller.get().isFinishing, "Home ends the request")
            controller.destroy()
        }
        assertEquals(listOf<Pair<String?, String?>>("refused" to "r1"), results)
    }

    @Test
    fun `a refused automation request is answered once`() {
        val results = automationResults { controller ->
            controller.setup()
            until { controller.get().shown() != null }
            androidx.lifecycle.ViewModelProvider(controller.get())[AutomationViewModel::class.java].decline()
            until { controller.get().isFinishing }
            controller.pause().stop().destroy()
        }
        assertEquals(listOf<Pair<String?, String?>>("refused" to "r1"), results)
    }

    @Test
    fun `everything another app sent is on the automation sheet`() {
        val long = "x".repeat(4_000)
        val workflow = dev.locus.core.data.automation.AutomationRequest.RunWorkflow("w", mapOf("a" to long, "b" to "short"), null)
        assertEquals(listOf<Pair<String?, String>>("a" to long, "b" to "short"), requestTexts(workflow))
        assertEquals(listOf<Pair<String?, String>>(null to long), requestTexts(dev.locus.core.data.automation.AutomationRequest.Event("e", long, null)))
    }

    @Test
    fun `only the Play build has store updates`() {
        // Unit tests run the GitHub build's graph: no :store:play module, so nothing binds StoreUpdates
        // and nothing asks Play (docs/design/updates.md, "Play build").
        assertTrue(storeUpdates.isEmpty)
        assertTrue(!storeCoordinator.get().enabled)
    }

    @Test
    fun `returning from an IntentSender screen doesn't lock Locus`() {
        // Google Play's update screens launch through StartIntentSenderForResult, which reaches
        // startIntentSenderForResult, not startActivityForResult (docs/design/app-lock.md).
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        try {
            val activity = controller.get()
            val lock = appLock.get()
            activity.appLock = lock
            val app = ApplicationProvider.getApplicationContext<android.app.Application>()
            val sender = android.app.PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE).intentSender
            val launcher = activity.activityResultRegistry.register("play-update", ActivityResultContracts.StartIntentSenderForResult()) {}
            assertTrue(!lock.expectingReturn)
            launcher.launch(IntentSenderRequest.Builder(sender).build())
            assertTrue(lock.expectingReturn, "the launch went through startIntentSenderForResult")

            // Lock after "immediately": the trip to Play's screen and back keeps Locus open.
            val unlocked = LockSession(unlocked = true, expectingReturn = lock.expectingReturn)
            val away = LockSessions.background(unlocked, now = 1_000)
            val back = LockSessions.foreground(away, now = 4_000, lockAfterMinutes = 0)
            assertTrue(back.unlocked, "still open after Play's screen")
            // Without the override it would have locked.
            assertFalse(LockSessions.foreground(LockSessions.background(LockSession(unlocked = true), 1_000), 4_000, 0).unlocked)
        } finally {
            controller.destroy()
        }
    }
}

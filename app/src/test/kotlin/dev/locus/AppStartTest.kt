package dev.locus

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Process
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dagger.hilt.internal.GeneratedComponentManager
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.lock.AppLock
import dev.locus.core.datastore.DiagnosticsLog
import dev.locus.feature.chat.ReadAloudViewModel
import dev.locus.feature.onboarding.OnboardingGateViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import javax.inject.Inject
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a start of Locus makes the main thread do before the first frame (docs/design/app-start.md, "What starts when"):
 * the app's whole graph with every singleton counted, so nothing drifts back into `Application.onCreate`.
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = HiltTestApplication::class)
class AppStartTest {
    @get:Rule
    val hilt = HiltAndroidRule(this)

    // What LocusApplication injects.
    @Inject lateinit var workerFactory: dagger.Lazy<HiltWorkerFactory>
    @Inject lateinit var start: dagger.Lazy<AppStart>

    @Inject lateinit var prompt: dagger.Lazy<PromptStarts>
    @Inject lateinit var later: dagger.Lazy<LaterStarts>

    @Inject lateinit var appLock: dagger.Lazy<AppLock>
    @Inject lateinit var theme: dagger.Lazy<StartTheme>
    @Inject @ApplicationScope lateinit var scope: CoroutineScope

    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun inject() {
        app.applicationInfo.nativeLibraryDir = File(app.cacheDir, "native").apply { mkdirs() }.path
        hilt.inject()
    }

    /** Locus's own singletons Hilt has built so far, by class name. */
    private fun built(): Set<String> {
        val names = sortedSetOf<String>()
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        fun visit(component: Any) {
            if (!seen.add(component)) return
            for (field in component.javaClass.declaredFields) {
                val value = field.apply { isAccessible = true }.get(component) ?: continue
                if (value is dagger.internal.DoubleCheck<*>) {
                    val instance = value.javaClass.getDeclaredField("instance").apply { isAccessible = true }.get(value)
                    instance?.javaClass?.name?.takeIf { it.startsWith("dev.locus.") }?.let(names::add)
                } else if ("SingletonC" in value.javaClass.name) {
                    visit(value)
                }
            }
        }
        visit((app as GeneratedComponentManager<*>).generatedComponent())
        return names.mapTo(sortedSetOf()) { it.substringAfterLast('.') }
    }

    @Test
    fun `the main thread builds only the lock, the theme and the settings they read`() {
        workerFactory.get()
        start.get().onMain(app)

        val unexpected = built() - ON_MAIN
        assertEquals(emptySet(), unexpected, "Built on the main thread before the first frame: start it in PromptStarts or LaterStarts")
    }

    @Test
    fun `the activity and the view models it has from the first frame don't build the agent`() {
        start.get().onMain(app)
        val activity = Robolectric.buildActivity(MainActivity::class.java).create()
        val models = ViewModelProvider(activity.get())
        for (model in listOf(OnboardingGateViewModel::class, StartChatViewModel::class, ReadAloudViewModel::class)) {
            models[model]
            assertEquals(emptySet(), built() intersect AGENT, "${model.simpleName} builds the agent on the main thread before the first frame: inject it as dagger.Lazy")
        }
        activity.close()
    }

    @Test
    fun `everything else starts on another thread while the main one is busy`() {
        // As LocusApplication gives it to WorkManager.
        WorkManager.initialize(app, Configuration.Builder().setWorkerFactory(workerFactory.get()).build())
        start.get().onMain(app)
        var failure: Throwable? = null
        val behind = thread(name = BEHIND) {
            failure = runCatching { runBlocking { prompt.get().start(rescheduleTasks = false); later.get().start() } }.exceptionOrNull()
        }
        // The main thread waits here, as it does while the first screen is built: anything that needed it would hang.
        behind.join(60_000)

        assertFalse(behind.isAlive, "Something waits for the main thread: " + behind.stackTrace.joinToString("\n"))
        assertNull(failure)
        // A step that fails is only recorded, so the ones after it still start: here none may, but for the bundled
        // SQLite's library, which only a phone has. What the steps left running has no Keystore here and may fail.
        val errors = DiagnosticsLog.forApp(app).entries().filter { it.kind == DiagnosticsLog.Kind.ERROR && "Thread: $BEHIND" in it.text && "BundledSQLiteDriver" !in it.text }
        assertEquals(emptyList(), errors.map { it.title + "\n" + it.text.take(2_000) })
        val built = built()
        for (name in STARTED) assertTrue(name in built, "$name didn't start; built: $built")
    }

    /** [PromptStarts] and [LaterStarts] as Hilt makes them, telling [asked] each thing they start, by class name. */
    private inline fun <reified T : Any> recording(asked: MutableList<String>): T {
        val fields = checkNotNull(if (T::class == PromptStarts::class) prompt.get() else later.get())
        val constructor = T::class.java.declaredConstructors.single()
        val values = T::class.java.declaredFields.filter { !it.isSynthetic && !java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { field ->
            val value = field.apply { isAccessible = true }.get(fields)
            if (value !is dagger.Lazy<*>) value else dagger.Lazy { value.get().also { asked += it!!.javaClass.simpleName } }
        }
        return constructor.newInstance(*values.toTypedArray()) as T
    }

    @Test
    fun `what notifies and answers starts in its order, and what can wait only after the first frame`() {
        startedFor(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val waiting = Collections.synchronizedList(mutableListOf<String>())
        val frame = FirstFrame()
        val starting = AppStart(scope, appLock.get(), theme.get(), frame, recording(asked), recording(waiting))
        starting.start(app, rescheduleTasks = false)
        runBlocking {
            withTimeout(30_000) { while ("Reminders" !in asked) delay(5) }
            delay(100)
            assertEquals(emptyList(), waiting.toList(), "started before the first frame")
            frame.drawn()
            // Well before the wait's own limit would let it go.
            withTimeout(FirstFrame.LIMIT_MS / 2) { while ("ChatShortcuts" !in waiting) delay(5) }
            withTimeout(30_000) { while ("AgentHome" !in waiting) delay(5) }
        }
        assertEquals("ShareCopies", asked.first())
        assertTrue(asked.indexOf("TelegramRemoteHub") in 0 until asked.indexOf("AttentionNotifier"), "$asked")
    }

    private fun startedFor(importance: Int) = shadowOf(app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).setProcesses(
        listOf(ActivityManager.RunningAppProcessInfo(app.packageName, Process.myPid(), arrayOf(app.packageName)).also { it.importance = importance }),
    )

    @Test
    fun `what can wait starts after the first screen, or soon when none comes`() = runTest {
        startedFor(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val frame = FirstFrame()
        val waiting = async { frame.awaitIfComing() }
        runCurrent()
        assertFalse(waiting.isCompleted)
        frame.drawn()
        waiting.await()
        assertEquals(0, currentTime)

        FirstFrame().awaitIfComing()
        assertEquals(FirstFrame.LIMIT_MS, currentTime)
    }

    @Test
    fun `a process started without a screen waits for none`() = runTest {
        startedFor(ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE)
        FirstFrame().awaitIfComing()
        assertEquals(0, currentTime)
    }

    private companion object {
        const val BEHIND = "behind-the-screen"

        /** What the lock and the theme need: the settings with their seals, and what the settings are built from. */
        val ON_MAIN = setOf(
            "AppLock", "ChatGptSignIn", "ConnectedFolderRepository", "DiagnosticsLog", "EndpointIntegrityKey", "FirstFrame", "IntegrityAlerts",
            "KeystoreIntegrityKey", "NetworkSwitches", "ProviderAccess", "ProviderErrorLog", "ProviderHttpClients", "ProviderLimits",
            "SealedSettingsStore", "SecretStore", "SettingsRepository", "StartTheme", "VaultFormat", "VaultKeys", "Workspace",
        )

        /** The agent with its tools, and what needs it. */
        val AGENT = setOf("AgentRunner", "SubagentRunner", "ChatDeleter", "StagedChatDeletes", "TelegramRemoteHub", "TaskRepository", "BackupManager")

        val STARTED = listOf("PolicyIntegrity", "AttentionNotifier", "RunFinishedWatch", "TelegramRemoteHub", "ShareCopies", "StagedChatDeletes", "LocusWidgetUpdater", "ChatShortcuts", "LinuxAutostart", "Updates")
    }
}

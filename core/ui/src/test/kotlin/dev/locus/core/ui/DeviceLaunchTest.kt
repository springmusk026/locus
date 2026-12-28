package dev.locus.core.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ToolResult
import dev.locus.core.data.device.deviceTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What device_play_media and device_directions really start, with and without an app for it, and off screen. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeviceLaunchTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        // Starting an activity nobody has fails, as on a phone.
        shadowOf(app).checkActivities(true)
    }

    @After
    fun tearDown() {
        process.currentState = Lifecycle.State.CREATED
        Dispatchers.resetMain()
    }

    private suspend fun run(tool: String, vararg args: Pair<String, String>): ToolResult =
        deviceTools(app).single { it.spec.name == tool }.execute(buildJsonObject { args.forEach { (k, v) -> put(k, v) } })

    private suspend fun navigate() =
        deviceTools(app).single { it.spec.name == "device_directions" }.execute(buildJsonObject { put("place", "Paris"); put("navigate", true) })

    /**
     * Whether Locus is on screen, as the tools read it. Nothing starts the process's lifecycle in a library's tests, and its
     * class isn't on this module's compile classpath.
     */
    private val process: LifecycleRegistry
        get() = (Class.forName("androidx.lifecycle.ProcessLifecycleOwner").getMethod("get").invoke(null) as LifecycleOwner).lifecycle as LifecycleRegistry

    private fun onScreen(block: suspend () -> Unit) = runTest {
        process.currentState = Lifecycle.State.STARTED
        block()
    }

    private fun install(name: String, action: String, scheme: String? = null) {
        val component = ComponentName("com.example.$name", "com.example.$name.Main")
        val packages = shadowOf(app.packageManager)
        packages.addActivityIfNotPresent(component)
        packages.addIntentFilterForActivity(component, IntentFilter(action).apply { addCategory(Intent.CATEGORY_DEFAULT); scheme?.let(::addDataScheme) })
    }

    private val started: String? get() = shadowOf(app).nextStartedActivity?.let { it.dataString ?: it.action }

    @Test
    fun `in the background nothing is started`() = runTest {
        install("music", "android.media.action.MEDIA_PLAY_FROM_SEARCH")
        install("maps", Intent.ACTION_VIEW, "google.navigation")
        for (result in listOf(run("device_play_media", "artist" to "ABBA"), navigate())) {
            assertTrue(result.isError && "in the background" in result.content, result.content)
        }
        assertNull(started)
    }

    @Test
    fun `with no app each says so`() = onScreen {
        for (result in listOf(run("device_play_media", "artist" to "ABBA"), navigate())) assertTrue(result.isError && result.content.startsWith("No m"), result.content)
        assertNull(started)
    }

    @Test
    fun `the apps get the request, and the map stands in for navigation`() = onScreen {
        install("music", "android.media.action.MEDIA_PLAY_FROM_SEARCH")
        install("map", Intent.ACTION_VIEW, "geo")
        assertTrue(run("device_play_media", "artist" to "ABBA").content.startsWith("Asked the music app"))
        assertEquals("android.media.action.MEDIA_PLAY_FROM_SEARCH", started)
        assertTrue("Nothing is navigating" in navigate().content)
        assertEquals("geo:0,0?q=Paris", started)
        install("navigator", Intent.ACTION_VIEW, "google.navigation")
        assertTrue(navigate().content.startsWith("Asked the maps app"))
        assertEquals("google.navigation:q=Paris", started)
    }
}

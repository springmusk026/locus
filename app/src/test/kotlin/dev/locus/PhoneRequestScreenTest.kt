package dev.locus

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.device.PermissionRationale
import dev.locus.core.data.device.PhoneRequest
import dev.locus.core.designsystem.LocusTheme
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a tool asks through the screen (docs/design/android-bridge.md) is still asked, once, after the phone turns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneRequestScreenTest {
    class Screen : ComponentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContent { LocusTheme { PhoneRequestScreen(request) { id, value -> answers += id to value } } }
        }
    }

    private companion object {
        var request: PhoneRequest? = null
        val answers = mutableListOf<Pair<Long, Any?>>()
    }

    private val calendar = PhoneRequest.Permissions(
        7, listOf(Manifest.permission.WRITE_CALENDAR), PermissionRationale("Let Locus use your calendar", "To add the event", "Turn it on in Settings"),
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, Screen::class.java))
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        request = calendar
        answers.clear()
    }

    @Test
    fun `the explanation before Android's prompt stays when the phone turns, and its answer goes to the request`() {
        ActivityScenario.launch(Screen::class.java).use { scenario ->
            settle()
            assertTrue(shows(calendar.rationale.title), said())
            scenario.recreate()
            settle()
            assertTrue(shows(calendar.rationale.title), said())
            assertTrue(answers.isEmpty())
            tap(ApplicationProvider.getApplicationContext<Context>().getString(dev.locus.feature.settings.R.string.settings_phone_not_now))
            settle()
            assertEquals(listOf<Pair<Long, Any?>>(7L to false), answers)
            assertFalse(shows(calendar.rationale.title))
        }
    }

    private fun settle() = repeat(3) {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
    }

    private fun shows(text: String) = nodes().any { node -> node.labels().any { it == text } }

    private fun said() = nodes().flatMap { it.labels() }.toString()

    private fun tap(label: String) {
        val node = nodes().first { it.config.getOrNull(SemanticsActions.OnClick) != null && label in it.labels() }
        node.config[SemanticsActions.OnClick].action!!.invoke()
    }

    private fun SemanticsNode.labels() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    /** Every node on screen, in every window: a sheet is a window of its own. */
    private fun nodes(): List<SemanticsNode> {
        val global = Class.forName("android.view.WindowManagerGlobal")

        @Suppress("UNCHECKED_CAST")
        val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(global.getMethod("getInstance").invoke(null)) as List<View>
        fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
        return views.filter { it.isAttachedToWindow }.mapNotNull(::composeRoot).flatMap { all(it.semanticsOwner.rootSemanticsNode) }
    }

    private fun composeRoot(view: View): ViewRootForTest? = when (view) {
        is ViewRootForTest -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
        else -> null
    }
}

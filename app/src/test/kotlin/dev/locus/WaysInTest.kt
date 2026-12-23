package dev.locus

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.XmlResourceParser
import android.service.quicksettings.TileService
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.automation.AutomationContract
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The ways into Locus that the merged manifest and res/xml declare (docs/design/android-bridge.md):
 * each intent other apps and the system send reaches the component that handles it, and the static
 * shortcuts only use actions MainActivity takes. A renamed action or a lost intent filter would
 * otherwise only show on a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WaysInTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val pm: PackageManager = app.packageManager

    /** The activities (or activity aliases) an implicit [intent] reaches inside Locus. */
    private fun activitiesFor(intent: Intent): List<String> =
        pm.queryIntentActivities(intent.setPackage(app.packageName), 0).map { it.activityInfo.name }

    @Test
    fun `shares from other apps reach MainActivity`() {
        val text = Intent(Intent.ACTION_SEND).setType("text/plain").addCategory(Intent.CATEGORY_DEFAULT)
        assertEquals(listOf(MainActivity::class.java.name), activitiesFor(text))
        val files = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/png").addCategory(Intent.CATEGORY_DEFAULT)
        assertEquals(listOf(MainActivity::class.java.name), activitiesFor(files))
    }

    @Test
    fun `selected text reaches its sheet and the assist gesture its alias`() {
        // Selected text opens the text-selection sheet (Rewrite, Fix grammar, Shorter, Translate, Ask),
        // which replaced the "Ask Locus" alias; its Ask does what the alias did (docs/design/everyday-tools.md).
        val selected = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").addCategory(Intent.CATEGORY_DEFAULT)
        assertEquals(listOf(ProcessTextActivity::class.java.name), activitiesFor(selected))
        assertEquals(dev.locus.core.data.device.TextSelectionMenu.ACTIVITY, ProcessTextActivity::class.java.name)
        assertTrue(pm.getActivityInfo(ComponentName(app, ProcessTextActivity::class.java), 0).exported)
        val assist = Intent(Intent.ACTION_ASSIST).addCategory(Intent.CATEGORY_DEFAULT)
        assertEquals(listOf("dev.locus.AssistLocus"), activitiesFor(assist))
    }

    @Test
    fun `turning the text-selection entry off takes it out of the menu`() {
        val menu = dev.locus.core.data.device.TextSelectionMenu
        val selected = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").addCategory(Intent.CATEGORY_DEFAULT)
        assertTrue(menu.isOn(app))
        menu.set(app, false)
        assertEquals(false, menu.isOn(app))
        assertEquals(emptyList(), activitiesFor(selected))
        menu.set(app, true)
        assertTrue(menu.isOn(app))
        assertEquals(listOf(ProcessTextActivity::class.java.name), activitiesFor(selected))
    }

    @Test
    fun `every automation action reaches AutomationActivity`() {
        val actions = listOf(
            AutomationContract.ACTION_START_CHAT,
            AutomationContract.ACTION_RUN_WORKFLOW,
            AutomationContract.ACTION_RUN_TASK,
            AutomationContract.ACTION_EVENT,
        )
        for (action in actions) {
            assertEquals(listOf(AutomationActivity::class.java.name), activitiesFor(Intent(action).addCategory(Intent.CATEGORY_DEFAULT)), action)
        }
        // Exported without a permission, so apps that can't declare RUN_TASK can still ask; the activity confirms.
        val info = pm.getActivityInfo(ComponentName(app, AutomationActivity::class.java), 0)
        assertTrue(info.exported)
        assertEquals(null, info.permission)
    }

    @Test
    fun `the tiles are bound only by the system`() {
        val tiles = pm.queryIntentServices(Intent(TileService.ACTION_QS_TILE).setPackage(app.packageName), 0)
        // Ask Locus, and Talk to Locus (voice mode).
        assertEquals(listOf(AskTileService::class.java.name, VoiceTileService::class.java.name), tiles.map { it.serviceInfo.name })
        for (tile in tiles) assertEquals(android.Manifest.permission.BIND_QUICK_SETTINGS_TILE, tile.serviceInfo.permission, tile.serviceInfo.name)
    }

    @Test
    fun `each widget's receiver takes widget updates and names its provider info`() {
        val receivers = pm.queryBroadcastReceivers(Intent(android.appwidget.AppWidgetManager.ACTION_APPWIDGET_UPDATE).setPackage(app.packageName), 0)
            .map { it.activityInfo.name }.toSet()
        val widgets = mapOf(
            dev.locus.widget.LocusWidgetReceiver::class.java to R.xml.locus_widget_info,
            dev.locus.widget.LocusUsageWidgetReceiver::class.java to R.xml.locus_usage_widget_info,
            dev.locus.widget.LocusNeedsYouWidgetReceiver::class.java to R.xml.locus_needs_you_widget_info,
        )
        assertEquals(widgets.keys.map { it.name }.toSet(), receivers)
        val ns = "http://schemas.android.com/apk/res/android"
        for ((receiver, xmlId) in widgets) {
            val info = pm.getReceiverInfo(ComponentName(app, receiver), PackageManager.GET_META_DATA)
            // Exported so the launcher can reach it (without a permission, as every widget provider).
            assertTrue(info.exported, receiver.name)
            assertEquals(xmlId, info.metaData.getInt(android.appwidget.AppWidgetManager.META_DATA_APPWIDGET_PROVIDER), receiver.name)
            val xml: XmlResourceParser = app.resources.getXml(xmlId)
            while (xml.next() != XmlResourceParser.START_TAG) Unit
            assertEquals("appwidget-provider", xml.name)
            // Pushed by LocusWidgetUpdater, never polled; home screen only, not the lock screen.
            assertEquals(0, xml.getAttributeIntValue(ns, "updatePeriodMillis", -1), receiver.name)
            assertEquals(android.appwidget.AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN, xml.getAttributeIntValue(ns, "widgetCategory", -1), receiver.name)
        }
    }

    @Test
    fun `static shortcuts open MainActivity with actions it takes`() {
        val shortcuts = mutableMapOf<String, String>()
        var id: String? = null
        val ns = "http://schemas.android.com/apk/res/android"
        val xml: XmlResourceParser = app.resources.getXml(R.xml.shortcuts)
        while (xml.next() != XmlResourceParser.END_DOCUMENT) {
            if (xml.eventType != XmlResourceParser.START_TAG) continue
            when (xml.name) {
                "shortcut" -> id = xml.getAttributeValue(ns, "shortcutId")
                "intent" -> {
                    val target = xml.getAttributeValue(ns, "targetClass")
                    assertEquals(if (id == "voice") LaunchActions.VOICE_ENTRY else MainActivity::class.java.name, target)
                    shortcuts[checkNotNull(id)] = xml.getAttributeValue(ns, "action")
                }
            }
        }
        // The ids ShareViewModel.reportShortcutUsed reports for each action.
        assertEquals(
            mapOf("new_chat" to LaunchActions.NEW_CHAT, "voice" to LaunchActions.VOICE, "workspace" to LaunchActions.WORKSPACE),
            shortcuts,
        )
        shortcuts.values.forEach { assertEquals(it, LaunchActions.resolve(it)) }
    }

    @Test
    fun `voice mode opens from Locus's own shortcut and tile only`() {
        val entry = app.packageManager.getActivityInfo(ComponentName(app, LaunchActions.VOICE_ENTRY), 0)
        assertEquals(false, entry.exported)
        assertEquals(MainActivity::class.java.name, entry.targetActivity)
        fun taken(action: String, className: String?) =
            LaunchActions.accepted(Intent(action).apply { className?.let { setClassName(app, it) } }).action
        assertEquals(LaunchActions.VOICE, taken(LaunchActions.VOICE, LaunchActions.VOICE_ENTRY))
        // From anywhere else it is a new chat, where the microphone is a tap away.
        assertEquals(LaunchActions.NEW_CHAT, taken(LaunchActions.VOICE, MainActivity::class.java.name))
        assertEquals(LaunchActions.NEW_CHAT, taken(LaunchActions.VOICE, null))
        // Everything else is taken as it came.
        for (action in LaunchActions.ALL - LaunchActions.VOICE + Intent.ACTION_SEND) assertEquals(action, taken(action, MainActivity::class.java.name))
    }
}

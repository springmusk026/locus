package dev.locus

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The "Talk to Locus" quick settings tile: a tap opens MainActivity with the Voice shortcut's action,
 * which opens a new chat in voice mode, after unlocking a locked phone. Lock Locus is MainActivity's
 * gate (VoiceTileLockTest); the tile never goes around it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [VoiceTileServiceTest.RecordingTileShadow::class])
class VoiceTileServiceTest {
    /**
     * [AskTileServiceTest.CollapsingTileShadow] that also notes each TileService.requestListeningState call,
     * which Robolectric's shadow ignores (the real one reaches System UI through a binder).
     */
    @Implements(TileService::class)
    class RecordingTileShadow : AskTileServiceTest.CollapsingTileShadow() {
        companion object {
            val requested = java.util.concurrent.CopyOnWriteArrayList<ComponentName>()

            @JvmStatic
            @Implementation
            @Suppress("UnusedParameter") // the signature Robolectric matches
            fun requestListeningState(context: Context, component: ComponentName) {
                requested += component
            }
        }
    }

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun tile(): Pair<VoiceTileService, AskTileServiceTest.CollapsingTileShadow> {
        val tile = Robolectric.buildService(VoiceTileService::class.java).create().get()
        return tile to Shadow.extract(tile)
    }

    /** The intent the tap handed Android, checked as AskTileServiceTest checks the ask tile's. */
    private fun openedIntent(shadow: AskTileServiceTest.CollapsingTileShadow): Intent {
        val pendingShadow = shadowOf(assertNotNull(shadow.collapsedTo))
        assertTrue(pendingShadow.isActivity)
        // Immutable: whoever gets hold of it can't change where it goes.
        assertTrue(pendingShadow.isImmutable)
        val intent = pendingShadow.savedIntent
        assertEquals(ComponentName(app, LaunchActions.VOICE_ENTRY), intent.component)
        assertEquals(LaunchActions.VOICE, intent.action)
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        assertEquals(flags, intent.flags and flags)
        // No extras: nothing but the action says what to open.
        assertNull(intent.extras)
        return intent
    }

    @Test
    fun `a tap opens a new chat in voice mode`() {
        val (tile, shadow) = tile()
        tile.onClick()
        val intent = openedIntent(shadow)
        // MainActivity takes it as the Voice shortcut's action, which opens the new chat with voice mode on.
        val action = assertNotNull(LaunchActions.resolve(LaunchActions.accepted(intent).action))
        val backStack = mutableListOf<NavKey>(ConversationsRoute)
        kotlinx.coroutines.runBlocking { AppNavigation.launch(backStack, action, newChat = { "c1" }, focusAsk = { error("not the ask bar") }) }
        assertEquals(listOf(ConversationsRoute, ChatRoute("c1", voice = true)), backStack)
    }

    @Test
    fun `on a locked phone it unlocks first`() {
        val (tile, shadow) = tile()
        shadow.setLocked(true)
        tile.onClick()
        assertFalse(tile.isLocked)
        openedIntent(shadow)
    }

    @Test
    fun `nothing opens before a tap, and the tile always shows as available`() {
        val (tile, shadow) = tile()
        tile.onStartListening()
        // Never unavailable: a tap is how voice mode shows what's missing.
        assertEquals(Tile.STATE_INACTIVE, tile.qsTile.state)
        assertNull(shadow.collapsedTo)
    }

    @Test
    fun `the subtitle says when the microphone isn't allowed yet`() {
        val (tile, _) = tile()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        tile.onStartListening()
        assertEquals("Needs microphone", tile.qsTile.subtitle)
        assertEquals(Tile.STATE_INACTIVE, tile.qsTile.state)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        tile.onStartListening()
        assertEquals("Voice mode", tile.qsTile.subtitle)
        assertEquals(Tile.STATE_INACTIVE, tile.qsTile.state)
    }

    @Test
    fun `without the microphone a tap still opens voice mode, which asks for it`() {
        val (tile, shadow) = tile()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        tile.onStartListening()
        tile.onClick()
        openedIntent(shadow)
    }

    @Test
    fun `refreshing the tile from Locus asks Android to start listening for this tile`() {
        RecordingTileShadow.requested.clear()
        VoiceTile.refresh(app)
        assertEquals(listOf(ComponentName(app, VoiceTileService::class.java)), RecordingTileShadow.requested)
    }
}

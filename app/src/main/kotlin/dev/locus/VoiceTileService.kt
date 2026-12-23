package dev.locus

import android.Manifest
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * The "Talk to Locus" quick settings tile: opens a new chat in voice mode, through the Voice launcher
 * shortcut's [LaunchActions.VOICE] (docs/design/android-bridge.md, docs/design/voice-mode.md). Like
 * [AskTileService] it opens MainActivity (by its [LaunchActions.VOICE_ENTRY] alias), so Lock Locus asks first and setup comes first when there's
 * no model yet; the intent waits and voice mode opens after.
 *
 * Always [Tile.STATE_INACTIVE]: it's a button, not a switch (active would read as "the microphone is
 * on"), and an unavailable tile can't be tapped, while a tap is what shows why voice mode can't run.
 * The subtitle says when the microphone isn't allowed yet; voice mode asks for it when it opens.
 */
class VoiceTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) subtitle = getString(VoiceTile.subtitle(VoiceTile.micAllowed(this@VoiceTileService)))
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(LaunchActions.VOICE)
            .setClassName(this, LaunchActions.VOICE_ENTRY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val open = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // From Android 14 only the PendingIntent form is allowed (the Intent one throws).
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            } else {
                openBefore34(intent)
            }
        }
        // On a locked phone, unlock first: Locus's chats aren't shown over the lock screen.
        if (isLocked) unlockAndRun(open) else open()
    }

    /** Only below Android 14, where the Intent form is the one that works. */
    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openBefore34(intent: Intent) = startActivityAndCollapse(intent)
}

/** What the voice tile shows, kept apart from the service so tests can read it. */
internal object VoiceTile {
    fun micAllowed(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun subtitle(micAllowed: Boolean): Int = if (micAllowed) R.string.tile_voice_ready else R.string.tile_voice_needs_mic

    /**
     * Asks Android to show the tile again (an active tile is only redrawn when asked), so the subtitle
     * follows the microphone permission once voice mode has asked for it. Does nothing when the tile
     * isn't added.
     */
    fun refresh(context: Context) {
        runCatching { TileService.requestListeningState(context, ComponentName(context, VoiceTileService::class.java)) }
    }
}

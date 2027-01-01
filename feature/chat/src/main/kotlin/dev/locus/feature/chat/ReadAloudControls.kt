package dev.locus.feature.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import dev.locus.core.data.R as DataR

/** What the lock screen and a headset can do with the reply being read; [locked]: nothing but stop it, until Locus is opened. */
internal data class ReadAloudPlayer(val paused: Boolean, val back: Boolean, val forward: Boolean, val locked: Boolean = false) {
    /** As [PlaybackState.getActions]: on Android 13+ the lock screen's buttons come from these. */
    val actions: Long
        get() {
            val controls = PlaybackState.ACTION_PLAY_PAUSE or
                (if (paused) PlaybackState.ACTION_PLAY else PlaybackState.ACTION_PAUSE) or
                (if (back) PlaybackState.ACTION_SKIP_TO_PREVIOUS else 0L) or
                (if (forward) PlaybackState.ACTION_SKIP_TO_NEXT else 0L)
            return PlaybackState.ACTION_STOP or (if (locked) 0L else controls)
        }
}

/**
 * What can be done with [ReadAloud] from outside Locus now; null while nothing is read. With Lock Locus on, or a locked chat
 * ([guarded]), a reply paused off screen goes on only from Locus: whoever holds the phone could have it read to them.
 */
internal fun ReadAloud.player(guarded: Boolean): ReadAloudPlayer? = reading?.let {
    ReadAloudPlayer(paused, back = place.back != null, forward = place.forward != null, locked = guarded && paused && !onScreen)
}

/**
 * The reading bar's buttons on the lock screen, in the notifications and on a headset while [reader] reads
 * (docs/design/voice-mode.md, "From the lock screen and a headset"): Android's own [MediaSession] with a media notification,
 * which need no permission. They never say what is read or from which chat. Without a foreground service Android may still
 * freeze or end Locus behind a locked screen. Main thread only.
 */
internal class ReadAloudControls(private val context: Context, private val reader: ReadAloud, private val guarded: () -> Boolean) {
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private var session: MediaSession? = null
    private var silence: AudioTrack? = null

    private val callback = object : MediaSession.Callback() {
        override fun onPlay() {
            if (reader.player(guarded())?.locked == false) reader.resume()
        }

        override fun onPause() = reader.pause()
        override fun onStop() = reader.stop()
        override fun onSkipToNext() { reader.place.forward?.let(reader::skipTo) }
        override fun onSkipToPrevious() { reader.place.back?.let(reader::skipTo) }
    }

    /** The notification's buttons, which Android before 13 shows instead of the session's own, and swiping it away. */
    private val buttons = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = press(intent.action)
    }

    /** [player] as it is now; null takes the controls away, also ones left by a Locus that was ended while it read. */
    fun show(player: ReadAloudPlayer?) {
        if (player == null) {
            release()
            return
        }
        val session = session ?: open().also { session = it }
        session.setPlaybackState(
            PlaybackState.Builder().setActions(player.actions)
                .setState(if (player.paused) PlaybackState.STATE_PAUSED else PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build(),
        )
        notifications.notify(NOTIFICATION, notification(session, player))
    }

    private fun press(action: String?) = when (action) {
        PLAY -> callback.onPlay()
        PAUSE -> callback.onPause()
        BACK -> callback.onSkipToPrevious()
        FORWARD -> callback.onSkipToNext()
        STOP -> callback.onStop()
        else -> Unit
    }

    private fun open(): MediaSession {
        val filter = IntentFilter().apply { listOf(PLAY, PAUSE, BACK, FORWARD, STOP).forEach(::addAction) }
        ContextCompat.registerReceiver(context, buttons, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        silence = runCatching(::playSilence).getOrNull()
        return MediaSession(context, "ReadAloud").apply {
            setCallback(callback, Handler(Looper.getMainLooper()))
            setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, context.getString(R.string.chat_readaloud_controls_title)).build())
            setSessionActivity(openLocus())
            isActive = true
        }
    }

    private fun release() {
        notifications.cancel(NOTIFICATION)
        val open = session ?: return
        session = null
        context.unregisterReceiver(buttons)
        open.release()
        silence?.release()
        silence = null
    }

    /**
     * A moment of silence of Locus's own. Android gives a headset's buttons to the app with a session that last played
     * sound itself (https://developer.android.com/media/legacy/media-buttons), and the phone's voice plays in its engine's app.
     */
    private fun playSilence(): AudioTrack {
        val sound = ByteArray(SILENCE_RATE / SILENCE_PARTS * 2)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SILENCE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(sound.size).build()
        track.write(sound, 0, sound.size)
        track.play()
        return track
    }

    private fun notification(session: MediaSession, player: ReadAloudPlayer): Notification {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.chat_screen_read_aloud), NotificationManager.IMPORTANCE_LOW)
        channel.description = context.getString(R.string.chat_readaloud_channel_note)
        notifications.createNotificationChannel(channel)
        val shown = if (player.locked) emptyList() else listOfNotNull(
            button(BACK, android.R.drawable.ic_media_previous, R.string.chat_readaloud_back).takeIf { player.back },
            if (player.paused) button(PLAY, android.R.drawable.ic_media_play, R.string.chat_readaloud_resume)
            else button(PAUSE, android.R.drawable.ic_media_pause, R.string.chat_readaloud_pause),
            button(FORWARD, android.R.drawable.ic_media_next, R.string.chat_readaloud_forward).takeIf { player.forward },
        )
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(DataR.drawable.ic_stat_agent)
            .setContentTitle(context.getString(R.string.chat_readaloud_controls_title))
            .setContentIntent(openLocus())
            .setDeleteIntent(pressed(STOP))
            .setCategory(Notification.CATEGORY_TRANSPORT)
            // It says nothing about the chat, so it can show on a locked phone.
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setActions(*shown.toTypedArray())
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(*shown.indices.toList().toIntArray()))
            .build()
    }

    private fun button(action: String, icon: Int, label: Int): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(context, icon), context.getString(label), pressed(action)).build()

    private fun pressed(action: String): PendingIntent =
        PendingIntent.getBroadcast(context, NOTIFICATION, Intent(action).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun openLocus(): PendingIntent? = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
        PendingIntent.getActivity(context, NOTIFICATION, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    internal companion object {
        const val NOTIFICATION = 0x72656164
        private const val CHANNEL = "read_aloud"
        private const val PLAY = "dev.locus.readaloud.PLAY"
        private const val PAUSE = "dev.locus.readaloud.PAUSE"
        private const val BACK = "dev.locus.readaloud.BACK"
        private const val FORWARD = "dev.locus.readaloud.FORWARD"
        private const val STOP = "dev.locus.readaloud.STOP"
        private const val SILENCE_RATE = 8_000

        /** A tenth of a second. */
        private const val SILENCE_PARTS = 10
    }
}

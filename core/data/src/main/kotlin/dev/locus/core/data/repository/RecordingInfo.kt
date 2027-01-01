package dev.locus.core.data.repository

import android.media.MediaMetadataRetriever
import dev.locus.core.model.AudioInfo
import dev.locus.core.model.AudioType
import java.io.File

/**
 * What an attached [file] is when it is a recording some provider takes, with its length as the phone reads it; null for
 * any other file. A length the phone can't read stays unknown: the recording is attached all the same.
 */
internal fun recordingInfo(file: File, mime: String): AudioInfo? = AudioType.of(mime, file.name)?.let { AudioInfo(it, recordingLength(file)) }

private fun recordingLength(file: File): Long? {
    val retriever = MediaMetadataRetriever()
    // The phone's own media service reads the file, and says no to a damaged one with one of several exceptions.
    return runCatching {
        retriever.setDataSource(file.path)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
    }.also { runCatching { retriever.release() } }.getOrNull()
}

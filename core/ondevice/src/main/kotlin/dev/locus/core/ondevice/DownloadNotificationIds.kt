package dev.locus.core.ondevice

/**
 * The notification id of a download's progress: one per model, so two downloads running at once each keep their own
 * notification and neither replaces (or, when it ends, removes) the other's. From the whole id's hash: the low bits
 * alone (as before) collide between models far more often.
 */
object DownloadNotificationIds {
    fun liteRt(modelId: String): Int = "download:litert:$modelId".hashCode()

    fun gguf(downloadId: String): Int = "download:gguf:$downloadId".hashCode()
}

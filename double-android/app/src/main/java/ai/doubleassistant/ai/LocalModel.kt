package ai.doubleassistant.ai

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import java.io.File

/**
 * The first supported model is a public, ungated LiteRT-LM artifact.
 * Model weights are downloaded to app-private external storage, never bundled into the APK.
 */
object LocalModel {
    const val ID = "gemma-4-e2b-it"
    const val DISPLAY_NAME = "Gemma 4 E2B"
    const val FILE_NAME = "gemma-4-E2B-it.litertlm"
    const val APPROX_SIZE = "ประมาณ 2.6 GB"
    const val SOURCE = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm?download=true"

    fun file(context: Context): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, FILE_NAME)

    fun enqueue(context: Context): Long {
        val request = DownloadManager.Request(Uri.parse(SOURCE))
            .setTitle("Double • $DISPLAY_NAME")
            .setDescription("ดาวน์โหลดโมเดล AI ลงในเครื่องผ่าน Wi-Fi")
            .setMimeType("application/octet-stream")
            .setAllowedOverMetered(false)
            .setAllowedOverRoaming(false)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, FILE_NAME)
        return (context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
    }

    fun isInstalled(context: Context): Boolean = file(context).let { it.isFile && it.length() > 1_000_000_000L }
}

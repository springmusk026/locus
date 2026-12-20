package dev.locus

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

/**
 * The file lists of shares waiting for setup ([PendingIntents]) that are too long for the saved state, one file per
 * share in [dir] (app storage that isn't backed up). The saved state keeps a bounded copy and the list's name, so every
 * file of a long share survives Android stopping Locus while setup runs. Each list is deleted once its share is handled.
 */
internal class WaitingShareFiles(private val dir: File) {
    /** Writes [streams] (the share's files) and [clip] (its clip's URIs); the name they're under, or null when it can't. */
    fun write(streams: List<Uri>, clip: List<Uri>): String? = runCatching {
        dir.mkdirs()
        val name = UUID.randomUUID().toString()
        DataOutputStream(File(dir, name).outputStream().buffered()).use { out ->
            listOf(streams, clip).forEach { uris ->
                out.writeInt(uris.size)
                uris.forEach { out.writeUTF(it.toString()) }
            }
        }
        name
    }.getOrNull()

    /** The streams and clip URIs written under [name]; null when there's no such list (or it can't be read). */
    fun read(name: String): Pair<List<Uri>, List<Uri>>? = file(name)?.takeIf { it.isFile }?.let { f ->
        runCatching {
            DataInputStream(f.inputStream().buffered()).use { input ->
                val lists = List(2) { List(input.readInt().coerceIn(0, MAX_URIS)) { Uri.parse(input.readUTF()) } }
                lists[0] to lists[1]
            }
        }.getOrNull()
    }

    fun delete(name: String) {
        file(name)?.delete()
    }

    /** Deletes every list but [names]: those of shares already handled, or of a task that's gone. */
    fun keepOnly(names: Set<String>) {
        dir.listFiles()?.filter { it.name !in names }?.forEach { it.delete() }
    }

    /** Only names [write] gives: nothing outside [dir]. */
    private fun file(name: String): File? = File(dir, name).takeIf { NAME.matches(name) }

    companion object {
        /** The extra a saved copy names its full list in. */
        const val EXTRA_LIST = "dev.locus.extra.WAITING_SHARE_FILES"

        /** No real share has more; a damaged list can't make Locus build a huge one. */
        private const val MAX_URIS = 100_000

        /** The names [write] gives, and the keys [PendingIntents] gives its intents: a random UUID. */
        internal val NAME = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        /** A share's files, as [ShareViewModel] reads them. */
        fun streams(intent: Intent): List<Uri> = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else {
            listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        }

        /** The URIs of a share's clip items. */
        fun clipUris(intent: Intent): List<Uri> = intent.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }.orEmpty()

        /** Puts [streams] and [clip] back on [copy], a saved copy of a share. */
        fun restore(copy: Intent, streams: List<Uri>, clip: List<Uri>): Intent = copy.apply {
            if (action == Intent.ACTION_SEND_MULTIPLE) {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(streams))
            } else {
                streams.firstOrNull()?.let { putExtra(Intent.EXTRA_STREAM, it) }
            }
            if (clip.isNotEmpty()) clipData = ClipData.newRawUri("", clip.first()).apply { clip.drop(1).forEach { addItem(ClipData.Item(it)) } }
            removeExtra(EXTRA_LIST)
        }
    }
}

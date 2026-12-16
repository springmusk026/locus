package dev.locus.core.ondevice

import dev.locus.core.ondevice.gguf.DownloadException
import dev.locus.core.ondevice.gguf.GgufTransfer
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** How a model download job ends, for WorkManager: done, try again later by itself, or failed for good. */
enum class DownloadOutcome { Done, RetryLater, Failed }

/**
 * When a failed model download tries again by itself (WorkManager's `Result.retry()`, with its
 * exponential backoff from 30 s): a lost connection, a timeout or a server error, up to
 * [MAX_ATTEMPTS] such failures in a row. What retrying can't fix (a missing file, a checksum
 * mismatch, a full phone) fails at once with its reason, and so does the last allowed failure.
 * Failures are counted by [TransientFailures], not WorkManager's `runAttemptCount`, which also counts
 * the times Android stopped the job (Wi-Fi lost, say).
 */
object DownloadRetry {
    const val MAX_ATTEMPTS = 5

    /** [failures]: transient failures in a row so far, this one included. */
    fun retryLater(e: DownloadException, failures: Int): Boolean = e.autoRetry && failures < MAX_ATTEMPTS
}

/** Transient download failures in a row per download id, kept in [dir] across restarts (`<id>.failures`). */
class TransientFailures(private val dir: File) {
    private fun file(id: String) = File(dir, "$id.failures")

    fun count(id: String): Int = runCatching { file(id).readText().trim().toInt() }.getOrDefault(0)

    /** Records one more failure and returns how many there have been since the last [reset]. */
    @Synchronized
    fun record(id: String): Int = (count(id) + 1).also { n -> runCatching { file(id).writeText("$n") } }

    /** After a success, a final failure, or the user starting the download again. */
    fun reset(id: String) {
        file(id).delete()
    }
}

/**
 * The files of one LiteRT-LM model download in [dir]: the `.part` being downloaded, the model file,
 * and the `.verified` marker that holds the model's SHA-256 once the whole file matched the
 * catalogue (docs/design/llamacpp.md, "LiteRT-LM downloads"). The transfer is [GgufTransfer]'s:
 * resumed with Range, never spliced at the wrong offset, checked for space, size and SHA-256.
 */
class LiteRtDownload(private val transfer: GgufTransfer, private val dir: File) {

    fun file(model: OnDeviceModel) = File(dir, "${model.id}.litertlm")

    fun part(model: OnDeviceModel) = File(dir, "${model.id}.part")

    fun marker(model: OnDeviceModel) = File(dir, "${model.id}.verified")

    /**
     * Whether [model] is installed: its file has the catalogue's size and the marker holds the
     * catalogue's SHA-256. A marker from another version of the model, an empty or unreadable one, or
     * a file of the wrong size means it isn't (and the download offers itself again). The file isn't
     * hashed here: the download did that before it wrote the marker.
     */
    fun installed(model: OnDeviceModel): Boolean {
        val file = file(model)
        val marker = marker(model)
        return file.isFile && file.length() == model.sizeBytes &&
            runCatching { marker.isFile && marker.readText().trim().equals(model.sha256, ignoreCase = true) }.getOrDefault(false)
    }

    /**
     * Downloads [model] (or resumes its `.part`), checks it against the catalogue, and moves it into
     * place. Throws [DownloadException] when it can't; a failed move keeps the checked `.part`, so
     * trying again only checks and moves it.
     */
    suspend fun run(model: OnDeviceModel, onVerifying: suspend () -> Unit, onProgress: suspend (Long, Long?) -> Unit) {
        val sha = try {
            transfer.download(GgufTransfer.Target(model.url, model.sizeBytes, model.sha256), part(model), freeBytes = { dir.usableSpace }, onVerifying, onProgress)
        } catch (e: IOException) {
            // Reading the file back to hash it, outside the transfer's own error handling.
            throw DownloadException("Couldn't read the download back to check it: ${e.message}", cause = e)
        }
        promote(model, sha)
    }

    /** Moves the verified `.part` over the model file, then writes the marker; the marker only ever names a file that is in place. */
    internal fun promote(model: OnDeviceModel, sha256: String) {
        val marker = marker(model)
        try {
            Files.deleteIfExists(marker.toPath())
            move(part(model), file(model))
            val tmp = File(dir, "${model.id}.verified.tmp")
            tmp.writeText(sha256)
            move(tmp, marker)
        } catch (e: IOException) {
            throw DownloadException("The download was checked but couldn't be moved into place: ${e.message}", autoRetry = false, cause = e)
        }
    }

    private fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

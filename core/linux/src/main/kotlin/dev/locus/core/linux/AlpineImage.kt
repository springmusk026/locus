package dev.locus.core.linux

import android.os.Build
import dev.locus.core.model.FileTrees
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** The Alpine minirootfs Locus installs, per CPU, pinned to its published SHA-256. */
internal enum class AlpineImage(val url: String, val sha256: String) {
    AARCH64(
        "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/alpine-minirootfs-3.24.3-aarch64.tar.gz",
        "4d3f80afaebd447c5591a63a73bde380a149fe8b2d85488cafabb2ff97551f50",
    ),
    X86_64(
        "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/x86_64/alpine-minirootfs-3.24.3-x86_64.tar.gz",
        "f8e1cafba9b1b283b5d30d06f9885c8d2bc161ffe9083ade8e2e157813a53407",
    ),
    ;

    companion object {
        /** The image for this phone's CPU; throws (with what the phone has) when there is none. */
        fun forThisPhone(): AlpineImage = when (Build.SUPPORTED_ABIS.firstOrNull()) {
            "arm64-v8a" -> AARCH64
            "x86_64" -> X86_64
            else -> Build.SUPPORTED_ABIS.joinToString().let { abis ->
                throw EngineStateException(EngineText.Res(R.string.linux_error_unsupported_cpu, abis), "Unsupported CPU: $abis")
            }
        }
    }
}

/**
 * Gets [AlpineImage] (release [release]) onto the phone for [LinuxEnvironment]: the checked download into `files/linux`
 * ([base]) and the safe unpack, each reporting its progress in [status].
 */
internal class AlpineFetch(private val base: File, private val release: String, private val status: MutableStateFlow<LinuxStatus>) {
    /**
     * Downloads this phone's image to [archive], checking it against its SHA-256. A cancel stops it
     * between chunks; the caller deletes what was downloaded.
     */
    suspend fun fetch(archive: File) {
        val image = AlpineImage.forThisPhone()
        val step = "Downloading Alpine Linux $release"
        val stepText = EngineText.Res(R.string.linux_status_downloading, release)
        status.value = LinuxStatus.Installing(step, 0f, stepText)
        base.mkdirs()
        download(image.url, archive, image.sha256) { fraction -> status.value = LinuxStatus.Installing(step, fraction, stepText) }
    }

    /**
     * Unpacks [archive] into an empty [into], with progress by how much of the archive has been read.
     * A cancel stops it within one 64 KiB step ([Tar.extract]); the caller deletes what was unpacked.
     */
    suspend fun unpack(archive: File, into: File) {
        val step = "Unpacking"
        val stepText = EngineText.Res(R.string.linux_status_unpacking)
        status.value = LinuxStatus.Installing(step, 0f, stepText)
        FileTrees.delete(into)
        into.mkdirs()
        val job = currentCoroutineContext().job
        val total = archive.length().coerceAtLeast(1)
        val progress = Percent { fraction -> status.value = LinuxStatus.Installing(step, fraction, stepText) }
        CountingInputStream(archive.inputStream()).use { counted ->
            GZIPInputStream(counted.buffered()).use { gz ->
                Tar.extract(gz, into) {
                    job.ensureActive()
                    progress.report(counted.count, total)
                }
            }
        }
    }

    /**
     * Streams [url] into [dest], hashing it on the way; a hash other than [sha256] deletes [dest] and
     * throws [ChecksumException]. Internal so a test can feed it a local file.
     */
    internal suspend fun download(url: String, dest: File, sha256: String, onProgress: (Float) -> Unit) {
        val progress = Percent(onProgress)
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = URL(url).openConnection().apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
        }
        val total = connection.contentLengthLong
        connection.getInputStream().use { input ->
            dest.outputStream().use { out ->
                val buf = ByteArray(CHUNK)
                var done = 0L
                var n = input.read(buf)
                while (n >= 0) {
                    currentCoroutineContext().ensureActive()
                    digest.update(buf, 0, n)
                    out.write(buf, 0, n)
                    done += n
                    progress.report(done, total)
                    n = input.read(buf)
                }
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != sha256) {
            dest.delete()
            throw ChecksumException(actual)
        }
    }

    /** Passes on how far a step is (0..1) at most once a percent; nothing when the total isn't known. */
    private class Percent(private val onProgress: (Float) -> Unit) {
        private var last = -1

        fun report(done: Long, total: Long) {
            val percent = if (total > 0) (done * PERCENT / total).toInt() else last
            if (percent == last) return
            last = percent
            onProgress((percent / PERCENT.toFloat()).coerceIn(0f, 1f))
        }
    }

    private companion object {
        const val TIMEOUT_MS = 30_000
        const val CHUNK = 64 * 1024
        const val PERCENT = 100
    }
}

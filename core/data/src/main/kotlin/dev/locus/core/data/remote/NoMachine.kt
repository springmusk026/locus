package dev.locus.core.data.remote

import java.io.InputStream
import java.io.OutputStream

/** The machine's side of a [RemoteSync] that only looks at the phone ([RemoteSync.scanLocal]): nothing reaches it. */
internal object NoMachine : RemoteFs {
    override suspend fun list(dir: String): List<RemoteEntry>? = none()
    override suspend fun stat(path: String): RemoteStat? = none()
    override suspend fun upload(path: String, source: () -> InputStream, executable: Boolean): RemoteStat = none()
    override suspend fun download(path: String, sink: OutputStream, maxBytes: Long): Long = none()
    override suspend fun readFrom(path: String, offset: Long, maxBytes: Int): ByteArray = none()
    override suspend fun mkdirs(path: String) = none()
    override suspend fun remove(path: String) = none()

    private fun none(): Nothing = error("no machine")
}

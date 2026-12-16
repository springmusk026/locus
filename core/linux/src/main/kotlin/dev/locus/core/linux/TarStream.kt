package dev.locus.core.linux

import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * The reads [Tar] makes, in 512-byte blocks: every one either makes progress or ends in a
 * [TarTruncatedException], and [checkCancelled] runs before every 64 KiB copied or skipped.
 */
internal class TarStream(private val input: InputStream, private val checkCancelled: () -> Unit) {
    private val buffer = ByteArray(CHUNK)

    /** Fills [block]: false at the archive's end, a [TarTruncatedException] when it stops partway through one. */
    fun readBlock(block: ByteArray): Boolean {
        var got = 0
        while (got < block.size) {
            val n = read(block, got, block.size - got)
            if (n < 0) break
            got += n
        }
        if (got in 1 until block.size) throw TarTruncatedException("The archive ends in the middle of an entry's header.")
        return got == block.size
    }

    fun readFully(into: ByteArray, length: Int, what: String) {
        var got = 0
        while (got < length) {
            val n = read(into, got, length - got)
            if (n < 0) throw TarTruncatedException("The archive ends in the middle of $what.")
            got += n
        }
    }

    /** Copies the next [size] bytes to [out]. */
    fun copy(out: OutputStream, size: Long) {
        var left = size
        while (left > 0) {
            checkCancelled()
            val n = read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n < 0) throw TarTruncatedException("The archive ends in the middle of a file ($left of $size bytes missing).")
            out.write(buffer, 0, n)
            left -= n
        }
    }

    /** Skips an entry's [size] bytes of data and its padding. */
    fun skip(size: Long) {
        if (size <= 0) return
        copy(Discard, size)
        skipPadding(size)
    }

    /** Skips the zeros that round an entry's [size] up to a whole block. */
    fun skipPadding(size: Long) {
        val pad = ((BLOCK - size % BLOCK) % BLOCK).toInt()
        if (pad > 0) readFully(buffer, pad, "an entry's padding")
    }

    /**
     * One read that always makes progress: a stream that answers 0 bytes is asked for a single byte,
     * which blocks until there is one or the stream ends, so a misbehaving stream can't spin forever.
     */
    private fun read(into: ByteArray, offset: Int, length: Int): Int {
        val n = input.read(into, offset, length)
        if (n != 0) return n
        val one = input.read()
        if (one >= 0) into[offset] = one.toByte()
        return if (one < 0) -1 else 1
    }

    /** OutputStream.nullOutputStream() needs API 33; minSdk is 26. */
    private object Discard : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    companion object {
        const val BLOCK = 512
        private const val CHUNK = 64 * 1024
    }
}

/** Counts the bytes read through it, for progress by how much of a file has been read. */
internal class CountingInputStream(input: InputStream) : FilterInputStream(input) {
    @Volatile
    var count = 0L
        private set

    override fun read(): Int = super.read().also { if (it >= 0) count++ }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }

    override fun skip(n: Long): Long = super.skip(n).also { if (it > 0) count += it }
}

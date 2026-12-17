package dev.locus.core.model

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Reading a stream with a cap, never holding more than the cap (`InputStream.readNBytes` is API 33; minSdk is 26). */
object BoundedRead {
    private const val BUFFER = 64 * 1024

    /** All of [input], or null when it holds more than [max] bytes. */
    fun atMost(input: InputStream, max: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        return if (copyAtMost(input, out, max)) out.toByteArray() else null
    }

    /** Copies [input] to [out]; false, having stopped, once more than [max] bytes came. */
    fun copyAtMost(input: InputStream, out: OutputStream, max: Long): Boolean {
        val buffer = ByteArray(BUFFER)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return true
            total += n
            if (total > max) return false
            out.write(buffer, 0, n)
        }
    }
}

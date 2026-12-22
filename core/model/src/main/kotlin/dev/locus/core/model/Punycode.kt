package dev.locus.core.model

/**
 * Punycode (RFC 3492, https://www.rfc-editor.org/rfc/rfc3492): a label's characters in ASCII, for [HostDisplay] when
 * java.net.IDN would change the label's letters on the way (IDNA2003 maps `ß` to `ss`). The label is encoded exactly
 * as written, so its `xn--` form still names the same host.
 */
internal object Punycode {
    private const val BASE = 36
    private const val T_MIN = 1
    private const val T_MAX = 26
    private const val SKEW = 38
    private const val DAMP = 700
    private const val INITIAL_BIAS = 72
    private const val INITIAL_N = 0x80
    private const val LETTERS = 26

    /** [label]'s Punycode, without the `xn--` prefix. */
    fun encode(label: String): String {
        val cps = label.codePoints().toArray()
        val out = StringBuilder()
        cps.filter { it < INITIAL_N }.forEach { out.append(it.toChar()) }
        val basic = out.length
        if (basic > 0) out.append('-')
        var n = INITIAL_N
        var delta = 0L
        var bias = INITIAL_BIAS
        var handled = basic
        while (handled < cps.size) {
            val m = cps.filter { it >= n }.min()
            delta += (m - n).toLong() * (handled + 1)
            n = m
            for (c in cps) {
                if (c < n) delta++
                if (c == n) {
                    appendNumber(out, delta, bias)
                    bias = adapt(delta, handled + 1, handled == basic)
                    delta = 0
                    handled++
                }
            }
            delta++
            n++
        }
        return out.toString()
    }

    /** [value] as a variable-length number under [bias] (RFC 3492, 6.3). */
    private fun appendNumber(out: StringBuilder, value: Long, bias: Int) {
        var q = value
        var k = BASE
        while (true) {
            val t = (k - bias).coerceIn(T_MIN, T_MAX)
            if (q < t) break
            out.append(digit(t + ((q - t) % (BASE - t)).toInt()))
            q = (q - t) / (BASE - t)
            k += BASE
        }
        out.append(digit(q.toInt()))
    }

    private fun adapt(value: Long, points: Int, first: Boolean): Int {
        var delta = if (first) value / DAMP else value / 2
        delta += delta / points
        var k = 0
        while (delta > ((BASE - T_MIN) * T_MAX) / 2) {
            delta /= BASE - T_MIN
            k += BASE
        }
        return (k + (BASE - T_MIN + 1) * delta / (delta + SKEW)).toInt()
    }

    private fun digit(d: Int): Char = if (d < LETTERS) 'a' + d else '0' + (d - LETTERS)
}

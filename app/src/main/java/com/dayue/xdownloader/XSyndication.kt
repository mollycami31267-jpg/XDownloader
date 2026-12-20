package com.dayue.xdownloader

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode
import java.net.URLEncoder
import kotlin.math.floor

/**
 * X (Twitter) syndication API request signing.
 *
 * Since ~2026-12-18, cdn.syndication.twimg.com/tweet-result requires:
 *  - an `Origin: https://platform.twitter.com` header,
 *  - a `token` query param derived from the tweet id, and
 *  - a set of extra "signature" query params derived from the id with a
 *    seeded PRNG (the same obfuscation the official embed widget uses).
 * Without them it returns 403 {"error":"Forbidden."}.
 *
 * This file is pure JVM (no Android APIs) so the algorithm can be unit
 * tested on the desktop. It replicates the JavaScript semantics exactly,
 * including JS Number#toString(36) shortest round-trip formatting and
 * the embed widget's loop, whose condition re-evaluates (and therefore
 * consumes randomness) on every iteration.
 */
object XSyndication {

    private const val DIGITS = "0123456789abcdefghijklmnopqrstuvwxyz"

    /**
     * JS Number.prototype.toString(36): the shortest base-36 string that
     * round-trips to the exact same double. Integer part in base 36, then
     * the shortest fraction (1..24 digits, half-even rounding) whose value
     * converts back to [x].
     */
    fun jsBase36(x: Double): String {
        if (x.isNaN()) return "NaN"
        if (x.isInfinite()) return if (x > 0) "Infinity" else "-Infinity"
        if (x == 0.0) return "0"
        if (x < 0) return "-" + jsBase36(-x)

        val exact = BigDecimal(x) // exact binary value of the double
        val intPart = exact.setScale(0, RoundingMode.FLOOR)
        val fracPart = exact.subtract(intPart)
        val intStr = intPart.toBigInteger().toString(36)

        if (fracPart.signum() == 0) return intStr

        var pow36 = BigInteger.ONE
        for (p in 1..24) {
            pow36 = pow36.multiply(BigInteger.valueOf(36))
            val scaled = fracPart.multiply(BigDecimal(pow36))
            val fl = scaled.setScale(0, RoundingMode.HALF_EVEN).toBigInteger()
            if (fl == pow36) {
                // Fraction rounded up into the integer part.
                val carried = intPart.add(BigDecimal.ONE)
                if (carried.toDouble() == x) return carried.toBigInteger().toString(36)
                continue
            }
            val candidate = intPart.add(
                BigDecimal(fl).divide(BigDecimal(pow36), MathContext(60))
            )
            if (candidate.toDouble() == x) {
                var fracDigits = fl.toString(36).padStart(p, '0')
                fracDigits = fracDigits.trimEnd('0')
                return if (fracDigits.isEmpty()) intStr else "$intStr.$fracDigits"
            }
        }
        // Should not happen for doubles (24 base-36 digits >> 53 bits),
        // but fall back to a long expansion rather than crashing.
        val sb = StringBuilder(intStr).append('.')
        var rem = fracPart
        repeat(24) {
            rem = rem.multiply(BigDecimal(36))
            val d = rem.setScale(0, RoundingMode.FLOOR).toInt()
            sb.append(DIGITS[d])
            rem = rem.subtract(BigDecimal(d))
        }
        return sb.toString().trimEnd('0').trimEnd('.')
    }

    /**
     * JS String(x) for the integer-valued doubles used here (0 <= x < 1e21,
     * where JS never uses exponential notation): the shortest decimal digit
     * string that round-trips to [x], printed plain. Implemented manually
     * because java.lang.Double.toString on some runtimes emits a
     * non-shortest 17-digit form (e.g. 8.5193437264085606E18 instead of
     * JS's 8519343726408561000), which would change the signature digits.
     */
    fun jsPlainDecimal(x: Double): String {
        if (x == 0.0) return "0"
        val exact = BigDecimal(x)
        for (p in 1..17) {
            val rounded = exact.round(MathContext(p, RoundingMode.HALF_EVEN))
            if (rounded.toDouble() == x) return rounded.toPlainString()
        }
        return exact.toPlainString()
    }

    /** token = ((id / 1e15) * PI).toString(36) with "0" runs and "." removed. */
    fun token(id: String): String =
        jsBase36((id.toDouble() / 1e15) * Math.PI).replace(Regex("0+|\\."), "")

    /**
     * The derived signature query params (name to value), in generation
     * order. Replicates the embed widget JS, including the for-loop
     * condition `i < range(4, 10)` being re-evaluated (consuming a random
     * byte) before every iteration and once more when it finally fails.
     */
    fun signatureParams(id: String): List<Pair<String, String>> {
        var seed = 9
        for (c in id) seed = (seed xor c.code) * 387420489 // Int overflow wraps = Math.imul
        seed = seed xor (seed ushr 9)

        fun rand(): Double {
            seed += 0x6d2b79f5
            var h = seed
            h = (h xor (h ushr 15)) * (h or 1)
            h = h xor (h + (h xor (h ushr 7)) * (h or 61))
            return (h xor (h ushr 14)).toUInt().toDouble() / 4294967296.0
        }
        fun byte(): Int = floor(rand() * 256).toInt()
        fun range(lo: Double, hi: Double): Double {
            val v = (byte() * (hi - lo)) / 255.0 + lo
            return floor(v * 100 + 0.5) / 100.0 // JS Math.round(v*100)/100
        }

        val params = mutableListOf<Pair<String, String>>()
        var i = 0
        while (i < range(4.0, 10.0)) {
            val base = jsBase36(rand())
            // JS String.substring(2, 8)
            val name = if (base.length <= 2) "" else base.substring(2, minOf(8, base.length))
            val product = id.toDouble() * byte()
            // Product is always < 1e21, so JS prints it as a plain integer.
            val plain = jsPlainDecimal(product)
            val digits = plain.takeLast(range(7.0, 15.0).toInt()).split('e')[0]
            val reversed = digits.reversed().replace("0", "")
            // JS Number("") == 0; the '|| -1' fallback only fires on empty slice.
            val num = when {
                digits.isEmpty() -> -1.0
                reversed.isEmpty() -> 0.0
                else -> reversed.toDouble()
            }
            val value = jsBase36(num * Math.PI).replace(".", "8")
            params += name to value
            i++
        }
        return params
    }

    /** Full signed tweet-result URL for [id]. */
    fun buildUrl(id: String): String {
        val sb = StringBuilder("https://cdn.syndication.twimg.com/tweet-result")
        sb.append("?id=").append(enc(id))
        sb.append("&lang=en")
        sb.append("&token=").append(enc(token(id)))
        for ((name, value) in signatureParams(id)) {
            sb.append('&').append(enc(name)).append('=').append(enc(value))
        }
        return sb.toString()
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}

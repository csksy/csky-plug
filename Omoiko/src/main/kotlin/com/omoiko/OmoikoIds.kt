package com.omoiko

object OmoikoIds {

    private const val M15 = 32767
    private const val OFF = 60466176

    private val KT = intArrayOf(14943, 7213, 27537, 11847)
    private val KE = intArrayOf(23827, 3946, 19497, 29112)

    private fun f(x: Int, k: Int): Int {
        var h = ((x xor k) + 40503) * 73244475
        h = h xor (h ushr 13)
        h *= 739982445
        h = h xor (h ushr 15)
        return h and M15
    }

    private fun enc(v: Int, key: IntArray): Int {
        var l = (v ushr 15) and M15
        var r = v and M15
        for (k in key) {
            val t = r
            r = l xor f(r, k)
            l = t
        }
        return (l shl 15 or r)
    }

    private fun dec(v: Int, key: IntArray): Int {
        var l = (v ushr 15) and M15
        var r = v and M15
        for (i in key.indices.reversed()) {
            val t = l
            l = r xor f(l, key[i])
            r = t
        }
        return (l shl 15 or r)
    }

    private fun toCode(v: Int): String = (v + OFF).toString(36)

    private fun fromCode(code: String): Int {
        if (!code.matches(Regex("[0-9a-z]{6}"))) return -1
        val n = code.toIntOrNull(36)?.minus(OFF) ?: return -1
        return if (n in 0 until 1073741824) n else -1
    }

    private fun tag(id: Int): Int = f((id and M15) xor (id ushr 15), 11134)

    fun titleId(code: String): Int {
        val v = fromCode(code)
        return if (v > 0) dec(v, KT) else 0
    }

    fun epCode(id: Int, ep: Int): String {
        val e = ep.coerceIn(1, M15)
        return toCode(enc(tag(id) shl 15 or e, KE))
    }
}

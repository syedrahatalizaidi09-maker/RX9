package com.rx9.proxy.vpn.sstp

/** Minimal MD4 (RFC 1320) – needed for MS-CHAPv2, not available in Android's crypto providers. */
object Md4 {
    fun digest(input: ByteArray): ByteArray {
        val bitLen = input.size.toLong() * 8
        val padLen = ((56 - (input.size + 1) % 64) + 64) % 64
        val msg = ByteArray(input.size + 1 + padLen + 8)
        input.copyInto(msg)
        msg[input.size] = 0x80.toByte()
        for (i in 0 until 8) msg[msg.size - 8 + i] = (bitLen ushr (8 * i)).toByte()

        var a = 0x67452301
        var b = 0xefcdab89.toInt()
        var c = 0x98badcfe.toInt()
        var d = 0x10325476
        val x = IntArray(16)

        for (blk in 0 until msg.size / 64) {
            for (i in 0 until 16) {
                val o = blk * 64 + i * 4
                x[i] = (msg[o].toInt() and 0xff) or
                    ((msg[o + 1].toInt() and 0xff) shl 8) or
                    ((msg[o + 2].toInt() and 0xff) shl 16) or
                    ((msg[o + 3].toInt() and 0xff) shl 24)
            }
            val aa = a; val bb = b; val cc = c; val dd = d

            fun f(x1: Int, y: Int, z: Int) = (x1 and y) or (x1.inv() and z)
            fun g(x1: Int, y: Int, z: Int) = (x1 and y) or (x1 and z) or (y and z)
            fun h(x1: Int, y: Int, z: Int) = x1 xor y xor z

            val r1 = intArrayOf(3, 7, 11, 19)
            for (i in 0 until 16) {
                val t = when (i % 4) { 0 -> a; 1 -> d; 2 -> c; else -> b }
                val v = Integer.rotateLeft(
                    t + when (i % 4) {
                        0 -> f(b, c, d); 1 -> f(a, b, c); 2 -> f(d, a, b); else -> f(c, d, a)
                    } + x[i], r1[i % 4]
                )
                when (i % 4) { 0 -> a = v; 1 -> d = v; 2 -> c = v; else -> b = v }
            }
            val r2 = intArrayOf(3, 5, 9, 13)
            val k2 = intArrayOf(0, 4, 8, 12, 1, 5, 9, 13, 2, 6, 10, 14, 3, 7, 11, 15)
            for (i in 0 until 16) {
                val t = when (i % 4) { 0 -> a; 1 -> d; 2 -> c; else -> b }
                val v = Integer.rotateLeft(
                    t + when (i % 4) {
                        0 -> g(b, c, d); 1 -> g(a, b, c); 2 -> g(d, a, b); else -> g(c, d, a)
                    } + x[k2[i]] + 0x5A827999, r2[i % 4]
                )
                when (i % 4) { 0 -> a = v; 1 -> d = v; 2 -> c = v; else -> b = v }
            }
            val r3 = intArrayOf(3, 9, 11, 15)
            val k3 = intArrayOf(0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15)
            for (i in 0 until 16) {
                val t = when (i % 4) { 0 -> a; 1 -> d; 2 -> c; else -> b }
                val v = Integer.rotateLeft(
                    t + when (i % 4) {
                        0 -> h(b, c, d); 1 -> h(a, b, c); 2 -> h(d, a, b); else -> h(c, d, a)
                    } + x[k3[i]] + 0x6ED9EBA1, r3[i % 4]
                )
                when (i % 4) { 0 -> a = v; 1 -> d = v; 2 -> c = v; else -> b = v }
            }
            a += aa; b += bb; c += cc; d += dd
        }
        val out = ByteArray(16)
        for ((n, v) in intArrayOf(a, b, c, d).withIndex()) {
            for (i in 0 until 4) out[n * 4 + i] = (v ushr (8 * i)).toByte()
        }
        return out
    }
}

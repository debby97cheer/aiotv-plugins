// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun Byte.u() = toInt() and 255
internal fun hex(value: String): ByteArray {
    require(value.length % 2 == 0)
    return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
internal fun ByteArray.hex() = joinToString("") { "%02x".format(it.u()) }

private const val B64_STD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
private const val B64_URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
private val B64_DEC = IntArray(128) { -1 }.apply {
    for (i in B64_STD.indices) this[B64_STD[i].code] = i
    this['-'.code] = 62
    this['_'.code] = 63
}

/** 纯 Kotlin RFC 4648 Base64 解码（兼容标准/URL-safe/缺省 padding，全版本 Android API 21+ 零依赖）。 */
internal fun decode64(s: String): ByteArray {
    val clean = buildString(s.length) {
        for (ch in s) {
            if (ch == '=' || ch.isWhitespace()) continue
            append(ch)
        }
    }
    if (clean.isEmpty()) return ByteArray(0)
    val outLen = (clean.length * 3) / 4
    val out = ByteArray(outLen)
    var outPos = 0
    var i = 0
    val n = clean.length
    while (i < n) {
        val c0 = b64Val(clean[i++])
        if (i >= n) throw IllegalArgumentException("Invalid base64 length")
        val c1 = b64Val(clean[i++])
        out[outPos++] = ((c0 shl 2) or (c1 ushr 4)).toByte()
        if (i < n) {
            val c2 = b64Val(clean[i++])
            out[outPos++] = (((c1 and 0x0F) shl 4) or (c2 ushr 2)).toByte()
            if (i < n) {
                val c3 = b64Val(clean[i++])
                out[outPos++] = (((c2 and 0x03) shl 6) or c3).toByte()
            }
        }
    }
    return if (outPos == out.size) out else out.copyOf(outPos)
}

private fun b64Val(ch: Char): Int {
    val code = ch.code
    val v = if (code in 0..127) B64_DEC[code] else -1
    if (v < 0) throw IllegalArgumentException("Illegal base64 char: $ch")
    return v
}

private fun encodeBase64(data: ByteArray, table: String, pad: Boolean): String {
    if (data.isEmpty()) return ""
    val sb = StringBuilder(((data.size + 2) / 3) * 4)
    var i = 0
    val n = data.size
    while (i < n) {
        val b0 = data[i++].toInt() and 0xFF
        val hasB1 = i < n
        val b1 = if (hasB1) data[i++].toInt() and 0xFF else 0
        val hasB2 = i < n
        val b2 = if (hasB2) data[i++].toInt() and 0xFF else 0
        sb.append(table[b0 ushr 2])
        sb.append(table[((b0 and 0x03) shl 4) or (b1 ushr 4)])
        if (hasB1) sb.append(table[((b1 and 0x0F) shl 2) or (b2 ushr 6)]) else if (pad) sb.append('=')
        if (hasB2) sb.append(table[b2 and 0x3F]) else if (pad) sb.append('=')
    }
    return sb.toString()
}

internal fun ByteArray.base64(): String = encodeBase64(this, B64_STD, pad = true)
internal fun ByteArray.base64UrlNoPad(): String = encodeBase64(this, B64_URL, pad = false)

internal fun le32(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
internal fun be32(n: Int) = ByteBuffer.allocate(4).putInt(n).array()
internal fun le64(n: Long) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()
internal fun ByteArray.i32(at: Int, little: Boolean = false) = ByteBuffer.wrap(this, at, 4).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).int
internal fun ByteArray.u32(at: Int) = i32(at).toLong() and 0xffffffffL
internal fun ByteArray.i64(at: Int, little: Boolean = false) = ByteBuffer.wrap(this, at, 8).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).long
internal fun digest(algorithm: String, value: ByteArray): ByteArray = MessageDigest.getInstance(algorithm).digest(value)

/** 纯 Kotlin 国密 SM3（GB/T 32905-2016），替代 8 MB 的 bcprov-jdk18on 依赖，兼容所有 Android 电视。 */
internal fun sm3(value: ByteArray): ByteArray {
    val bitLen = value.size.toLong() * 8L
    val padLen = ((56 - (value.size + 1) % 64) + 64) % 64
    val msg = ByteArray(value.size + 1 + padLen + 8)
    System.arraycopy(value, 0, msg, 0, value.size)
    msg[value.size] = 0x80.toByte()
    var l = bitLen
    for (i in 7 downTo 0) {
        msg[msg.size - 8 + i] = (l and 0xFFL).toByte()
        l = l ushr 8
    }

    var v0 = 0x7380166f
    var v1 = 0x4914b2b9
    var v2 = 0x172442d7
    var v3 = 0xda8a0600.toInt()
    var v4 = 0xa96f30bc.toInt()
    var v5 = 0x163138aa
    var v6 = 0xe38dee4d.toInt()
    var v7 = 0xb0fb0e4e.toInt()

    val w = IntArray(68)
    val w1 = IntArray(64)

    var off = 0
    while (off < msg.size) {
        for (i in 0 until 16) {
            val p = off + i * 4
            w[i] = ((msg[p].toInt() and 0xFF) shl 24) or
                ((msg[p + 1].toInt() and 0xFF) shl 16) or
                ((msg[p + 2].toInt() and 0xFF) shl 8) or
                (msg[p + 3].toInt() and 0xFF)
        }
        for (j in 16 until 68) {
            val x = w[j - 16] xor w[j - 9] xor Integer.rotateLeft(w[j - 3], 15)
            val p1 = x xor Integer.rotateLeft(x, 15) xor Integer.rotateLeft(x, 23)
            w[j] = p1 xor Integer.rotateLeft(w[j - 13], 7) xor w[j - 6]
        }
        for (j in 0 until 64) {
            w1[j] = w[j] xor w[j + 4]
        }

        var a = v0
        var b = v1
        var c = v2
        var d = v3
        var e = v4
        var f = v5
        var g = v6
        var h = v7

        for (j in 0 until 64) {
            val tj = if (j < 16) 0x79cc4519 else 0x7a879d8a
            val ss1 = Integer.rotateLeft(Integer.rotateLeft(a, 12) + e + Integer.rotateLeft(tj, j), 7)
            val ss2 = ss1 xor Integer.rotateLeft(a, 12)
            val ff = if (j < 16) (a xor b xor c) else ((a and b) or (a and c) or (b and c))
            val gg = if (j < 16) (e xor f xor g) else ((e and f) or (e.inv() and g))
            val tt1 = ff + d + ss2 + w1[j]
            val tt2 = gg + h + ss1 + w[j]
            d = c
            c = Integer.rotateLeft(b, 9)
            b = a
            a = tt1
            h = g
            g = Integer.rotateLeft(f, 19)
            f = e
            e = tt2 xor Integer.rotateLeft(tt2, 9) xor Integer.rotateLeft(tt2, 17)
        }

        v0 = v0 xor a
        v1 = v1 xor b
        v2 = v2 xor c
        v3 = v3 xor d
        v4 = v4 xor e
        v5 = v5 xor f
        v6 = v6 xor g
        v7 = v7 xor h
        off += 64
    }

    val out = ByteArray(32)
    val state = intArrayOf(v0, v1, v2, v3, v4, v5, v6, v7)
    for (i in 0 until 8) {
        val x = state[i]
        out[i * 4] = (x ushr 24).toByte()
        out[i * 4 + 1] = (x ushr 16).toByte()
        out[i * 4 + 2] = (x ushr 8).toByte()
        out[i * 4 + 3] = x.toByte()
    }
    return out
}

internal fun aes(mode: String, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = Cipher.getInstance("AES/$mode/NoPadding").run {
    init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)); doFinal(data)
}
internal fun xor(a: ByteArray, b: ByteArray) = ByteArray(a.size) { (a[it].u() xor b[it % b.size].u()).toByte() }
internal fun rol(v: Int, n: Int) = Integer.rotateLeft(v, n)
internal fun ror(v: Int, n: Int) = Integer.rotateRight(v, n)

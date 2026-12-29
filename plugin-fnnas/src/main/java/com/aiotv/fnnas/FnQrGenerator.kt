package com.aiotv.fnnas

import android.graphics.Bitmap
import android.graphics.Color

/**
 * 纯 Kotlin 标准 QR Code 生成器（Byte 模式 ECC L，支持 Version 1~4）。
 */
object FnQrGenerator {

    private data class VerSpec(val version: Int, val size: Int, val dataCw: Int, val ecCw: Int, val align: Int)

    private val specs = listOf(
        VerSpec(1, 21, 19, 7, -1),
        VerSpec(2, 25, 34, 10, 18),
        VerSpec(3, 29, 55, 15, 22),
        VerSpec(4, 33, 80, 20, 26),
    )
    private val gfExp = IntArray(512)
    private val gfLog = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            gfExp[i] = x; gfLog[x] = i
            x = x shl 1; if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) gfExp[i] = gfExp[i - 255]
    }

    private fun gfMul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else gfExp[gfLog[a] + gfLog[b]]

    private fun rsRem(data: IntArray, ecLen: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until ecLen) {
            val next = IntArray(poly.size + 1)
            val f = gfExp[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], f)
            }
            poly = next
        }
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = b xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1)
            rem[ecLen - 1] = 0
            for (j in 0 until ecLen) rem[j] = rem[j] xor gfMul(poly[j + 1], factor)
        }
        return rem
    }

    fun generate(text: String, pixelSize: Int = 320): Bitmap {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val spec = specs.firstOrNull { bytes.size + 2 <= it.dataCw } ?: specs.last()
        val payload = if (bytes.size > spec.dataCw - 2) bytes.copyOf(spec.dataCw - 2) else bytes
        val bits = ArrayList<Int>(spec.dataCw * 8)
        fun putBits(v: Int, c: Int) { for (i in c - 1 downTo 0) bits.add((v ushr i) and 1) }
        putBits(0b0100, 4); putBits(payload.size, 8)
        for (b in payload) putBits(b.toInt() and 0xFF, 8)
        val total = spec.dataCw * 8
        repeat(minOf(4, total - bits.size)) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)
        var pad = 0xEC
        while (bits.size < total) { putBits(pad, 8); pad = if (pad == 0xEC) 0x11 else 0xEC }
        val dataCw = IntArray(spec.dataCw) { i ->
            var v = 0; for (b in 0 until 8) v = (v shl 1) or bits[i * 8 + b]; v
        }
        val ecCw = rsRem(dataCw, spec.ecCw)
        val allCw = IntArray(dataCw.size + ecCw.size).also {
            System.arraycopy(dataCw, 0, it, 0, dataCw.size)
            System.arraycopy(ecCw, 0, it, dataCw.size, ecCw.size)
        }
        val n = spec.size
        val m = Array(n) { BooleanArray(n) }
        val fn = Array(n) { BooleanArray(n) }
        fun setFn(x: Int, y: Int, d: Boolean) { if (x in 0 until n && y in 0 until n) { m[y][x] = d; fn[y][x] = true } }
        fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) setFn(cx + dx, cy + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) !in intArrayOf(2, 4))
        }
        finder(3, 3); finder(n - 4, 3); finder(3, n - 4)
        if (spec.align > 0) for (dy in -2..2) for (dx in -2..2) setFn(spec.align + dx, spec.align + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
        for (i in 8 until n - 8) { setFn(i, 6, i % 2 == 0); setFn(6, i, i % 2 == 0) }
        setFn(8, n - 8, true)
        for (i in 0..8) { fn[8][i] = true; fn[i][8] = true }
        for (i in n - 8 until n) { fn[8][i] = true; fn[i][8] = true }
        var bi = 0; val tb = allCw.size * 8; var up = true; var r = n - 1
        while (r >= 1) {
            if (r == 6) r--
            for (v in 0 until n) {
                val y = if (up) n - 1 - v else v
                for (j in 0..1) {
                    val x = r - j
                    if (!fn[y][x]) {
                        val d = if (bi < tb) ((allCw[bi ushr 3] ushr (7 - (bi and 7))) and 1) != 0 else false
                        m[y][x] = if ((x + y) % 2 == 0) !d else d; bi++
                    }
                }
            }
            up = !up; r -= 2
        }
        val fmt = 0x77C4
        for (i in 0..5) m[8][i] = ((fmt ushr (14 - i)) and 1) != 0
        m[8][7] = ((fmt ushr 8) and 1) != 0; m[8][8] = ((fmt ushr 7) and 1) != 0; m[7][8] = ((fmt ushr 6) and 1) != 0
        for (i in 9..14) m[14 - i][8] = ((fmt ushr (14 - i)) and 1) != 0
        for (i in 0..7) m[8][n - 1 - i] = ((fmt ushr i) and 1) != 0
        for (i in 8..14) m[n - 15 + i][8] = ((fmt ushr i) and 1) != 0

        val q = 3; val tot = n + q * 2; val sc = (pixelSize / tot).coerceAtLeast(4); val out = tot * sc
        val bmp = Bitmap.createBitmap(out, out, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val row = IntArray(sc) { Color.BLACK }
        for (y in 0 until n) for (x in 0 until n) if (m[y][x]) {
            val px = (x + q) * sc; val py = (y + q) * sc
            for (sy in 0 until sc) bmp.setPixels(row, 0, sc, px, py + sy, sc, 1)
        }
        return bmp
    }
}

package com.aiotv.boxmanager

import android.graphics.Bitmap
import android.graphics.Color

/**
 * 纯 Kotlin 标准 QR Code（Byte 模式，ECC Level L，支持 Version 1~4，最高 78 字节）生成器。
 * 零第三方库依赖，专用于生成局域网快传地址二维码。
 */
object QrBitmapGenerator {

    private data class VerSpec(
        val version: Int,
        val size: Int,
        val dataCodewords: Int,
        val ecCodewords: Int,
        val alignCenter: Int,
    )

    // Level L (单块 RS，覆盖 17/32/53/78 字节，完全满足局域网 URL)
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
            gfExp[i] = x
            gfLog[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) gfExp[i] = gfExp[i - 255]
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return gfExp[gfLog[a] + gfLog[b]]
    }

    private fun rsGeneratorPoly(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val factor = gfExp[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], factor)
            }
            poly = next
        }
        return poly
    }

    private fun rsRemainder(data: IntArray, ecLen: Int): IntArray {
        val gen = rsGeneratorPoly(ecLen)
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = b xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1)
            rem[ecLen - 1] = 0
            for (j in 0 until ecLen) {
                rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
            }
        }
        return rem
    }

    fun generate(text: String, pixelSize: Int = 360): Bitmap {
        val bytes = text.toByteArray(Charsets.UTF_8)
        // Byte mode 需要 4 + 8 + 8*N + 4 bits
        val spec = specs.firstOrNull { (bytes.size + 2) <= it.dataCodewords } ?: specs.last()
        val payload = if (bytes.size > spec.dataCodewords - 2) bytes.copyOf(spec.dataCodewords - 2) else bytes

        val bits = ArrayList<Int>(spec.dataCodewords * 8)
        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
        }

        // Mode 0100 (Byte)
        appendBits(0b0100, 4)
        appendBits(payload.size, 8)
        for (b in payload) appendBits(b.toInt() and 0xFF, 8)

        val totalDataBits = spec.dataCodewords * 8
        val terminator = minOf(4, totalDataBits - bits.size)
        repeat(terminator) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)
        var padByte = 0xEC
        while (bits.size < totalDataBits) {
            appendBits(padByte, 8)
            padByte = if (padByte == 0xEC) 0x11 else 0xEC
        }

        val dataCw = IntArray(spec.dataCodewords) { i ->
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bits[i * 8 + b]
            v
        }
        val ecCw = rsRemainder(dataCw, spec.ecCodewords)
        val allCw = IntArray(dataCw.size + ecCw.size)
        System.arraycopy(dataCw, 0, allCw, 0, dataCw.size)
        System.arraycopy(ecCw, 0, allCw, dataCw.size, ecCw.size)

        val n = spec.size
        val modules = Array(n) { BooleanArray(n) }
        val isFunc = Array(n) { BooleanArray(n) }

        fun setFunc(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until n && y in 0 until n) {
                modules[y][x] = dark
                isFunc[y][x] = true
            }
        }

        fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    setFunc(cx + dx, cy + dy, dist != 2 && dist != 4)
                }
            }
        }

        drawFinder(3, 3)
        drawFinder(n - 4, 3)
        drawFinder(3, n - 4)

        if (spec.alignCenter > 0) {
            val c = spec.alignCenter
            for (dy in -2..2) {
                for (dx in -2..2) {
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    setFunc(c + dx, c + dy, dist != 1)
                }
            }
        }

        // Timing patterns
        for (i in 8 until n - 8) {
            setFunc(i, 6, i % 2 == 0)
            setFunc(6, i, i % 2 == 0)
        }
        // Dark module
        setFunc(8, n - 8, true)

        // Reserve format info areas
        for (i in 0..8) {
            if (!isFunc[8][i]) isFunc[8][i] = true
            if (!isFunc[i][8]) isFunc[i][8] = true
        }
        for (i in n - 8 until n) {
            if (!isFunc[8][i]) isFunc[8][i] = true
            if (!isFunc[i][8]) isFunc[i][8] = true
        }

        // Place data bits (zigzag) + Mask 0 ((x + y) % 2 == 0)
        var bitIdx = 0
        val totalBits = allCw.size * 8
        var up = true
        var right = n - 1
        while (right >= 1) {
            if (right == 6) right--
            for (vert in 0 until n) {
                val y = if (up) n - 1 - vert else vert
                for (j in 0..1) {
                    val x = right - j
                    if (!isFunc[y][x]) {
                        val dark = if (bitIdx < totalBits) {
                            ((allCw[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else false
                        val masked = if ((x + y) % 2 == 0) !dark else dark
                        modules[y][x] = masked
                        bitIdx++
                    }
                }
            }
            up = !up
            right -= 2
        }

        // Format info for ECC L (01) + Mask 0 (000) -> 5-bit = 01000, BCH(15,5) + XOR 101010000010010 = 0x77C4
        val fmtBits = 0x77C4
        for (i in 0..5) modules[8][i] = ((fmtBits ushr (14 - i)) and 1) != 0
        modules[8][7] = ((fmtBits ushr 8) and 1) != 0
        modules[8][8] = ((fmtBits ushr 7) and 1) != 0
        modules[7][8] = ((fmtBits ushr 6) and 1) != 0
        for (i in 9..14) modules[14 - i][8] = ((fmtBits ushr (14 - i)) and 1) != 0

        for (i in 0..7) modules[8][n - 1 - i] = ((fmtBits ushr i) and 1) != 0
        for (i in 8..14) modules[n - 15 + i][8] = ((fmtBits ushr i) and 1) != 0

        // Render Bitmap with quiet zone = 3 modules
        val quiet = 3
        val totalModules = n + quiet * 2
        val scale = (pixelSize / totalModules).coerceAtLeast(4)
        val outSize = totalModules * scale
        val bmp = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        val darkRow = IntArray(scale) { Color.BLACK }
        for (y in 0 until n) {
            for (x in 0 until n) {
                if (modules[y][x]) {
                    val px = (x + quiet) * scale
                    val py = (y + quiet) * scale
                    for (sy in 0 until scale) {
                        bmp.setPixels(darkRow, 0, scale, px, py + sy, scale, 1)
                    }
                }
            }
        }
        return bmp
    }
}

package com.supafile.app.util

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Dependency-free ISO/IEC 18004 QR Code generator (Byte mode, EC Level L,
 * Versions 2–5 supporting up to 106 UTF-8 bytes — ideal for LAN URLs & Wi-Fi Hotspot QRs).
 */
object QrBitmap {

    private data class Spec(val version: Int, val size: Int, val dataCw: Int, val ecCw: Int, val alignCenter: Int)

    private val SPECS = listOf(
        Spec(version = 2, size = 25, dataCw = 34, ecCw = 10, alignCenter = 18),
        Spec(version = 3, size = 29, dataCw = 55, ecCw = 15, alignCenter = 22),
        Spec(version = 4, size = 33, dataCw = 80, ecCw = 20, alignCenter = 26),
        Spec(version = 5, size = 37, dataCw = 108, ecCw = 26, alignCenter = 30)
    )

    fun generate(text: String, pixelSize: Int = 512, fg: Int = Color.BLACK, bg: Int = Color.WHITE): Bitmap? {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        val spec = SPECS.firstOrNull { utf8.size + 2 <= it.dataCw } ?: return null
        val codewords = buildCodewords(utf8, spec)
        val n = spec.size
        val modules = Array(n) { BooleanArray(n) }
        val isFunction = Array(n) { BooleanArray(n) }

        fun setFunc(r: Int, c: Int, dark: Boolean) {
            if (r in 0 until n && c in 0 until n) {
                modules[r][c] = dark
                isFunction[r][c] = true
            }
        }

        // Finder patterns + separators (top-left, top-right, bottom-left)
        fun drawFinder(top: Int, left: Int) {
            for (dy in -1..7) {
                for (dx in -1..7) {
                    val r = top + dy
                    val c = left + dx
                    if (r !in 0 until n || c !in 0 until n) continue
                    val dark = dy in 0..6 && dx in 0..6 &&
                        (dy == 0 || dy == 6 || dx == 0 || dx == 6 || (dy in 2..4 && dx in 2..4))
                    setFunc(r, c, dark)
                }
            }
        }
        drawFinder(0, 0)
        drawFinder(0, n - 7)
        drawFinder(n - 7, 0)

        // Timing patterns
        for (i in 8 until n - 8) {
            setFunc(6, i, i % 2 == 0)
            setFunc(i, 6, i % 2 == 0)
        }

        // Alignment pattern (single at bottom-right for versions 2-4)
        val ac = spec.alignCenter
        for (dy in -2..2) {
            for (dx in -2..2) {
                val dist = maxOf(kotlin.math.abs(dy), kotlin.math.abs(dx))
                setFunc(ac + dy, ac + dx, dist != 1)
            }
        }

        // Dark module + reserve format info areas
        setFunc(n - 8, 8, true)
        for (i in 0..8) {
            if (!isFunction[8][i]) setFunc(8, i, false)
            if (!isFunction[i][8]) setFunc(i, 8, false)
        }
        for (i in 0..7) {
            if (!isFunction[8][n - 1 - i]) setFunc(8, n - 1 - i, false)
            if (!isFunction[n - 1 - i][8]) setFunc(n - 1 - i, 8, false)
        }

        // Place data + EC bits in zig-zag columns with Mask 0: (r + c) % 2 == 0
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var right = n - 1
        var upward = true
        while (right >= 1) {
            if (right == 6) right--
            for (step in 0 until n) {
                val r = if (upward) (n - 1 - step) else step
                for (j in 0..1) {
                    val c = right - j
                    if (isFunction[r][c]) continue
                    val rawBit = if (bitIdx < totalBits) {
                        ((codewords[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1) == 1
                    } else {
                        false
                    }
                    bitIdx++
                    val masked = if ((r + c) % 2 == 0) !rawBit else rawBit
                    modules[r][c] = masked
                }
            }
            upward = !upward
            right -= 2
        }

        // Write Format Info for EC Level L (01) + Mask 0 (000) -> 0x77C4
        val fmt = 0x77C4
        fun fmtBit(i: Int): Boolean = ((fmt ushr i) and 1) == 1
        // Around top-left
        for (i in 0..5) modules[8][i] = fmtBit(14 - i)
        modules[8][7] = fmtBit(8)
        modules[8][8] = fmtBit(7)
        modules[7][8] = fmtBit(6)
        for (i in 0..5) modules[5 - i][8] = fmtBit(5 - i)
        // Split across bottom-left & top-right
        for (i in 0..6) modules[n - 1 - i][8] = fmtBit(14 - i)
        for (i in 0..7) modules[8][n - 8 + i] = fmtBit(7 - i)

        // Render with 3-module quiet zone
        val quiet = 3
        val grid = n + quiet * 2
        val scale = (pixelSize / grid).coerceAtLeast(4)
        val outPx = grid * scale
        val pixels = IntArray(outPx * outPx) { bg }
        for (r in 0 until n) {
            for (c in 0 until n) {
                if (!modules[r][c]) continue
                val y0 = (r + quiet) * scale
                val x0 = (c + quiet) * scale
                for (yy in y0 until y0 + scale) {
                    val rowOff = yy * outPx
                    for (xx in x0 until x0 + scale) {
                        pixels[rowOff + xx] = fg
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, outPx, outPx, Bitmap.Config.ARGB_8888)
    }

    private fun buildCodewords(utf8: ByteArray, spec: Spec): IntArray {
        val bits = ArrayList<Int>(spec.dataCw * 8)
        fun pushBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
        }
        pushBits(0b0100, 4) // Byte mode indicator
        pushBits(utf8.size, 8) // 8-bit character count (Versions 1-9)
        for (b in utf8) pushBits(b.toInt() and 0xFF, 8)
        val capBits = spec.dataCw * 8
        repeat(minOf(4, capBits - bits.size)) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)

        val data = IntArray(spec.dataCw)
        for (i in 0 until bits.size / 8) {
            var byteVal = 0
            for (b in 0..7) byteVal = (byteVal shl 1) or bits[i * 8 + b]
            data[i] = byteVal
        }
        var padToggle = true
        for (i in (bits.size / 8) until spec.dataCw) {
            data[i] = if (padToggle) 0xEC else 0x11
            padToggle = !padToggle
        }

        val ec = reedSolomonEncode(data, spec.ecCw)
        val out = IntArray(spec.dataCw + spec.ecCw)
        System.arraycopy(data, 0, out, 0, spec.dataCw)
        System.arraycopy(ec, 0, out, spec.dataCw, spec.ecCw)
        return out
    }

    private fun gfMul(aIn: Int, bIn: Int): Int {
        var a = aIn
        var b = bIn
        var p = 0
        repeat(8) {
            if ((b and 1) != 0) p = p xor a
            val hi = (a and 0x80) != 0
            a = (a shl 1) and 0xFF
            if (hi) a = a xor 0x1D
            b = b ushr 1
        }
        return p
    }

    private fun reedSolomonEncode(data: IntArray, ecCount: Int): IntArray {
        var gen = intArrayOf(1)
        var exp = 1
        repeat(ecCount) {
            val next = IntArray(gen.size + 1)
            for (j in gen.indices) {
                next[j] = next[j] xor gen[j]
                next[j + 1] = next[j + 1] xor gfMul(gen[j], exp)
            }
            gen = next
            exp = gfMul(exp, 2)
        }
        val rem = IntArray(data.size + ecCount)
        System.arraycopy(data, 0, rem, 0, data.size)
        for (i in data.indices) {
            val coef = rem[i]
            if (coef != 0) {
                for (j in 1 until gen.size) {
                    rem[i + j] = rem[i + j] xor gfMul(gen[j], coef)
                }
            }
        }
        return rem.copyOfRange(data.size, rem.size)
    }
}


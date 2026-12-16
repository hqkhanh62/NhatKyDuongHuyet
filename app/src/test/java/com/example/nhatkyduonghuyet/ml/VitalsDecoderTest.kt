package com.example.nhatkyduonghuyet.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Vẽ LCD bảy thanh ba hàng (SYS/DIA/PUL, chữ nghiêng) để kiểm tra bộ giải mã huyết áp trên JVM. */
class VitalsDecoderTest {
    private val w = 600
    private val h = 720

    // thanh: A B C D E F G
    private val digits = mapOf(
        '0' to "ABCDEF", '1' to "BC", '2' to "ABGED", '3' to "ABGCD", '4' to "FGBC",
        '5' to "AFGCD", '6' to "AFGECD", '7' to "ABC", '8' to "ABCDEFG", '9' to "ABCDFG"
    )

    private fun render(rows: List<Triple<String, Int, Int>>, lean: Float = 0.12f, bg: Int = 170, ink: Int = 50): IntArray {
        val g = IntArray(w * h) { bg }
        for ((text, top, dh) in rows) {
            val dw = (dh * 0.55f).toInt()
            val t = (dh * 0.11f).toInt().coerceAtLeast(3)
            val gap = (dh * 0.18f).toInt()
            var x0 = w - 40 - text.length * (dw + gap) // căn phải như máy thật
            for (ch in text) {
                val segs = digits.getValue(ch)
                fun rect(xa: Int, ya: Int, xb: Int, yb: Int) {
                    for (y in ya until yb) {
                        val shift = (lean * (dh - (y - top))).toInt()
                        for (x in xa until xb) {
                            val px = x + shift
                            if (px in 0 until w && y in 0 until h) g[y * w + px] = ink
                        }
                    }
                }
                val m = dh / 2
                if ('A' in segs) rect(x0 + t, top, x0 + dw - t, top + t)
                if ('G' in segs) rect(x0 + t, top + m - t / 2, x0 + dw - t, top + m + t / 2 + 1)
                if ('D' in segs) rect(x0 + t, top + dh - t, x0 + dw - t, top + dh)
                if ('F' in segs) rect(x0, top + t / 2, x0 + t, top + m - 2)
                if ('B' in segs) rect(x0 + dw - t, top + t / 2, x0 + dw, top + m - 2)
                if ('E' in segs) rect(x0, top + m + 2, x0 + t, top + dh - t / 2)
                if ('C' in segs) rect(x0 + dw - t, top + m + 2, x0 + dw, top + dh - t / 2)
                x0 += dw + gap
            }
        }
        // ARGB
        return IntArray(w * h) { val v = g[it]; (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
    }

    private val threeRows = listOf(Triple("124", 40, 200), Triple("55", 290, 200), Triple("105", 540, 100))

    @Test fun readsThreeRows() {
        val r = SevenSegmentDecoder.decodeVitals(render(threeRows), w, h)!!
        assertEquals(124, r.sys)
        assertEquals(55, r.dia)
        assertEquals(105, r.pulse)
    }

    @Test fun readsUprightDigitsAndDifferentValues() {
        val rows = listOf(Triple("138", 40, 200), Triple("86", 290, 200), Triple("72", 540, 100))
        val r = SevenSegmentDecoder.decodeVitals(render(rows, lean = 0f), w, h)!!
        assertEquals(Triple(138, 86, 72), Triple(r.sys, r.dia, r.pulse))
    }

    @Test fun twoRowsGiveNoPulse() {
        val r = SevenSegmentDecoder.decodeVitals(render(threeRows.take(2)), w, h)!!
        assertEquals(124 to 55, r.sys!! to r.dia!!)
        assertNull(r.pulse)
    }

    @Test fun refusesImplausibleOrder() {
        // tâm thu nhỏ hơn tâm trương -> không được đoán
        val rows = listOf(Triple("55", 40, 200), Triple("124", 290, 200), Triple("80", 540, 100))
        assertNull(SevenSegmentDecoder.decodeVitals(render(rows), w, h))
    }

    @Test fun blankScreenGivesNothing() {
        val blank = IntArray(w * h) { (0xFF shl 24) or (170 shl 16) or (170 shl 8) or 170 }
        assertNull(SevenSegmentDecoder.decodeVitals(blank, w, h))
    }
}

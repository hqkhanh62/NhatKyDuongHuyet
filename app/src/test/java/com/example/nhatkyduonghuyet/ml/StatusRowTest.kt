package com.example.nhatkyduonghuyet.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dòng mm-dd / h:mm nhỏ phía trên số lớn, đọc bằng điểm ảnh. */
class StatusRowTest {

    private val segs = mapOf(
        'A' to floatArrayOf(0.08f, 0f, 0.92f, 0.11f), 'B' to floatArrayOf(0.89f, 0.13f, 1f, 0.445f),
        'C' to floatArrayOf(0.89f, 0.555f, 1f, 0.87f), 'D' to floatArrayOf(0.08f, 0.89f, 0.92f, 1f),
        'E' to floatArrayOf(0f, 0.555f, 0.11f, 0.87f), 'F' to floatArrayOf(0f, 0.13f, 0.11f, 0.445f),
        'G' to floatArrayOf(0.08f, 0.445f, 0.92f, 0.555f)
    )
    private val pat = mapOf(
        '0' to "ABCDEF", '1' to "BC", '2' to "ABGED", '3' to "ABCDG", '4' to "FGBC",
        '5' to "AFGCD", '6' to "AFGEDC", '7' to "ABC", '8' to "ABCDEFG", '9' to "ABCDFG"
    )

    private fun argb(g: Int) = (0xFF shl 24) or (g shl 16) or (g shl 8) or g

    /** Màn hình 920x684: dòng trạng thái ~70px, số lớn ~270px. */
    private fun render(date: String, time: String, big: String = "6.4"): Triple<IntArray, Int, Int> {
        val w = 920
        val h = 684
        val px = IntArray(w * h) { argb(190) }
        fun rect(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in y0 until y1) for (x in x0 until x1) px[y * w + x] = argb(50)
        }
        fun digit(c: Char, x: Int, y: Int, dw: Int, dh: Int) {
            for (s in pat.getValue(c)) {
                val r = segs.getValue(s)
                rect(x + (r[0] * dw).toInt(), y + (r[1] * dh).toInt(), x + (r[2] * dw).toInt(), y + (r[3] * dh).toInt())
            }
        }
        // Dòng trạng thái
        var x = 90
        for (c in date) {
            if (c == '-') { rect(x, 168, x + 20, 177); x += 40 } else { digit(c, x, 133, 33, 70); x += 44 }
        }
        x = 420
        for (c in time) {
            if (c == ':') { rect(x, 149, x + 10, 159); rect(x, 175, x + 10, 185); x += 30 } else { digit(c, x, 133, 33, 70); x += 44 }
        }
        // Số lớn
        var bx = 330
        for (c in big) {
            if (c == '.') { rect(bx, 380, bx + 22, 402); bx += 40 } else { digit(c, bx, 240, 110, 170); bx += 150 }
        }
        return Triple(px, w, h)
    }

    @Test
    fun `reads date and time from the status row`() {
        val (px, w, h) = render("11-30", "6:05")
        val row = SevenSegmentDecoder.decodeStatusRow(px, w, h)
        assertNotNull(row)
        assertEquals(11, row!!.month); assertEquals(30, row.day)
        assertEquals(6, row.hour); assertEquals(5, row.minute)
    }

    @Test
    fun `reads two digit hour`() {
        val (px, w, h) = render("12-05", "12:47")
        val row = SevenSegmentDecoder.decodeStatusRow(px, w, h)!!
        assertEquals(12, row.month); assertEquals(5, row.day)
        assertEquals(12, row.hour); assertEquals(47, row.minute)
    }

    @Test
    fun `big glucose still reads with status row present`() {
        val (px, w, h) = render("11-30", "8:58", big = "7.2")
        assertEquals(7.2f, SevenSegmentDecoder.decode(px, w, h)!!.value, 0.001f)
    }

    @Test
    fun `no status row yields null`() {
        val w = 920; val h = 684
        val px = IntArray(w * h) { argb(190) }
        assertNull(SevenSegmentDecoder.decodeStatusRow(px, w, h))
    }

    @Test
    fun `mapper converts meridiem and picks nearest half day when unknown`() {
        fun row(h: Int, m: SevenSegmentDecoder.Meridiem?) =
            SevenSegmentDecoder.StatusRow(11, 30, h, 58, m, 0.95f, "")
        assertEquals(20, StatusRowMapper.time(row(8, SevenSegmentDecoder.Meridiem.PM), 900)!!.hour)
        assertEquals(0, StatusRowMapper.time(row(12, SevenSegmentDecoder.Meridiem.AM), 900)!!.hour)
        assertEquals(12, StatusRowMapper.time(row(12, SevenSegmentDecoder.Meridiem.PM), 900)!!.hour)
        // 15:44 -> 6:05 gần 18:05 hơn 06:05
        assertEquals(18, StatusRowMapper.time(row(6, null), 15 * 60 + 44)!!.hour)
        assertEquals(6, StatusRowMapper.time(row(6, null), 7 * 60)!!.hour)
        assertEquals(15, StatusRowMapper.time(row(15, null), 0)!!.hour)
    }

    @Test
    fun `mapper picks the previous year for a future date`() {
        val row = SevenSegmentDecoder.StatusRow(12, 30, null, null, null, 0.9f, "")
        assertEquals(2025, StatusRowMapper.date(row, 2026, 1, 3)!!.year)
        assertEquals(2026, StatusRowMapper.date(row, 2026, 12, 31)!!.year)
        val bad = SevenSegmentDecoder.StatusRow(2, 30, null, null, null, 0.9f, "")
        assertNull(StatusRowMapper.date(bad, 2026, 12, 1))
        assertTrue(StatusRowMapper.date(SevenSegmentDecoder.StatusRow(11, 30, null, null, null, 0.9f, ""), 2026, 12, 7)!!.iso == "2026-11-30")
    }

    @Test
    fun `reads italic leaning digits`() {
        val (px, w, h) = render("12-05", "9:07", big = "7.2")
        // Nghiêng phải ở phía trên: dịch mỗi hàng theo (y - tâm) * 0,2.
        val out = IntArray(w * h) { argb(190) }
        for (y in 0 until h) {
            val shift = ((220 - y) * 0.2f).toInt()
            for (x in 0 until w) {
                val nx = x + shift
                if (nx in 0 until w) out[y * w + nx] = px[y * w + x]
            }
        }
        val row = SevenSegmentDecoder.decodeStatusRow(out, w, h)!!
        assertEquals(12, row.month); assertEquals(5, row.day)
        assertEquals(9, row.hour); assertEquals(7, row.minute)
        assertEquals(7.2f, SevenSegmentDecoder.decode(out, w, h)!!.value, 0.001f)
    }
}

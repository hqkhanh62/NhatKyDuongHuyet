package com.example.nhatkyduonghuyet.ml

import com.example.nhatkyduonghuyet.domain.vitals.VitalField
import com.example.nhatkyduonghuyet.domain.vitals.VitalsPolicy

/** Một dòng chữ ML Kit kèm vị trí dọc (tâm) trên ảnh, để biết thứ tự SYS/DIA/PUL. */
data class VitalsOcrLine(val text: String, val centerY: Float, val heightPx: Float = 0f)

/** Kết quả đọc văn bản máy đo huyết áp. */
data class VitalsTextReading(val sys: Int, val dia: Int, val pulse: Int?)

/**
 * Tách ba số SYS / DIA / PUL từ văn bản ML Kit (Kotlin thuần, test được trên JVM).
 *
 * Máy đo huyết áp xếp ba hàng số từ trên xuống: tâm thu, tâm trương, nhịp tim. Chỉ giữ các
 * token toàn chữ số 2-3 chữ số, sắp theo vị trí dọc, rồi kiểm tra ngưỡng + tâm thu > tâm
 * trương. Nếu có nhãn SYS/DIA/PUL thì nhãn không làm hỏng việc đọc (bị bỏ qua).
 */
object VitalsTextParser {
    fun extract(lines: List<VitalsOcrLine>): VitalsTextReading? {
        val numbers = lines.sortedBy { it.centerY }.flatMap { line ->
            Regex("(?<![0-9])[0-9]{2,3}(?![0-9])").findAll(fixLookalikes(line.text)).map { it.value.toInt() }.toList()
        }
        if (numbers.size < 2) return null
        // Có thể có số lạ (ví dụ năm, số model): thử mọi bộ ba/bộ đôi liên tiếp, ưu tiên đủ ba số.
        for (start in 0..numbers.size - 3) {
            val r = VitalsPolicy.reading(numbers[start], numbers[start + 1], numbers[start + 2])
            if (r != null && r.pulse != null) return VitalsTextReading(r.sys, r.dia, r.pulse)
        }
        for (start in 0..numbers.size - 2) {
            val r = VitalsPolicy.reading(numbers[start], numbers[start + 1], null) ?: continue
            return VitalsTextReading(r.sys, r.dia, null)
        }
        return null
    }

    /** Chữ cái hay bị nhầm với chữ số trên LCD bảy thanh. */
    private fun fixLookalikes(s: String): String = buildString {
        for ((i, ch) in s.withIndex()) {
            val neighbourDigit = s.getOrNull(i - 1)?.isDigit() == true || s.getOrNull(i + 1)?.isDigit() == true
            append(
                when {
                    !neighbourDigit -> ch
                    ch == 'O' || ch == 'o' || ch == 'D' -> '0'
                    ch == 'l' || ch == 'I' || ch == '|' -> '1'
                    ch == 'S' || ch == 's' -> '5'
                    ch == 'B' -> '8'
                    else -> ch
                }
            )
        }
    }
}

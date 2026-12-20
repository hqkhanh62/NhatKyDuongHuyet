package com.example.nhatkyduonghuyet.domain.medication

import java.text.Normalizer

/**
 * Suy ra các buổi uống thuốc mặc định từ nội dung cột "Liều dùng" (`Medication.instruction`).
 *
 * Thuần Kotlin (không phụ thuộc Android/ICU regex) để chạy ổn định trên mọi phiên bản Android
 * và dễ kiểm thử bằng unit test JVM.
 */
object MedicationScheduleParser {
    const val MORNING = "MORNING"
    const val NOON = "NOON"
    const val AFTERNOON = "AFTERNOON"
    const val EVENING = "EVENING"
    const val BEDTIME = "BEDTIME"

    private fun normalizeToken(raw: String): String {
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD)
        val sb = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) continue
            val mapped = when (ch) {
                'đ', 'Đ' -> 'd'
                else -> ch.lowercaseChar()
            }
            if (mapped.isLetterOrDigit()) sb.append(mapped)
        }
        return sb.toString()
    }

    private fun tokenize(text: String): List<Pair<String, String>> {
        val tokens = mutableListOf<Pair<String, String>>()
        val current = StringBuilder()
        fun flush() {
            if (current.isEmpty()) return
            val raw = current.toString().lowercase()
            val normalized = normalizeToken(raw)
            if (normalized.isNotEmpty()) tokens.add(raw to normalized)
            current.setLength(0)
        }
        for (ch in text) {
            if (ch.isLetterOrDigit()) current.append(ch) else flush()
        }
        flush()
        return tokens
    }

    /**
     * Trả về danh sách các mã buổi (`MORNING`, `NOON`, `AFTERNOON`, `EVENING`, `BEDTIME`)
     * theo thứ tự Sáng -> Trưa -> Chiều -> Tối -> Ngủ dựa trên cột "Liều dùng".
     *
     * Một số quy tắc an toàn cho tiếng Việt:
     * - "tới" (phạm vi, ví dụ "6 tới 8") không bị nhầm thành "tối".
     * - Cụm "tối trước khi ngủ" chỉ đánh dấu `BEDTIME` (tránh đánh dấu trùng 2 buổi cho 1 liều),
     *   nhưng "tối 1 v; trước khi ngủ 1 v" vẫn đánh dấu cả `EVENING` và `BEDTIME`.
     */
    fun parsePrescribedSessions(instruction: String?): List<String> {
        if (instruction.isNullOrBlank()) return emptyList()
        val pairs = tokenize(instruction)
        if (pairs.isEmpty()) return emptyList()

        val norm = pairs.map { it.second }
        val skipIndices = mutableSetOf<Int>()
        for (i in 0 until norm.size - 3) {
            if (
                norm[i] == "toi" &&
                pairs[i].first != "tới" &&
                norm[i + 1] == "truoc" &&
                norm[i + 2] == "khi" &&
                norm[i + 3] == "ngu"
            ) {
                skipIndices.add(i)
            }
        }

        val activeNorms = mutableSetOf<String>()
        for (i in pairs.indices) {
            if (i in skipIndices) continue
            val (raw, normalized) = pairs[i]
            if (normalized == "toi" && raw == "tới") continue
            activeNorms.add(normalized)
        }

        val result = mutableListOf<String>()
        if ("sang" in activeNorms || "morning" in activeNorms) result += MORNING
        if ("trua" in activeNorms || "noon" in activeNorms) result += NOON
        if ("chieu" in activeNorms || "afternoon" in activeNorms) result += AFTERNOON
        if ("toi" in activeNorms || "evening" in activeNorms) result += EVENING
        if ("ngu" in activeNorms || "bedtime" in activeNorms) result += BEDTIME
        return result
    }
}

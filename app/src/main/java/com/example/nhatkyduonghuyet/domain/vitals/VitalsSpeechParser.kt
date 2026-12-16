package com.example.nhatkyduonghuyet.domain.vitals

/**
 * Chuyển câu nói tiếng Việt thành số nguyên huyết áp / nhịp tim.
 *
 * Trình nhận dạng giọng nói của Android thường trả sẵn chữ số ("124"), nhưng một số máy trả
 * chữ ("một trăm hai mươi tư"), nên cả hai dạng đều được xử lý. Kết quả luôn là Int và
 * đã qua [VitalsPolicy] (ngoài ngưỡng hợp lệ thì trả null).
 */
object VitalsSpeechParser {

    /** Một ô: lấy số đầu tiên hợp lệ trong câu nói. */
    fun parseField(field: VitalField, speech: String): Int? =
        numbers(speech).firstOrNull { VitalsPolicy.isValid(field, it) }
            ?: digitByDigit(speech)?.takeIf { VitalsPolicy.isValid(field, it) }

    /**
     * Cả bộ "huyết áp 124 trên 55 nhịp tim 105": số thứ nhất là tâm thu, thứ hai tâm trương,
     * thứ ba nhịp tim. Từ khoá "nhịp/mạch" ngay trước một số gán số đó cho nhịp tim.
     */
    fun parseAll(speech: String): VitalsReading? {
        val text = normalize(speech)
        val pulseKeyword = Regex("(nhịp|mạch)")
        val pulseIdx = pulseKeyword.find(text)?.range?.first
        val bpPart = if (pulseIdx != null) text.substring(0, pulseIdx) else text
        val pulsePart = if (pulseIdx != null) text.substring(pulseIdx) else ""
        val bp = numbers(bpPart)
        val rest = if (pulseIdx != null) numbers(pulsePart) else emptyList()
        return when {
            bp.size >= 3 && pulseIdx == null -> VitalsPolicy.reading(bp[0], bp[1], bp[2])
            bp.size >= 2 -> VitalsPolicy.reading(bp[0], bp[1], rest.firstOrNull())
            else -> null
        }
    }

    // ------------------------------------------------------------------ nội bộ

    private fun normalize(s: String): String =
        s.lowercase().replace('/', ' ').replace(',', ' ').replace("mmhg", " ")
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    /** Mọi số nguyên trong câu theo thứ tự xuất hiện (chữ số hoặc chữ). */
    internal fun numbers(speech: String): List<Int> {
        val out = mutableListOf<Int>()
        val tokens = normalize(speech).split(' ').filter { it.isNotEmpty() }
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.all { it.isDigit() }) {
                t.toIntOrNull()?.let { out.add(it) }
                i++
            } else if (t in WORDS || t == "trăm" || t == "mươi" || t == "mười" || t == "linh" || t == "lẻ") {
                val (value, used) = parseWords(tokens, i)
                if (used > 0) { out.add(value); i += used } else i++
            } else i++
        }
        return out
    }

    /** "một hai bốn" (đọc từng chữ số) -> 124. Chỉ dùng khi không có số nào khác. */
    private fun digitByDigit(speech: String): Int? {
        val tokens = normalize(speech).split(' ').filter { it in DIGIT_WORDS }
        if (tokens.size !in 2..3) return null
        return tokens.joinToString("") { DIGIT_WORDS.getValue(it).toString() }.toIntOrNull()
    }

    private val DIGIT_WORDS = mapOf(
        "không" to 0, "một" to 1, "mốt" to 1, "hai" to 2, "ba" to 3, "bốn" to 4, "tư" to 4,
        "năm" to 5, "lăm" to 5, "sáu" to 6, "bảy" to 7, "bẩy" to 7, "tám" to 8, "chín" to 9
    )
    private val WORDS = DIGIT_WORDS

    /**
     * Ngữ pháp số tiếng Việt: [d "trăm"] [("linh"|"lẻ") d | "mười" [d] | d "mươi" [d] | d].
     * @return (giá trị, số token đã dùng); used = 0 nếu không phải số.
     */
    private fun parseWords(t: List<String>, start: Int): Pair<Int, Int> {
        var i = start
        var value = 0
        fun digit(at: Int): Int? = t.getOrNull(at)?.let { DIGIT_WORDS[it] }

        // hàng trăm
        if (digit(i) != null && t.getOrNull(i + 1) == "trăm") {
            value += digit(i)!! * 100
            i += 2
        } else if (t.getOrNull(i) == "trăm") {
            value += 100
            i += 1
        }
        val hadHundred = i > start
        when {
            t.getOrNull(i) == "linh" || t.getOrNull(i) == "lẻ" -> {
                val d = digit(i + 1)
                if (d != null) { value += d; i += 2 } else if (hadHundred) { i += 1 }
            }
            t.getOrNull(i) == "mười" -> {
                value += 10; i += 1
                digit(i)?.let { value += it; i += 1 }
            }
            digit(i) != null && t.getOrNull(i + 1) == "mươi" -> {
                value += digit(i)!! * 10; i += 2
                digit(i)?.let { value += it; i += 1 }
            }
            digit(i) != null && !hadHundred -> { value += digit(i)!!; i += 1 }
            digit(i) != null && hadHundred -> { value += digit(i)!!; i += 1 } // "một trăm năm" = 105
        }
        return value to (i - start)
    }
}

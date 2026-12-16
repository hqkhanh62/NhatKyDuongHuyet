package com.example.nhatkyduonghuyet.domain.vitals

/** Ba chỉ số của máy đo huyết áp (đều là số nguyên). */
enum class VitalField(val label: String, val unit: String) {
    SYS("Huyết áp tâm thu", "mmHg"),
    DIA("Huyết áp tâm trương", "mmHg"),
    PULSE("Nhịp tim", "lần/phút")
}

/** Một lần đo huyết áp. [pulse] có thể thiếu nếu máy/khung hình không cho thấy. */
data class VitalsReading(val sys: Int, val dia: Int, val pulse: Int?)

/**
 * Ngưỡng hợp lệ và phân loại cho chỉ số huyết áp / nhịp tim.
 *
 * Mọi nguồn nhập (camera, giọng nói, bàn phím) đều đi qua đây để dữ liệu ghi vào
 * nhật ký luôn là số nguyên trong khoảng hợp lý. Phân loại theo bảng AHA/ACC, chỉ để
 * tham khảo, không thay thế chẩn đoán.
 */
object VitalsPolicy {
    const val MIN_SYS = 60
    const val MAX_SYS = 260
    const val MIN_DIA = 30
    const val MAX_DIA = 160
    const val MIN_PULSE = 30
    const val MAX_PULSE = 220

    fun range(field: VitalField): IntRange = when (field) {
        VitalField.SYS -> MIN_SYS..MAX_SYS
        VitalField.DIA -> MIN_DIA..MAX_DIA
        VitalField.PULSE -> MIN_PULSE..MAX_PULSE
    }

    fun isValid(field: VitalField, value: Int?): Boolean = value != null && value in range(field)

    /** Tâm thu phải lớn hơn tâm trương. */
    fun isValidPair(sys: Int, dia: Int): Boolean =
        isValid(VitalField.SYS, sys) && isValid(VitalField.DIA, dia) && sys > dia

    /** Trả về lần đo hợp lệ hoặc null; nhịp tim ngoài ngưỡng bị bỏ chứ không làm hỏng cả lần đo. */
    fun reading(sys: Int?, dia: Int?, pulse: Int?): VitalsReading? {
        if (sys == null || dia == null || !isValidPair(sys, dia)) return null
        return VitalsReading(sys, dia, pulse?.takeIf { isValid(VitalField.PULSE, it) })
    }

    /**
     * Ký tự người dùng gõ vào ô số nguyên: chỉ giữ chữ số, tối đa 3 chữ số.
     * Trả về chuỗi rỗng khi xoá hết.
     */
    fun sanitizeTyped(raw: String): String = raw.filter { it.isDigit() }.take(3)

    fun parseTyped(raw: String): Int? = sanitizeTyped(raw).toIntOrNull()

    enum class Category(val label: String) {
        LOW("Huyết áp thấp"),
        NORMAL("Bình thường"),
        ELEVATED("Hơi cao"),
        STAGE_1("Tăng huyết áp độ 1"),
        STAGE_2("Tăng huyết áp độ 2"),
        CRISIS("Rất cao - cần xử trí y tế")
    }

    fun categorize(sys: Int, dia: Int): Category = when {
        sys >= 180 || dia >= 120 -> Category.CRISIS
        sys >= 140 || dia >= 90 -> Category.STAGE_2
        sys >= 130 || dia >= 80 -> Category.STAGE_1
        sys < 90 || dia < 60 -> Category.LOW
        sys >= 120 -> Category.ELEVATED
        else -> Category.NORMAL
    }

    fun pulseNote(pulse: Int): String? = when {
        pulse < 50 -> "Nhịp tim chậm"
        pulse > 100 -> "Nhịp tim nhanh"
        else -> null
    }

    fun format(sys: Int?, dia: Int?, pulse: Int?): String = buildString {
        append(if (sys != null && dia != null) "$sys/$dia mmHg" else "-")
        if (pulse != null) append(" • $pulse lần/phút")
    }
}

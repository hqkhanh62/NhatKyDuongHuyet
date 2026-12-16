package com.example.nhatkyduonghuyet.domain.vitals

/**
 * Bỏ phiếu nhiều frame cho huyết áp: chỉ khoá khi [requiredMatches] frame liên tiếp cùng
 * đọc ra đúng cặp (tâm thu, tâm trương). Một chữ số nhạt đọc nhầm ở một frame (55 thành 56)
 * hầu như không lặp lại y hệt ở các frame kế tiếp, nên cơ chế này chặn phần lớn lỗi đọc đơn lẻ.
 *
 * Nhịp tim chỉ được nhận khi có ít nhất 2 frame đồng ý; không thì để trống cho người dùng
 * tự nhập (thà thiếu còn hơn sai).
 */
class VitalsFrameAccumulator(val requiredMatches: Int = 3) {

    sealed interface Outcome {
        data object Nothing : Outcome
        data class Progress(val hits: Int, val required: Int, val sys: Int, val dia: Int, val pulse: Int?) : Outcome
        data class Locked(val reading: VitalsReading) : Outcome
    }

    private var key: Pair<Int, Int>? = null
    private val pulses = mutableListOf<Int?>()

    fun accept(sys: Int, dia: Int, pulse: Int?): Outcome {
        val checked = VitalsPolicy.reading(sys, dia, pulse) ?: return Outcome.Nothing
        val current = checked.sys to checked.dia
        if (key != current) {
            key = current
            pulses.clear()
        }
        pulses.add(checked.pulse)
        if (pulses.size < requiredMatches) {
            return Outcome.Progress(pulses.size, requiredMatches, checked.sys, checked.dia, checked.pulse)
        }
        val stablePulse = pulses.filterNotNull().groupingBy { it }.eachCount()
            .filterValues { it >= 2 }.maxByOrNull { it.value }?.key
        reset()
        return Outcome.Locked(VitalsReading(checked.sys, checked.dia, stablePulse))
    }

    fun reset() {
        key = null
        pulses.clear()
    }
}

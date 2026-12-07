package com.example.nhatkyduonghuyet.ml

/**
 * Chuyển dòng trạng thái đọc bằng điểm ảnh ([SevenSegmentDecoder.StatusRow]) thành
 * [MeterTime]/[MeterDate]. Kotlin thuần nên test được trên JVM.
 */
object StatusRowMapper {

    fun time(row: SevenSegmentDecoder.StatusRow, nowMinutesOfDay: Int): MeterTime? {
        val h = row.hour ?: return null
        val m = row.minute ?: return null
        val hour24 = when {
            h > 12 -> h // máy đo 24h
            row.meridiem == SevenSegmentDecoder.Meridiem.AM -> h % 12
            row.meridiem == SevenSegmentDecoder.Meridiem.PM -> h % 12 + 12
            else -> {
                // Không đọc được AM/PM: chọn nửa ngày gần giờ hiện tại nhất.
                val am = h % 12
                val pm = am + 12
                val minutes = m
                val distAm = circularDistance(am * 60 + minutes, nowMinutesOfDay)
                val distPm = circularDistance(pm * 60 + minutes, nowMinutesOfDay)
                if (distAm <= distPm) am else pm
            }
        }
        // Độ tin cậy thấp hơn một chút khi AM/PM phải suy đoán.
        val confidence = if (h > 12 || row.meridiem != null) row.confidence else row.confidence * 0.85f
        return MeterTime(hour24, m, confidence)
    }

    fun date(
        row: SevenSegmentDecoder.StatusRow,
        todayYear: Int,
        todayMonth: Int,
        todayDay: Int
    ): MeterDate? {
        val month = row.month ?: return null
        val day = row.day ?: return null
        // Màn hình máy đo không có năm: lấy năm hiện tại, lùi 1 năm nếu ngày rơi vào
        // tương lai (đo ngày 30-12 nhưng đọc vào đầu tháng 1).
        var year = todayYear
        if (month > todayMonth || (month == todayMonth && day > todayDay + 1)) year -= 1
        if (!isRealDate(year, month, day)) return null
        return MeterDate(year, month, day, row.confidence, ambiguous = false)
    }

    private fun circularDistance(a: Int, b: Int): Int {
        val d = kotlin.math.abs(a - b) % (24 * 60)
        return minOf(d, 24 * 60 - d)
    }

    private fun isRealDate(year: Int, month: Int, day: Int): Boolean {
        if (month !in 1..12 || day < 1) return false
        val leap = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0
        val days = intArrayOf(31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
        return day <= days[month - 1]
    }
}

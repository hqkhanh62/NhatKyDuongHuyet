package com.example.nhatkyduonghuyet.domain.scanner

import com.example.nhatkyduonghuyet.domain.GlucosePolicy
import com.example.nhatkyduonghuyet.ml.MeterDisplayFields

/**
 * Chuỗi hướng dẫn dùng chung cho mọi điểm vào quét (Dashboard và DayDetail).
 * Một nguồn duy nhất để hai màn hình không bao giờ lệch nhau về logic/lời nhắc.
 * Thuần Kotlin nên test được trên JVM.
 */
object ScanMessages {

    const val IDLE_HINT = "Đưa màn hình máy đo vào khung và giữ yên…"
    const val LOCKING = "Đang khoá chỉ số…"
    const val NO_RESULT_HELP =
        "Chưa đọc được. Giữ máy đo cách 15-20cm, tránh lóa, hoặc bật đèn flash rồi thử lại."

    /** Gợi ý theo kết quả OCR của frame gần nhất; null = không cần gợi ý. */
    fun hintFor(fields: MeterDisplayFields, glucoseOnly: Boolean = false): String? =
        fields.errorCode?.let { code -> "Máy đo đang báo lỗi $code" }
            ?: when {
                fields.glucose == null ->
                    "Chưa thấy chỉ số - lồng cả màn hình máy đo vào khung, giữ yên" +
                        (fields.diagnostic?.let { "\n[$it]" } ?: "")

                !glucoseOnly && fields.time == null && fields.date == null ->
                    if (fields.smallTextScanned) {
                        "Máy đo không hiển thị giờ/ngày - sẽ dùng giờ điện thoại"
                    } else {
                        "Đang quét dòng trên cùng để tìm mm-dd và hh:mm…"
                    }

                else -> null
            }

    fun rejectionMessage(reason: AutoImportPipeline.RejectReason, detail: String?): String =
        when (reason) {
            AutoImportPipeline.RejectReason.METER_ERROR ->
                "Máy đo đang báo lỗi ${detail.orEmpty()} - chờ màn hình hết lỗi để đọc chỉ số."

            AutoImportPipeline.RejectReason.OUT_OF_RANGE ->
                "Bỏ qua giá trị nhiễu ${detail.orEmpty()} mmol/L (ngoài ngưỡng an toàn " +
                    "${AutoImportPipeline.formatMmol(GlucosePolicy.MIN_GLUCOSE_MMOL)}" +
                    "-${AutoImportPipeline.formatMmol(GlucosePolicy.MAX_GLUCOSE_MMOL)})."

            AutoImportPipeline.RejectReason.NOT_FINITE -> "Bỏ qua giá trị OCR không hợp lệ."
            AutoImportPipeline.RejectReason.NO_VALUE -> "Chưa đọc được chỉ số từ màn hình."
        }
}

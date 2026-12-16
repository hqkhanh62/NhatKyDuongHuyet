package com.example.nhatkyduonghuyet.ml

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Một lần đọc màn hình máy đo huyết áp (số nguyên). */
data class ScannedVitalsResult(
    val sys: Int,
    val dia: Int,
    val pulse: Int?,
    val source: String,
    val confidence: Float
)

/**
 * Quét màn hình máy đo huyết áp (B.Well...): SYS / DIA / PUL.
 *
 * Hai nguồn độc lập: bộ giải mã bảy thanh đọc thẳng điểm ảnh ([SevenSegmentDecoder.decodeVitals])
 * và ML Kit ([VitalsTextParser]). Hai nguồn mâu thuẫn ở tâm thu/tâm trương thì bỏ frame đó
 * (không đoán); đồng ý hoặc chỉ một nguồn có kết quả thì trả về. Phiếu nhiều frame và bước
 * xác nhận nằm ở lớp gọi.
 *
 * Giống [GlucoseScanner.processHybrid]: gọi từ luồng nền của analyzer, chạy tuần tự, giải phóng
 * mọi bitmap trong `finally`, và đúng một trong [process]'s `onResult`/`onError` được gọi.
 */
@Singleton
class VitalsScanner @Inject constructor() {

    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    fun process(
        fullBitmap: Bitmap,
        rotationDegrees: Int,
        roi: NormalizedRect,
        onResult: (ScannedVitalsResult?) -> Unit,
        onError: (Exception) -> Unit
    ) {
        var rotated: Bitmap? = null
        var crop: Bitmap? = null
        val outcome: Result<ScannedVitalsResult?> = try {
            val upright = ImageUtils.rotateBitmap(fullBitmap, rotationDegrees)
            rotated = upright
            val cropped = ImageUtils.cropNormalized(upright, roi.expand(PADDING_X, PADDING_Y))
            crop = cropped
            val pixel = runCatching { readPixels(cropped) }.getOrNull()
            val text = runCatching { readText(cropped) }.getOrNull()
            Result.success(combine(pixel, text))
        } catch (t: Throwable) {
            // Kể cả OutOfMemoryError: một frame hỏng không được làm sập camera.
            Result.failure(if (t is Exception) t else RuntimeException(t))
        } finally {
            if (crop !== rotated) release(crop)
            if (rotated !== fullBitmap) release(rotated)
        }
        outcome.fold(
            onSuccess = { onResult(it) },
            onFailure = { runCatching { onError(it as? Exception ?: RuntimeException(it)) } }
        )
    }

    private fun readPixels(source: Bitmap): SevenSegmentDecoder.VitalsDecoding? {
        if (source.width <= 0 || source.height <= 0) return null
        val scaled = if (source.width > MAX_ANALYSIS_WIDTH) {
            val scale = MAX_ANALYSIS_WIDTH.toFloat() / source.width
            Bitmap.createScaledBitmap(source, MAX_ANALYSIS_WIDTH, (source.height * scale).toInt().coerceAtLeast(1), true)
        } else {
            source
        }
        try {
            val pixels = IntArray(scaled.width * scaled.height)
            scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
            return SevenSegmentDecoder.decodeVitals(pixels, scaled.width, scaled.height)
        } finally {
            if (scaled !== source) release(scaled)
        }
    }

    private fun readText(source: Bitmap): VitalsTextReading? {
        val upscaled = ImageUtils.upscaleForOcr(source)
        try {
            val text = Tasks.await(
                recognizer.process(InputImage.fromBitmap(upscaled, 0)),
                ML_KIT_TIMEOUT_SECONDS,
                TimeUnit.SECONDS
            )
            val lines = text.textBlocks.flatMap { it.lines }.map { line ->
                VitalsOcrLine(
                    text = line.elements.joinToString(" ") { it.text }.ifBlank { line.text },
                    centerY = line.boundingBox?.exactCenterY() ?: 0f,
                    heightPx = (line.boundingBox?.height() ?: 0).toFloat()
                )
            }
            return VitalsTextParser.extract(lines)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } finally {
            if (upscaled !== source) release(upscaled)
        }
    }

    private fun release(bitmap: Bitmap?) {
        runCatching { if (bitmap != null && !bitmap.isRecycled) bitmap.recycle() }
    }

    internal companion object {
        const val PADDING_X = 0.06f
        const val PADDING_Y = 0.10f
        const val MAX_ANALYSIS_WIDTH = 640
        const val ML_KIT_TIMEOUT_SECONDS = 4L

        /** Hợp nhất hai nguồn; mâu thuẫn ở SYS/DIA thì trả null (không đoán). */
        fun combine(
            pixel: SevenSegmentDecoder.VitalsDecoding?,
            text: VitalsTextReading?
        ): ScannedVitalsResult? {
            val pSys = pixel?.sys
            val pDia = pixel?.dia
            if (pixel != null && pSys != null && pDia != null) {
                if (text == null) {
                    return ScannedVitalsResult(pSys, pDia, pixel.pulse, "PIXEL", pixel.confidence)
                }
                if (pSys != text.sys || pDia != text.dia) return null
                val pp = pixel.pulse
                val tp = text.pulse
                val pulse = if (pp != null && tp != null) (if (pp == tp) pp else null) else pp ?: tp
                return ScannedVitalsResult(pSys, pDia, pulse, "PIXEL+ML_KIT", maxOf(pixel.confidence, 0.95f))
            }
            if (text != null) {
                return ScannedVitalsResult(text.sys, text.dia, text.pulse, "ML_KIT", ML_KIT_CONFIDENCE)
            }
            return null
        }

        const val ML_KIT_CONFIDENCE = 0.70f
    }
}

package com.example.nhatkyduonghuyet.ml

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import javax.inject.Inject
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Một khung hình đã được AI đọc.
 *
 * [date] và [time] là ngày/giờ *lấy trên chính màn hình máy đo* (đã chuẩn hoá
 * yyyy-MM-dd / HH:mm) - null khi máy đo không hiển thị, khi đó luồng Auto
 * Import sẽ dùng ngày/giờ hệ thống làm dự phòng.
 */
data class ScannedGlucoseResult(
    val value: Float,
    val date: String? = null,
    val time: String? = null,
    val source: String = "ML_KIT",
    val confidence: Float = 0f,
    val fields: MeterDisplayFields = MeterDisplayFields()
)

/**
 * Quét màn hình máy đo bằng ML Kit Text Recognition + bộ giải mã seven-segment.
 *
 * Kiến trúc 3 lớp:
 * 1. [PixelGlucoseReader]/[SevenSegmentDecoder] đọc trực tiếp từng thanh của
 *    màn hình LCD (chính xác nhất với chữ số bảy thanh).
 * 2. ML Kit đọc toàn bộ văn bản trên màn hình, [MeterTextParser] tách 3 tầng:
 *    chỉ số X.X mmol/L, giờ HH:mm và ngày DD/MM | MM/DD | YYYY-MM-DD.
 * 3. [combineHybrid] hợp nhất hai nguồn theo độ tin cậy.
 */
@Singleton
class GlucoseScanner @Inject constructor() {

    // Khởi tạo ML Kit chỉ khi có frame thật, để parser thuần chạy được trong JVM test.
    private val pixelReader = PixelGlucoseReader()
    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val smallTextSweepPolicy = SmallTextSweepPolicy()

    fun processImage(
        image: InputImage,
        onResult: (ScannedGlucoseResult?) -> Unit,
        onError: (Exception) -> Unit
    ) {
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                onResult(initialOcrResult(visionText.text))
            }
            .addOnFailureListener { error ->
                onError(error)
            }
    }

    /**
     * Phân tích đồng bộ một frame camera. **Phải gọi từ luồng nền** (executor của
     * CameraX analyzer): hàm chặn tới khi ML Kit xong (tối đa vài giây).
     *
     * Đây là pipeline tuần tự một luồng thay cho chuỗi callback lồng 4-5 tầng
     * trước đây. Lý do: mọi bitmap trung gian có đúng một chủ sở hữu và luôn được
     * giải phóng trong `finally`, nên không còn tình trạng bitmap bị recycle khi
     * một lượt ML Kit khác vẫn đang đọc nó, và không còn frame nào "kẹt" giữ
     * cổng phân tích khiến thanh quét chạy một vòng rồi đứng/thoát.
     *
     * Hợp đồng: đúng một trong [onResult] / [onError] được gọi, trên chính luồng
     * gọi; [fullBitmap] vẫn thuộc về người gọi (hàm này không recycle nó).
     *
     * @param roi region of the rotated frame the user framed in the green guide.
     *   Passing the real on-screen frame keeps the analysed pixels identical no
     *   matter how large the preview surface is (dialog vs. full screen).
     * @param onOcrFields được gọi cho *mọi* frame phân tích, kể cả frame chưa đọc
     *   ra chỉ số - giao diện dùng để hiển thị giờ/ngày/văn bản nhận dạng được.
     */
    fun processHybrid(
        fullBitmap: Bitmap,
        rotationDegrees: Int,
        roi: NormalizedRect = ImageUtils.DISPLAY_ROI,
        glucoseOnly: Boolean = false,
        onResult: (ScannedGlucoseResult?) -> Unit,
        onError: (Exception) -> Unit,
        onOcrFields: (MeterDisplayFields) -> Unit = {}
    ) {
        var rotated: Bitmap? = null
        var ocrBitmap: Bitmap? = null
        val outcome: Result<Pair<MeterDisplayFields, PixelDisplayReading?>> = try {
            val rotatedBmp = ImageUtils.rotateBitmap(fullBitmap, rotationDegrees)
            rotated = rotatedBmp

            // 1. Cắt, tăng tương phản và nâng kích thước vùng khung căn chỉnh
            // Đệm thêm quanh khung xanh (hằng số OCR_ROI_PADDING_* trước giờ không được
            // dùng): cắt mất đáy một chữ số 7 là nó thành 1.
            val croppedOcr = ImageUtils.prepareOcrBitmap(
                rotatedBmp,
                roi.expand(OCR_ROI_PADDING_X, OCR_ROI_PADDING_Y)
            )
            ocrBitmap = croppedOcr

            // 2. Bộ giải mã 7-segment đọc trực tiếp từng thanh LCD
            val pixelResult = try {
                pixelReader.processDisplay(croppedOcr)
            } catch (e: Exception) {
                null
            }

            // 2b. Dòng ngày/giờ nhỏ: đọc bằng điểm ảnh vì ML Kit đọc chữ số bảy thanh
            // cỡ nhỏ rất kém (12-05 thành 05/02, giờ không ra).
            // Dùng ảnh gốc chưa tăng tương phản: tăng tương phản làm hai thanh gần nhau
            // dính lại ở chữ nhỏ (6 thành 8).
            val statusRow = if (glucoseOnly) null else try {
                val plain = ImageUtils.cropNormalized(rotatedBmp, roi.expand(OCR_ROI_PADDING_X, OCR_ROI_PADDING_Y))
                try {
                    pixelReader.processStatusRow(plain)
                } finally {
                    if (plain !== rotatedBmp && !plain.isRecycled) plain.recycle()
                }
            } catch (e: Exception) {
                null
            }

            // 3. ML Kit trên vùng crop; hỏng/rỗng thì quét lại toàn khung.
            val cropText = recognizeBlocking(croppedOcr)
            var fields = cropText?.let { fieldsFrom(it, allowTextFallback = true) }

            if (fields == null || (fields.glucose == null && pixelResult == null)) {
                val fullText = recognizeBlocking(rotatedBmp)
                if (fullText != null) {
                    val fullFields = fieldsFrom(fullText, allowTextFallback = true)
                    fields = if (cropText == null) {
                        fullFields
                    } else {
                        val fallbackGlucose = fullFields.glucose ?: initialExtractGlucose(fullText.text)?.let {
                            GlucoseReading(
                                value = it,
                                confidence = INITIAL_OCR_CONFIDENCE,
                                fromSpatialLine = false,
                                hasUnit = false,
                                hasDecimal = true
                            )
                        }
                        fullFields.copy(glucose = fallbackGlucose)
                    }
                }
            }

            if (fields == null && pixelResult == null) {
                Result.failure(IllegalStateException("ML Kit không đọc được frame"))
            } else {
                var resolved = applyStatusRow(fields ?: MeterDisplayFields(), statusRow)
                // 4. Lượt quét chữ nhỏ toàn chiều cao (mm-dd / hh:mm), có throttle.
                if (!glucoseOnly && shouldRunSweep(resolved)) {
                    resolved = applyStatusRow(runSmallTextSweep(rotatedBmp, roi, resolved), statusRow)
                }
                resolved = resolved.copy(
                    diagnostic = statusRow?.let { "sr=${it.raw}" }
                )
                if (glucoseOnly) {
                    // Chế độ chỉ đọc chỉ số: bỏ ngày/giờ, coi như đã quét xong dòng trên.
                    resolved = resolved.copy(time = null, date = null, smallTextScanned = true)
                }
                Result.success(resolved to pixelResult)
            }
        } catch (t: Throwable) {
            // Kể cả OutOfMemoryError: một frame hỏng không được phép làm sập camera.
            Result.failure(if (t is Exception) t else RuntimeException(t))
        } finally {
            releaseBitmap(ocrBitmap)
            if (rotated !== fullBitmap) releaseBitmap(rotated)
        }

        outcome.fold(
            onSuccess = { (fields, pixelResult) -> finishFrame(fields, pixelResult, onOcrFields, onResult) },
            onFailure = { error -> runCatching { onError(error as? Exception ?: RuntimeException(error)) } }
        )
    }

    /** Ngày/giờ đọc bằng điểm ảnh luôn thắng kết quả ML Kit của cùng trường. */
    private fun applyStatusRow(
        fields: MeterDisplayFields,
        row: SevenSegmentDecoder.StatusRow?
    ): MeterDisplayFields {
        if (row == null) return fields
        val now = java.util.Calendar.getInstance()
        val time = StatusRowMapper.time(row, now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE))
        val date = StatusRowMapper.date(
            row,
            now.get(java.util.Calendar.YEAR),
            now.get(java.util.Calendar.MONTH) + 1,
            now.get(java.util.Calendar.DAY_OF_MONTH)
        )
        return fields.copy(time = time ?: fields.time, date = date ?: fields.date)
    }

    /** ML Kit đồng bộ với hạn chót; null khi lỗi hoặc quá thời gian (không ném). */
    private fun recognizeBlocking(bitmap: Bitmap): Text? = try {
        Tasks.await(
            recognizer.process(InputImage.fromBitmap(bitmap, 0)),
            ML_KIT_TIMEOUT_SECONDS,
            TimeUnit.SECONDS
        )
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (e: Exception) {
        null
    }

    private fun releaseBitmap(bitmap: Bitmap?) {
        runCatching { if (bitmap != null && !bitmap.isRecycled) bitmap.recycle() }
    }

    /**
     * OCR camera nguyên bản của commit 583e8da.
     *
     * Không đọc pixel/seven-segment, không sweep, không suy luận ngày/giờ:
     * chỉ lấy token thập phân mà ML Kit trả về từ frame camera.
     */
    private fun initialOcrResult(rawText: String): ScannedGlucoseResult? {
        val value = initialExtractGlucose(rawText) ?: return null
        return ScannedGlucoseResult(
            value = value,
            source = "ML_KIT",
            confidence = INITIAL_OCR_CONFIDENCE
        )
    }

    private fun initialExtractGlucose(text: String): Float? {
        val normalizedText = text.replace(',', '.')
        val match = INITIAL_GLUCOSE_REGEX.find(normalizedText) ?: return null
        val value = match.value.toFloatOrNull() ?: return null
        return value.takeIf { it in INITIAL_MIN_GLUCOSE..INITIAL_MAX_GLUCOSE }
    }

    /**
     * Lượt quét thứ hai, chạy từ trên xuống dưới toàn bộ khung hình.
     *
     * Đây là cách sửa đúng bệnh "chỉ quét phần trên màn hình": dòng trạng thái của
     * máy đo (mm-dd góc trái, HH:mm góc phải) cao chưa tới 1/8 chiều cao số lớn, nên
     * nó nằm ngoài crop căn giữa và hoàn toàn vô hình với OCR. Dải này phủ hết chiều
     * cao, tương phản mạnh và phóng to tới 8x để ML Kit đủ nét chữ mà đọc.
     */
    private fun runSmallTextSweep(
        rotated: Bitmap,
        displayRoi: NormalizedRect,
        base: MeterDisplayFields
    ): MeterDisplayFields {
        var sweepBitmap: Bitmap? = null
        try {
            val bitmap = ImageUtils.prepareSmallTextBitmap(rotated, smallTextSweepRoi(displayRoi))
            sweepBitmap = bitmap
            val sweepText = recognizeBlocking(bitmap) ?: return base
            val extra = MeterTextParser.parseSmallText(
                rawText = sweepText.text,
                lines = toLines(sweepText),
                includeGlucose = true
            )
            return MeterTextParser.merge(base, extra)
        } catch (e: Exception) {
            return base
        } finally {
            releaseBitmap(sweepBitmap)
        }
    }

    private fun finishFrame(
        fields: MeterDisplayFields,
        pixelResult: PixelDisplayReading?,
        onOcrFields: (MeterDisplayFields) -> Unit,
        onResult: (ScannedGlucoseResult?) -> Unit
    ) {
        // UI callbacks are supplied by Compose/ViewModel code. A callback must
        // never be allowed to abort the frame completion path: the CameraX
        // analyzer releases its in-flight guard only after onResult returns.
        val pixelText = pixelResult?.let { "px=${it.raw}@${"%.2f".format(java.util.Locale.US, it.confidence)}" } ?: "px=none"
        val ocrText = fields.rawText.replace('\n', ' ').trim().take(36)
        val statusText = fields.diagnostic?.let { " $it" }.orEmpty()
        runCatching { onOcrFields(fields.copy(diagnostic = "$pixelText$statusText ocr='$ocrText'")) }
        val result = runCatching { combineHybrid(pixelResult, fields) }.getOrNull()
        runCatching { onResult(result) }
    }

    /** Continues scanning missing display fields, with a throttle to limit ML work. */
    private fun shouldRunSweep(fields: MeterDisplayFields): Boolean =
        smallTextSweepPolicy.shouldRun(fields, System.nanoTime() / NANOS_PER_MILLI)

    /** Chuyển cây văn bản ML Kit thành danh sách dòng kèm cỡ chữ. */
    private fun toLines(visionText: Text): List<OcrLine> = visionText.textBlocks
        .flatMap { block -> block.lines }
        .map { line ->
            // ML Kit có thể tách một chỉ số thành 3 element: ["5", ".", "7"].
            // Nối lại có dấu cách để bộ chuẩn hoá khôi phục cả dấu phẩy thập
            // phân lẫn chữ số.
            val elementText = line.elements.joinToString(" ") { it.text }
            OcrLine(
                text = elementText.ifBlank { line.text },
                heightPx = line.boundingBox?.height() ?: 0
            )
        }

    /** Chuyển cây văn bản ML Kit thành dữ liệu 3 tầng của [MeterTextParser]. */
    private fun fieldsFrom(visionText: Text, allowTextFallback: Boolean): MeterDisplayFields {
        val lines = toLines(visionText)
        // Khong co block nao thi buoc phai dung chuoi van ban gop, ke ca khi
        // nguoi goi khong muon fallback (do la du lieu duy nhat ML Kit tra ve).
        return MeterTextParser.parse(visionText.text, lines, allowTextFallback || lines.isEmpty())
    }

    private fun resultOf(fields: MeterDisplayFields, source: String = "ML_KIT"): ScannedGlucoseResult? {
        val reading = fields.glucose ?: return null
        return ScannedGlucoseResult(
            value = reading.value,
            date = fields.date?.iso,
            time = fields.time?.formatted,
            source = source,
            confidence = reading.confidence,
            fields = fields
        )
    }

    /**
     * Hợp nhất pixel reader và ML Kit.
     *
     * Ảnh đọc từ điểm ảnh thắng thế khi đủ tin cậy, kể cả khi ML Kit phản đối:
     * mô hình Latin của ML Kit đọc chữ số bảy thanh rất hay nhầm (5.7 thành 5.1),
     * còn quy tắc cũ "bất đồng là trả null" khiến một lỗi đọc sai *lặp lại*
     * chặn vĩnh viễn kết quả đúng.
     */
    private fun combineHybrid(
        pixel: PixelDisplayReading?,
        fields: MeterDisplayFields
    ): ScannedGlucoseResult? {
        val mlKit = fields.glucose

        if (pixel != null && pixel.confidence >= PIXEL_OVERRIDE_CONFIDENCE) {
            return pixelResult(pixel, fields)
        }

        if (pixel != null && pixel.confidence >= PIXEL_AUTHORITATIVE_CONFIDENCE) {
            if (mlKit == null || abs(pixel.value - mlKit.value) <= HYBRID_TOLERANCE) {
                return pixelResult(pixel, fields)
            }
        }

        // ML Kit Latin gần như không đọc được chữ số bảy thanh. Decoder đã tự loại
        // mọi kết quả dưới READING_CONFIDENCE, và bộ biểu quyết 4/6 frame phía sau
        // chặn nhiễu, nên pixel một mình đủ tin cậy. Trước đây ngưỡng 0.85 ở đây
        // vứt cả những lần đọc đúng (0.78-0.85) -> quét mãi không ra chỉ số.
        if (pixel != null && mlKit == null) {
            return pixelResult(pixel, fields)
        }

        // Hai nguồn lệch nhau nhiều: thà để người dùng xác nhận tay còn hơn đoán.
        if (pixel != null && mlKit != null && abs(pixel.value - mlKit.value) > HYBRID_TOLERANCE) {
            return null
        }

        return resultOf(fields)
    }

    private fun pixelResult(pixel: PixelDisplayReading, fields: MeterDisplayFields): ScannedGlucoseResult =
        ScannedGlucoseResult(
            value = pixel.value,
            date = fields.date?.iso,
            time = fields.time?.formatted,
            source = "PIXEL",
            confidence = pixel.confidence,
            fields = fields
        )

    /** Visible to JVM tests without exposing parsing internals to production callers. */
    internal fun extractGlucoseForTesting(text: String): Float? = MeterTextParser.extractGlucose(text)

    /** Regression hook cho đường OCR camera nguyên bản từ commit 583e8da. */
    internal fun extractInitialGlucoseForTesting(text: String): Float? = initialExtractGlucose(text)

    /** Visible to JVM tests: hybrid combination decision for a frame. */
    internal fun combineHybridForTesting(
        pixel: PixelDisplayReading?,
        mlKitValue: Float?,
        rawText: String = ""
    ): ScannedGlucoseResult? = combineHybrid(pixel, fieldsWithOverride(MeterTextParser.parse(rawText), mlKitValue))

    private fun fieldsWithOverride(fields: MeterDisplayFields, mlKitValue: Float?): MeterDisplayFields {
        val reading = mlKitValue?.let { GlucoseReading(it, 0.5f, fromSpatialLine = false, hasUnit = false, hasDecimal = true) }
        return fields.copy(glucose = reading)
    }
}

private const val NANOS_PER_MILLI = 1_000_000L

/** Hạn chót cho mỗi lượt ML Kit trong một frame; quá hạn thì bỏ frame, không treo camera. */
private const val ML_KIT_TIMEOUT_SECONDS = 3L

/** Quy tắc OCR camera nguyên bản từ commit 583e8da. */
private val INITIAL_GLUCOSE_REGEX = Regex("\\b(\\d{1,2}\\.\\d)\\b")
private const val INITIAL_MIN_GLUCOSE = 2.0f
private const val INITIAL_MAX_GLUCOSE = 30.0f
private const val INITIAL_OCR_CONFIDENCE = 0.5f

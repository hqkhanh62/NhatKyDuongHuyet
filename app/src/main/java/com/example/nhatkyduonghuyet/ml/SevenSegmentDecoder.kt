package com.example.nhatkyduonghuyet.ml

import com.example.nhatkyduonghuyet.domain.vitals.VitalField
import com.example.nhatkyduonghuyet.domain.vitals.VitalsPolicy

/**
 * Reads a seven-segment glucose value directly from display pixels.
 *
 * Replaces the old fixed-cell reader: digits are located with classic computer
 * vision (Otsu binarization -> morphological closing -> connected components ->
 * column grouping) instead of sampling three hardcoded rectangles. This keeps
 * working when the meter is held closer/farther, when label text or icons share
 * the crop, when the display is backlit (dark background) or when the frame
 * has glare or sensor noise - the cases that made the old reader misread.
 *
 * Everything operates on an ARGB [IntArray] so the decoder is unit-testable on
 * the JVM; [PixelGlucoseReader] is the thin Bitmap adapter.
 */
object SevenSegmentDecoder {

    /** A decoded display reading. */
    data class Decoding(
        val raw: String,
        val value: Float,
        val confidence: Float
    )

    /** Smallest crop we are willing to analyse. */
    private const val MIN_DIM = 16

    /** Otsu thresholds outside this range mean a flat frame (blur/glare): refuse. */
    private const val OTSU_MIN = 8
    private const val OTSU_MAX = 247

    /** Luminance band above the threshold counted as "weakly lit" segments. */
    private const val GRAY_ZONE = 15f

    /** Dark-pixel ratio inside a sampling rectangle that marks a segment as lit. */
    private const val SEGMENT_ON_THRESHOLD = 0.30f

    /** Ambiguous-segment penalty (weak 8-vs-0 / 5-vs-6 splits). */
    private const val GRAY_PENALTY = 0.8f

    /** Minimum per-digit confidence, otherwise the whole frame is refused. */
    private const val DIGIT_CONFIDENCE = 0.70f

    /** Minimum confidence for the assembled reading. */
    private const val READING_CONFIDENCE = 0.78f

    /** Applied when no decimal blob was found (it was probably missed). */
    private const val NO_DECIMAL_PENALTY = 0.90f

    /** A component this many times taller than wide is the digit "1". */
    private const val NARROW_ONE_ASPECT = 2.9f

    private const val MIN_COMPONENT_AREA_FRAC = 0.00002f
    private const val MIN_COMPONENT_H_FRAC = 0.045f
    private const val MIN_COMPONENT_AREA_PX = 8
    private const val MAX_CLOSING_RADIUS = 5
    private const val MAX_BLUR_RADIUS = 3
    private const val MAX_OPENING_RADIUS = 3

    /** A pixel is ink when darker than this fraction of its local background. */
    private const val ADAPTIVE_INK_RATIO = 0.80f

    /** Chữ nhỏ mỏng hơn nên ngưỡng mực nới hơn một chút so với số lớn. */
    private const val STATUS_INK_RATIO = 0.84f
    private const val STATUS_CLOSING_RADIUS = 2

    /**
     * Sampling rectangles sit strictly INSIDE the canonical seven-segment
     * geometry so adjacent segments cannot bleed into each other's sample
     * (the classic 7 -> 3 and 4 -> 1 confusions).
     */
    private val SAMPLE_RECTS: Map<Segment, FloatArray> = mapOf(
        Segment.A to floatArrayOf(0.20f, 0.040f, 0.80f, 0.090f),
        Segment.B to floatArrayOf(0.860f, 0.170f, 0.970f, 0.400f),
        Segment.C to floatArrayOf(0.860f, 0.600f, 0.970f, 0.830f),
        Segment.D to floatArrayOf(0.20f, 0.910f, 0.80f, 0.960f),
        Segment.E to floatArrayOf(0.030f, 0.600f, 0.140f, 0.830f),
        Segment.F to floatArrayOf(0.030f, 0.170f, 0.140f, 0.400f),
        Segment.G to floatArrayOf(0.20f, 0.470f, 0.80f, 0.530f)
    )

    private val DIGIT_PATTERNS: List<Set<Segment>> = listOf(
        setOf(Segment.A, Segment.B, Segment.C, Segment.D, Segment.E, Segment.F), // 0
        setOf(Segment.B, Segment.C),                                             // 1
        setOf(Segment.A, Segment.B, Segment.G, Segment.E, Segment.D),            // 2
        setOf(Segment.A, Segment.B, Segment.C, Segment.D, Segment.G),            // 3
        setOf(Segment.F, Segment.G, Segment.B, Segment.C),                       // 4
        setOf(Segment.A, Segment.F, Segment.G, Segment.C, Segment.D),            // 5
        setOf(Segment.A, Segment.F, Segment.G, Segment.E, Segment.C, Segment.D), // 6
        setOf(Segment.A, Segment.B, Segment.C),                                  // 7
        setOf(Segment.A, Segment.B, Segment.C, Segment.D, Segment.E, Segment.F, Segment.G), // 8
        setOf(Segment.A, Segment.B, Segment.C, Segment.D, Segment.F, Segment.G)  // 9
    )

    private enum class Segment { A, B, C, D, E, F, G }

    private class Component {
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = -1
        var maxY = -1
        var area = 0

        val width: Int get() = maxX - minX + 1
        val height: Int get() = maxY - minY + 1
        val centerX: Float get() = (minX + maxX) / 2f
        val centerY: Float get() = (minY + maxY) / 2f

        /**
         * The bezel / LCD frame shows up as a long thin line along the crop border.
         * No digit looks like that (the narrowest, "1", is under 3:1), and a strip
         * as tall as the crop would otherwise set the "digit height" for the glyph
         * filter and make the real digits look like noise.
         */
        /**
         * Đường khung mảnh. Khi chọn "mỏ neo" hàng (maxAspect = 7) loại mạnh tay để mảnh khung
         * không thành hàng giả; trong một hàng đã biết (maxAspect = 10) phải khoan dung hơn vì
         * chữ "1" đứng thẳng mảnh có thể tới ~8:1.
         */
        fun isLineLike(maxAspect: Float = 7f): Boolean =
            maxOf(width, height).toFloat() / maxOf(1, minOf(width, height)) > maxAspect

        fun touchesBorder(cropW: Int, cropH: Int): Boolean =
            minX <= 1 || minY <= 1 || maxX >= cropW - 2 || maxY >= cropH - 2

        fun isBorderStrip(cropW: Int, cropH: Int): Boolean {
            val touches = minX <= 1 || minY <= 1 || maxX >= cropW - 2 || maxY >= cropH - 2
            val aspect = maxOf(width, height).toFloat() / maxOf(1, minOf(width, height))
            return touches && aspect > 5f
        }

        /**
         * A wide crop also contains the bezel, which binarizes into one big blob
         * hugging the border. A real digit never spans more than about half of the
         * crop in both directions at once, and left in, such a blob becomes the
         * reference "digit height" that makes the real digits look like noise.
         */
        fun isBezelBlock(cropW: Int, cropH: Int): Boolean {
            val touches = minX <= 1 || minY <= 1 || maxX >= cropW - 2 || maxY >= cropH - 2
            return touches && width > 0.55f * cropW && height > 0.55f * cropH
        }
    }

    private class Glyph(first: Component) {
        var minX = first.minX
        var minY = first.minY
        var maxX = first.maxX
        var maxY = first.maxY
        val parts = mutableListOf(first)

        val width: Int get() = maxX - minX + 1
        val height: Int get() = maxY - minY + 1
        val centerX: Float get() = (minX + maxX) / 2f

        fun add(c: Component) {
            minX = minOf(minX, c.minX)
            minY = minOf(minY, c.minY)
            maxX = maxOf(maxX, c.maxX)
            maxY = maxOf(maxY, c.maxY)
            parts.add(c)
        }
    }

    /**
     * @param pixels ARGB pixels of the cropped display area (Bitmap.getPixels layout).
     * @return the decoded reading, or null when the frame should be refused.
     */
    fun decode(pixels: IntArray, width: Int, height: Int): Decoding? {
        // Polarity is not guessed from statistics (mean luminance, Otsu split and
        // outlier counts all misfire on dim, vignetted or contrast-stretched
        // photos). Both are tried instead: the common light LCD first, then a
        // backlit display. A wrong polarity turns the background into one border
        // blob, which is discarded, so it yields no reading rather than a wrong
        // one; every digit must still pass the segment classifier on its own.
        return decodeWithPolarity(pixels, width, height, darkBackground = false)
            ?: decodeWithPolarity(pixels, width, height, darkBackground = true)
    }

    private fun decodeWithPolarity(
        pixels: IntArray,
        width: Int,
        height: Int,
        darkBackground: Boolean
    ): Decoding? {
        if (width < MIN_DIM || height < MIN_DIM || pixels.size < width * height) return null
        val total = width * height

        // 1. Luminance + Otsu threshold.
        val rawLums = IntArray(total)
        for (i in 0 until total) {
            val p = pixels[i]
            rawLums[i] = (((p shr 16) and 0xFF) * 299 +
                ((p shr 8) and 0xFF) * 587 +
                (p and 0xFF) * 114) / 1000
        }
        // LCD glass photographed in dim light is full of grain (sensor noise plus
        // the LCD's own texture). Left alone, grains below the Otsu threshold are
        // fused by the closing step into one huge blob that swallows the digits.
        // A small box blur averages the grain out while keeping segments (which
        // are many pixels thick) intact.
        val lums = boxBlur(rawLums, width, height, (minOf(width, height) / 150).coerceIn(1, MAX_BLUR_RADIUS))
        val hist = IntArray(256)
        for (i in 0 until total) hist[lums[i].coerceIn(0, 255)]++
        val threshold = otsu(hist, total)
        if (threshold < OTSU_MIN || threshold > OTSU_MAX) return null

        // Polarity is a parameter: see [decode].
        // 2. Binarize. "gray" marks weakly lit pixels just past the threshold:
        // a segment that is half-gray makes 8-vs-0 ambiguous and the digit is
        // rejected instead of guessed.
        // Light display (ink = dark): threshold against the LOCAL background level
        // rather than one global Otsu value. A global value is dragged around by the
        // dark bezel and glare inside the crop, and by the grain of a dim photo.
        val localBackground = if (darkBackground) null else {
            boxBlur(lums, width, height, (minOf(width, height) / 6).coerceIn(8, 120))
        }
        val binary = IntArray(total)
        val gray = IntArray(total)
        for (i in 0 until total) {
            val v = lums[i]
            if (localBackground == null) {
                binary[i] = if (v > threshold) 1 else 0
                gray[i] = if (v >= threshold - GRAY_ZONE && v <= threshold) 1 else 0
            } else {
                val t = localBackground[i] * ADAPTIVE_INK_RATIO
                binary[i] = if (v <= t) 1 else 0
                gray[i] = if (v > t && v <= t + GRAY_ZONE) 1 else 0
            }
        }

        // 3. Opening drops the leftover grain (thinner than any segment), then
        //    closing bridges the hairline gaps between the segments of one digit
        //    without merging neighbouring digits.
        val smoothRadius = (minOf(width, height) / 120).coerceIn(1, MAX_OPENING_RADIUS)
        val despeckled = dilate(erode(binary, width, height, smoothRadius), width, height, smoothRadius)
        val radius = (minOf(width, height) / 70).coerceIn(1, MAX_CLOSING_RADIUS)
        val closed = closing(despeckled, width, height, radius)

        // 4. Connected components.
        val components = connectedComponents(closed, width, height)
        if (components.isEmpty()) return null

        val minArea = maxOf(MIN_COMPONENT_AREA_PX, (MIN_COMPONENT_AREA_FRAC * total).toInt())
        val minHeight = maxOf(10, (MIN_COMPONENT_H_FRAC * height).toInt())
        val candidates = components.filter {
            it.area >= minArea && it.height >= minHeight && it.width >= 2 &&
                !it.isBorderStrip(width, height) && !it.isBezelBlock(width, height)
        }
        if (candidates.isEmpty()) return null

        // 5. Group parts into glyphs by horizontal overlap only. A distance
        //    rule is unsafe: a narrow "1" leaves only the inter-cell gap
        //    between it and the next digit. Parts of one glyph must also be
        //    vertically close, so label text lit together with the digits
        //    (backlit meters) cannot be merged into a glyph.
        // A fragment of bezel / LCD frame cut by the crop edge can look like a "1".
        // Prefer components that do not touch the border, but keep them all when
        // that would leave fewer than two (a tight crop legitimately touches).
        val interior = candidates.filter { !it.touchesBorder(width, height) }
        val usable = if (interior.size >= 2) interior else candidates
        val sorted = usable.sortedBy { it.minX }
        val glyphs = mutableListOf<Glyph>()
        for (c in sorted) {
            var placed = false
            for (g in glyphs) {
                val overlap = minOf(g.maxX, c.maxX) - maxOf(g.minX, c.minX) + 1
                val minWidth = minOf(g.width, c.width)
                val vGap = maxOf(g.minY - c.maxY, c.minY - g.maxY)
                val verticallyClose = vGap <= 0.5f * minOf(g.height, c.height)
                if (minWidth > 0 && overlap >= 0.35f * minWidth && verticallyClose) {
                    g.add(c)
                    placed = true
                    break
                }
            }
            if (!placed) glyphs.add(Glyph(c))
        }
        if (glyphs.size < 2) return null

        // 6. Digit glyphs are the tall ones; label rows and icons are dropped.
        val glyphHeight = glyphs.maxOf { it.height }
        val digitGlyphs = glyphs.filter { it.height >= 0.6f * glyphHeight }
        if (digitGlyphs.size < 2) return null

        val bandTop = digitGlyphs.minOf { it.minY }
        val bandBottom = digitGlyphs.maxOf { it.maxY }

        // 7. Decimal-point blobs: tiny components at the baseline that are not
        //    part of any digit glyph.
        val digitParts = digitGlyphs.flatMapTo(mutableSetOf()) { it.parts }
        val maxDecimalSize = 0.30f * glyphHeight
        val decimalCandidates = components.filter {
            it !in digitParts && it.width <= maxDecimalSize && it.height <= maxDecimalSize && it.area >= 4
        }

        // 8. Classify every digit; any uncertain digit refuses the frame.
        //    (Dropping a digit silently could turn 8.7 into 7.0.)
        val readings = digitGlyphs.map { classifyGlyph(closed, gray, width, it) ?: return null }

        // 9. Attach decimals: a valid point has a digit on both sides.
        val decimalAfter = BooleanArray(digitGlyphs.size)
        var anyDecimal = false
        for (d in decimalCandidates) {
            if (d.centerY < bandTop + 0.55f * glyphHeight ||
                d.centerY > bandBottom + 0.15f * glyphHeight
            ) continue
            var bestIndex = -1
            var bestGap = Float.MAX_VALUE
            for (i in digitGlyphs.indices) {
                val g = digitGlyphs[i]
                if (g.centerX < d.centerX && d.centerX - g.centerX < 0.8f * glyphHeight) {
                    val gap = d.centerX - g.centerX
                    if (gap < bestGap) {
                        bestGap = gap
                        bestIndex = i
                    }
                }
            }
            if (bestIndex in 0 until digitGlyphs.size - 1 &&
                digitGlyphs[bestIndex + 1].centerX > d.centerX
            ) {
                decimalAfter[bestIndex] = true
                anyDecimal = true
            }
        }

        // 10. Assemble, validate range, recover a lost decimal separator.
        val raw = buildString {
            readings.forEachIndexed { i, reading ->
                append(reading.digit)
                if (decimalAfter[i]) append('.')
            }
        }

        var value = raw.toFloatOrNull()
        if (value != null && value !in MIN_GLUCOSE..MAX_GLUCOSE) {
            // mmol/L meters always show one decimal digit, so an integer above
            // the plausible range is a decimal blob we failed to detect.
            if (raw.length >= 2 && raw.all { it in '0'..'9' }) {
                value = (raw.dropLast(1) + "." + raw.last()).toFloatOrNull()
            } else {
                value = null
            }
        }
        if (value == null || value !in MIN_GLUCOSE..MAX_GLUCOSE) return null

        var confidence = readings.map { it.confidence }.average().toFloat()
        if (!anyDecimal) confidence *= NO_DECIMAL_PENALTY
        if (confidence < READING_CONFIDENCE) return null

        return Decoding(raw = raw, value = value, confidence = confidence)
    }

    // ---------------------------------------------------------------------
    // Dòng trạng thái (mm-dd bên trái, h:mm AM/PM bên phải)
    // ---------------------------------------------------------------------

    enum class Meridiem { AM, PM }

    /** Ngày/giờ đọc từ dòng trạng thái nhỏ phía trên của màn hình máy đo. */
    data class StatusRow(
        val month: Int?,
        val day: Int?,
        val hour: Int?,
        val minute: Int?,
        val meridiem: Meridiem?,
        val confidence: Float,
        val raw: String
    ) {
        val hasDate: Boolean get() = month != null && day != null
        val hasTime: Boolean get() = hour != null && minute != null
    }

    /**
     * Đọc dòng mm-dd / h:mm bằng cùng bộ phân loại bảy thanh dùng cho số lớn.
     *
     * ML Kit rất hay đọc sai hoặc bỏ sót chữ số bảy thanh cỡ nhỏ (12-05 thành
     * 05/02, giờ không ra), nên dòng này được đọc thẳng từ điểm ảnh. Đây chỉ là
     * nguồn bổ sung: trả null khi không chắc, người gọi sẽ dùng giờ hệ thống.
     */
    fun decodeStatusRow(pixels: IntArray, width: Int, height: Int): StatusRow? =
        decodeStatusRowWithPolarity(pixels, width, height, darkBackground = false)
            ?: decodeStatusRowWithPolarity(pixels, width, height, darkBackground = true)

    private fun decodeStatusRowWithPolarity(
        pixels: IntArray,
        width: Int,
        height: Int,
        darkBackground: Boolean
    ): StatusRow? {
        if (width < 64 || height < 64 || pixels.size < width * height) return null
        val total = width * height
        val rawLums = IntArray(total)
        for (i in 0 until total) {
            val p = pixels[i]
            rawLums[i] = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
        }
        val lums = boxBlur(rawLums, width, height, 1)
        val hist = IntArray(256)
        for (i in 0 until total) hist[lums[i].coerceIn(0, 255)]++
        val threshold = otsu(hist, total)
        if (threshold < OTSU_MIN || threshold > OTSU_MAX) return null

        val localBackground = if (darkBackground) null else {
            boxBlur(lums, width, height, (minOf(width, height) / 6).coerceIn(8, 120))
        }
        val binary = IntArray(total)
        val gray = IntArray(total)
        for (i in 0 until total) {
            val v = lums[i]
            if (localBackground == null) {
                binary[i] = if (v > threshold) 1 else 0
                gray[i] = if (v >= threshold - GRAY_ZONE && v <= threshold) 1 else 0
            } else {
                val t = localBackground[i] * STATUS_INK_RATIO
                binary[i] = if (v <= t) 1 else 0
                gray[i] = if (v > t && v <= t + GRAY_ZONE) 1 else 0
            }
        }
        // Nét chữ nhỏ mỏng: lọc hạt và nối khe bằng nhân nhỏ, tránh dính hai chữ số.
        val despeckled = dilate(erode(binary, width, height, 1), width, height, 1)
        val closed = closing(despeckled, width, height, STATUS_CLOSING_RADIUS)

        val components = connectedComponents(closed, width, height)
            .filter { it.area >= 6 && !it.isBorderStrip(width, height) && !it.isBezelBlock(width, height) }
        if (components.size < 4) return null

        // Chữ số trạng thái: nửa trên của khung, cao khoảng 6-22% chiều cao khung.
        val minH = (0.05f * height).toInt().coerceAtLeast(8)
        val maxH = (0.24f * height).toInt()
        // Chữ "1" hay bị tách đôi (thanh B và C cách nhau một khe), mỗi nửa thấp hơn
        // ngưỡng chiều cao; vì vậy gom mảnh thành glyph TRƯỚC rồi mới lọc theo cỡ.
        val minFragment = (0.02f * height).toInt().coerceAtLeast(5)
        val fragments = components.filter { it.height >= minFragment && it.width >= 2 && it.centerY < 0.5f * height }
        if (fragments.size < 3) return null

        val sorted = fragments.sortedBy { it.minX }
        val allGlyphs = mutableListOf<Glyph>()
        for (c in sorted) {
            var placed = false
            for (g in allGlyphs) {
                val overlap = minOf(g.maxX, c.maxX) - maxOf(g.minX, c.minX) + 1
                val minWidth = minOf(g.width, c.width)
                val vGap = maxOf(g.minY - c.maxY, c.minY - g.maxY)
                // Không gộp quá cao: chữ số dòng trạng thái nằm ngay trên số lớn và
                // trùng cột với nó, gộp vào sẽ nuốt mất chữ số.
                val mergedHeight = maxOf(g.maxY, c.maxY) - minOf(g.minY, c.minY) + 1
                if (minWidth > 0 && overlap >= 0.35f * minWidth &&
                    vGap <= 0.5f * minOf(g.height, c.height) && mergedHeight <= maxH
                ) {
                    g.add(c)
                    placed = true
                    break
                }
            }
            if (!placed) allGlyphs.add(Glyph(c))
        }
        val glyphs = allGlyphs.filter { it.height in minH..maxH }
        if (glyphs.size < 3) return null

        // Hàng chữ: nhóm glyph có cùng cỡ và cùng độ cao; chọn hàng có nhiều chữ số nhất.
        data class Row(val glyphs: List<Glyph>, val digitHeight: Float)
        var bestRow: Row? = null
        for (anchor in glyphs) {
            val h0 = anchor.height.toFloat()
            val members = glyphs.filter {
                // Chữ "1" chỉ gồm thanh B và C nên thấp hơn các chữ số khác.
                val narrowOne = it.height.toFloat() / it.width >= NARROW_ONE_ASPECT &&
                    it.height >= 0.6f * h0 && it.height <= 1.15f * h0
                (kotlin.math.abs(it.height - h0) <= 0.28f * h0 || narrowOne) &&
                    kotlin.math.abs(it.centerY() - anchor.centerY()) <= 0.45f * h0
            }
            if (members.size >= 3 && (bestRow == null || members.size > bestRow.glyphs.size)) {
                bestRow = Row(members.sortedBy { it.minX }, h0)
            }
        }
        val row = bestRow ?: return null
        val digitH = row.glyphs.map { it.height }.sorted()[row.glyphs.size / 2].toFloat()

        // Phân loại từng chữ số; glyph không phải chữ số bị bỏ.
        class Digit(val glyph: Glyph, val value: Int, val confidence: Float)
        val digits = row.glyphs.mapNotNull { g ->
            classifyGlyph(closed, gray, width, g)?.let { Digit(g, it.digit, it.confidence) }
        }
        if (digits.size < 3) return null

        // Tách nhóm ngày (trái) và giờ (phải) bằng khoảng trống lớn nhất.
        var splitAfter = -1
        var largestGap = 0f
        for (i in 0 until digits.size - 1) {
            val gap = (digits[i + 1].glyph.minX - digits[i].glyph.maxX).toFloat()
            if (gap > largestGap) {
                largestGap = gap
                splitAfter = i
            }
        }
        val hasTwoGroups = splitAfter >= 0 && largestGap >= 1.4f * digitH
        val dateDigits: List<Digit>
        val timeDigits: List<Digit>
        if (hasTwoGroups) {
            dateDigits = digits.subList(0, splitAfter + 1)
            timeDigits = digits.subList(splitAfter + 1, digits.size)
        } else {
            return null
        }

        // Ngày mm-dd: dấu gạch là thành phần dẹt ở giữa chiều cao chữ số.
        var month: Int? = null
        var day: Int? = null
        if (dateDigits.size in 3..4) {
            val dashX = components.firstOrNull { c ->
                c.width >= 0.30f * digitH && c.height <= 0.30f * digitH &&
                    c.centerX > dateDigits.first().glyph.maxX && c.centerX < dateDigits.last().glyph.minX &&
                    kotlin.math.abs(c.centerY - dateDigits.first().glyph.centerY()) <= 0.30f * digitH
            }?.centerX
            val monthDigits: List<Digit>
            val dayDigits: List<Digit>
            if (dashX != null) {
                monthDigits = dateDigits.filter { it.glyph.centerX < dashX }
                dayDigits = dateDigits.filter { it.glyph.centerX > dashX }
            } else if (dateDigits.size == 4) {
                monthDigits = dateDigits.subList(0, 2)
                dayDigits = dateDigits.subList(2, 4)
            } else {
                monthDigits = emptyList()
                dayDigits = emptyList()
            }
            if (monthDigits.size in 1..2 && dayDigits.size in 1..2) {
                val m = monthDigits.fold(0) { a, d -> a * 10 + d.value }
                val d = dayDigits.fold(0) { a, x -> a * 10 + x.value }
                if (m in 1..12 && d in 1..31) {
                    month = m
                    day = d
                }
            }
        }

        // Giờ h:mm: hai chữ số cuối là phút, phần trước là giờ.
        var hour: Int? = null
        var minute: Int? = null
        if (timeDigits.size in 3..4) {
            val h = timeDigits.dropLast(2).fold(0) { a, d -> a * 10 + d.value }
            val m = timeDigits.takeLast(2).fold(0) { a, d -> a * 10 + d.value }
            if (h in 0..23 && m in 0..59) {
                hour = h
                minute = m
            }
        }

        // AM/PM: chữ cái nhỏ ngay bên phải chữ số cuối của giờ.
        var meridiem: Meridiem? = null
        if (hour != null) {
            val last = timeDigits.last().glyph
            val letters = connectedComponentsAfter(components, last, digitH)
            if (letters != null) meridiem = classifyMeridiem(closed, gray, width, letters)
        }

        if (month == null && hour == null) return null
        val used = (if (month != null) dateDigits else emptyList()) + (if (hour != null) timeDigits else emptyList())
        val confidence = used.map { it.confidence }.average().toFloat()
        if (confidence < READING_CONFIDENCE - 0.08f) return null
        val raw = buildString {
            if (month != null) append("%02d-%02d".format(java.util.Locale.US, month, day))
            if (hour != null) append(" %d:%02d".format(java.util.Locale.US, hour, minute) + (meridiem?.name?.let { " $it" } ?: ""))
        }
        return StatusRow(month, day, hour, minute, meridiem, confidence, raw)
    }

    // ---------------------------------------------------------------------
    // Máy đo huyết áp: ba hàng SYS / DIA / PUL (số nguyên)
    // ---------------------------------------------------------------------

    /** Huyết áp tâm thu / tâm trương / nhịp tim đọc từ điểm ảnh. Trường nào không chắc thì null. */
    data class VitalsDecoding(
        val sys: Int?,
        val dia: Int?,
        val pulse: Int?,
        val confidence: Float,
        val raw: String
    ) {
        val isComplete: Boolean get() = sys != null && dia != null && pulse != null
    }

    /** Chênh lệch sáng-tối tối thiểu để coi là có nét chữ (nét nhạt vẫn còn ~40 mức). */
    private const val VITALS_MIN_CONTRAST = 18
    private const val VITALS_REL_CONTRAST = 0.17f
    /** Ngưỡng nằm ở ~58% từ điểm tối nhất tới nền sáng nhất (nét nhạt thường rỗng ruột nếu thấp hơn). */
    private const val VITALS_INK_LEVEL = 0.58f
    private const val VITALS_MIN_CONFIDENCE = 0.76f

    /**
     * Đọc ba hàng chữ số của máy đo huyết áp (B.Well, Omron...): hàng trên cùng là
     * SYS, kế đến DIA, hàng nhỏ dưới cùng là PUL.
     *
     * Khác với đường huyết (một hàng, có dấu thập phân), ở đây cần tách *hàng* trước:
     * mỗi hàng có cỡ chữ riêng nên không dùng chung một "chiều cao chữ số". Nền được
     * ước lượng bằng bộ lọc max (không phải trung bình) để chữ số nhạt phía bên phải,
     * nơi nền sáng hơn, vẫn được coi là mực.
     */
    fun decodeVitals(pixels: IntArray, width: Int, height: Int): VitalsDecoding? =
        decodeVitalsWithPolarity(pixels, width, height, darkBackground = false)
            ?: decodeVitalsWithPolarity(pixels, width, height, darkBackground = true)

    private fun decodeVitalsWithPolarity(
        pixels: IntArray,
        width: Int,
        height: Int,
        darkBackground: Boolean
    ): VitalsDecoding? {
        if (width < 64 || height < 64 || pixels.size < width * height) return null
        val total = width * height
        val minDim = minOf(width, height)
        val rawLums = IntArray(total)
        for (i in 0 until total) {
            val p = pixels[i]
            rawLums[i] = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
        }
        val lums = boxBlur(rawLums, width, height, (minDim / 200).coerceIn(1, 2))
        val hist = IntArray(256)
        for (i in 0 until total) hist[lums[i].coerceIn(0, 255)]++
        val threshold = otsu(hist, total)
        if (threshold < OTSU_MIN || threshold > OTSU_MAX) return null

        // Ngưỡng cục bộ kiểu Bernsen: giữa nền sáng nhất và điểm tối nhất quanh điểm ảnh. Nhờ vậy
        // chữ số đậm lẫn chữ số bị nhạt do góc nhìn LCD đều có đường biên đúng, không bị "phình"
        // như khi dùng một tỉ lệ cố định so với nền (làm các chữ số nghiêng dính vào nhau).
        val inkThreshold: IntArray?
        if (darkBackground) {
            inkThreshold = null
        } else {
            // Cửa sổ vừa bằng bề dày nét: rộng hơn thì vệt chuyển sáng-tối do góc nhìn LCD bị coi
            // là mực; hẹp hơn thì ruột nét dày bị coi là nền (lỗ rỗng này được lấp ở bước sau).
            val rBig = (minDim / 45).coerceIn(5, 18)
            val rSmall = rBig
            val bgMax = maxFilter(lums, width, height, rBig)
            val localMin = maxFilter(IntArray(total) { 255 - lums[it] }, width, height, rSmall)
            inkThreshold = IntArray(total) { i ->
                val hi = bgMax[i]
                val lo = 255 - localMin[i]
                // Vùng phẳng (không có nét): đặt ngưỡng thấp hơn mọi giá trị để không ra mực.
                if (hi - lo < maxOf(VITALS_MIN_CONTRAST, (VITALS_REL_CONTRAST * hi).toInt())) -1
                else lo + ((hi - lo) * VITALS_INK_LEVEL).toInt()
            }
        }
        val binary = IntArray(total)
        val gray = IntArray(total)
        for (i in 0 until total) {
            val v = lums[i]
            if (inkThreshold == null) {
                binary[i] = if (v > threshold) 1 else 0
                gray[i] = if (v >= threshold - GRAY_ZONE && v <= threshold) 1 else 0
            } else {
                val t = inkThreshold[i]
                binary[i] = if (v <= t) 1 else 0
                gray[i] = if (v > t && v <= t + GRAY_ZONE) 1 else 0
            }
        }
        val smooth = (minDim / 200).coerceIn(1, 2)
        val despeckled = dilate(erode(binary, width, height, smooth), width, height, smooth)
        // Khung đen của LCD / bóng viền chỉ cách chữ số vài điểm ảnh và dính vào chúng sau khi
        // nhị phân hoá. Xoá riêng các dải khung (cột/hàng có vệt mực liên tục dài), rồi lọc hạt
        // lần nữa để sót lại ở mép không nối chữ số với nhau.
        if (clearFrameBands(despeckled, width, height)) {
            val cleaned = dilate(erode(despeckled, width, height, smooth), width, height, smooth)
            System.arraycopy(cleaned, 0, despeckled, 0, total)
        }
        // Giai đoạn 1: tìm các dải hàng. Closing mạnh nối cả chữ số thành khối, đủ để biết hàng
        // nằm ở đâu (không cần phân biệt từng chữ số).
        val coarse = closing(despeckled, width, height, (minDim / 120).coerceIn(2, 6))
        val coarseMinArea = maxOf(12, (0.00005f * total).toInt())
        val coarseComponents = connectedComponents(coarse, width, height).filter {
            it.area >= coarseMinArea && it.width >= 3 && it.height >= 0.03f * height &&
                it.height <= 0.60f * height && it.width <= 0.80f * width &&
                !it.isLineLike() &&
                !it.isBorderStrip(width, height) && !it.isBezelBlock(width, height)
        }
        if (coarseComponents.size < 2) return null

        // Mỏ neo = thành phần cao nhất; nhận mọi thành phần có tâm nằm trong dải dọc của nó.
        // (Chỉ dùng chồng lấn khoảng dọc thì khối nhiễu ở mép trái LCD nối hai hàng làm một.)
        val pool = coarseComponents.sortedByDescending { it.height }.toMutableList()
        val bands = mutableListOf<IntArray>() // [top, bottom]
        while (pool.isNotEmpty()) {
            val anchor = pool.first()
            val slack = 0.10f * anchor.height
            val members = pool.filter {
                it.centerY >= anchor.minY - slack && it.centerY <= anchor.maxY + slack &&
                    it.height <= 1.15f * anchor.height
            }
            pool.removeAll(members.toSet())
            // Dải một hàng chữ số rộng hơn cao một chút (>= 2 chữ số); khối đơn lẻ hẹp là nhiễu.
            if (anchor.height >= 0.04f * height && members.sumOf { it.width } >= 0.8f * anchor.height) {
                bands.add(intArrayOf(maxOf(0, anchor.minY - 1), minOf(height - 1, anchor.maxY + 1)))
            }
        }
        bands.sortBy { it[0] }
        if (bands.size < 2 || bands.size > 3) return null

        // Giai đoạn 2: đọc từng hàng với closing theo cỡ chữ của CHÍNH hàng đó. Hàng nhịp tim
        // nhỏ (khe giữa các thanh chỉ vài điểm ảnh) sẽ dính thành khối nếu dùng cùng bán kính
        // với hàng huyết áp.
        class VRow(val glyphs: List<Glyph>, val digitH: Int, val binary: IntArray, val gray: IntArray)
        fun readBand(top: Int, bottom: Int): VRow? {
            val bandH = bottom - top + 1
            val sub = IntArray(width * bandH)
            val subGray = IntArray(width * bandH)
            System.arraycopy(despeckled, top * width, sub, 0, sub.size)
            System.arraycopy(gray, top * width, subGray, 0, subGray.size)
            val fine = closing(sub, width, bandH, (bandH / 55).coerceIn(2, 5))
            fillThinHoles(fine, width, bandH, (0.14f * bandH).toInt().coerceAtLeast(2))
            val parts = connectedComponents(fine, width, bandH).filter {
                it.area >= 12 && it.width >= 3 && it.height >= 0.12f * bandH &&
                    !it.isLineLike(10f) && !it.isBorderStrip(width, bandH)
            }
            if (parts.isEmpty()) return null
            val glyphs = mutableListOf<Glyph>()
            for (c in parts.sortedBy { it.minX }) {
                var placed = false
                for (g in glyphs) {
                    val overlap = minOf(g.maxX, c.maxX) - maxOf(g.minX, c.minX) + 1
                    val minWidth = minOf(g.width, c.width)
                    val vGap = maxOf(g.minY - c.maxY, c.minY - g.maxY)
                    if (minWidth > 0 && overlap >= 0.35f * minWidth && vGap <= 0.3f * minOf(g.height, c.height)) {
                        g.add(c)
                        placed = true
                        break
                    }
                }
                if (!placed) glyphs.add(Glyph(c))
            }
            val rowH = glyphs.maxOf { it.height }
            val tall = glyphs.flatMap { splitFusedGlyph(it, fine, width, rowH) }
                .filter { it.height >= 0.6f * rowH }.sortedBy { it.minX }
            // Các chữ số của một số đứng sát nhau; biểu tượng (pin/bộ nhớ) ở mép LCD cao cỡ
            // chữ số nhưng nằm cách xa. Tách thành cụm theo khe > 0.5 chiều cao rồi lấy cụm đông
            // nhất (hoà thì lấy cụm bên phải: các máy này căn phải).
            val clusters = mutableListOf(mutableListOf(tall.first()))
            for (i in 1 until tall.size) {
                if (tall[i].minX - tall[i - 1].maxX > 0.5f * rowH) clusters.add(mutableListOf(tall[i]))
                else clusters.last().add(tall[i])
            }
            val digits = clusters.maxWithOrNull(compareBy({ it.size }, { it.last().maxX })) ?: return null
            if (digits.size !in 2..3) return null
            return VRow(digits, rowH, fine, subGray)
        }
        val rows = bands.map { readBand(it[0], it[1]) }

        // Hàng nào là SYS/DIA/PUL: hàng nhịp tim luôn nhỏ hơn rõ rệt hai hàng huyết áp.
        val sysRow: VRow?
        val diaRow: VRow?
        val pulseRow: VRow?
        if (rows.size == 3) {
            sysRow = rows[0]; diaRow = rows[1]; pulseRow = rows[2]
            if (sysRow == null || diaRow == null) return null
            if (pulseRow != null && pulseRow.digitH > 0.85f * minOf(sysRow.digitH, diaRow.digitH)) return null
        } else {
            val a = rows[0]; val b = rows[1]
            // Chỉ hai hàng: chấp nhận khi cùng cỡ (SYS + DIA, không thấy PUL).
            if (a == null || b == null) return null
            if (kotlin.math.abs(a.digitH - b.digitH) > 0.2f * maxOf(a.digitH, b.digitH)) return null
            sysRow = a; diaRow = b; pulseRow = null
        }

        class RowValue(val value: Int, val confidence: Float, val text: String)
        fun read(row: VRow?): RowValue? {
            if (row == null) return null
            val readings = row.glyphs.map { classifyGlyph(row.binary, row.gray, width, it) ?: return null }
            val text = readings.joinToString("") { it.digit.toString() }
            return RowValue(text.toInt(), readings.map { it.confidence }.average().toFloat(), text)
        }
        val sys = read(sysRow)?.takeIf { it.value in VitalsPolicy.range(VitalField.SYS) } ?: return null
        val dia = read(diaRow)?.takeIf { it.value in VitalsPolicy.range(VitalField.DIA) } ?: return null
        if (sys.value <= dia.value) return null
        val pulse = read(pulseRow)?.takeIf { it.value in VitalsPolicy.range(VitalField.PULSE) }

        val used = listOfNotNull(sys, dia, pulse)
        val confidence = used.map { it.confidence }.average().toFloat()
        if (confidence < VITALS_MIN_CONFIDENCE) return null
        return VitalsDecoding(
            sys = sys.value,
            dia = dia.value,
            pulse = pulse?.value,
            confidence = confidence,
            raw = "${sys.text}/${dia.text}" + (pulse?.let { " ${it.text}" } ?: "")
        )
    }

    /**
     * Tìm khung LCD: cột có vệt mực dọc liên tục >= 55% chiều cao (hoặc hàng ngang >= 55%
     * chiều rộng) là một cạnh khung. Chữ số không bao giờ liền một mạch dài như vậy vì các
     * hàng cách nhau. Xoá mọi điểm ảnh nằm ngoài đường khung trong cùng (trái/phải/trên/dưới).
     * @return true nếu đã xoá gì đó.
     */
    private fun clearFrameBands(binary: IntArray, w: Int, h: Int): Boolean {
        fun longestRun(count: Int, at: (Int) -> Int): Int {
            val maxGap = (0.04f * count).toInt().coerceAtLeast(1)
            var best = 0
            var run = 0
            var gap = 0
            for (i in 0 until count) {
                if (at(i) == 1) { run += gap + 1; gap = 0; if (run > best) best = run }
                else if (run > 0 && gap < maxGap) gap++ else { run = 0; gap = 0 }
            }
            return best
        }
        val colFrame = BooleanArray(w) { x -> longestRun(h) { y -> binary[y * w + x] } >= 0.55f * h }
        val rowFrame = BooleanArray(h) { y -> longestRun(w) { x -> binary[y * w + x] } >= 0.55f * w }
        val left = (0..(0.35f * w).toInt()).lastOrNull { colFrame[it] } ?: -1
        val right = ((0.65f * w).toInt() until w).firstOrNull { colFrame[it] } ?: w
        val top = (0..(0.30f * h).toInt()).lastOrNull { rowFrame[it] } ?: -1
        val bottom = ((0.70f * h).toInt() until h).firstOrNull { rowFrame[it] } ?: h
        if (left < 0 && right >= w && top < 0 && bottom >= h) return false
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (x <= left || x >= right || y <= top || y >= bottom) binary[y * w + x] = 0
            }
        }
        return true
    }

    /**
     * Nét chữ nhạt (góc nhìn LCD) thường chỉ có viền, ruột rỗng: lấp các lỗ MỎNG nằm trong mực.
     * Chỉ lấp lỗ có cạnh ngắn <= [maxHoleDim]: lỗ giữa của "0", "6", "8", "9" rộng hơn nhiều
     * nên được giữ nguyên (lấp chúng sẽ biến 0 thành 8).
     */
    private fun fillThinHoles(binary: IntArray, w: Int, h: Int, maxHoleDim: Int) {
        val inverted = IntArray(w * h) { 1 - binary[it] }
        val (labels, holes) = connectedComponentsLabeled(inverted, w, h)
        val fill = BooleanArray(holes.size + 1)
        holes.forEachIndexed { i, c ->
            val touchesBorder = c.minX == 0 || c.minY == 0 || c.maxX == w - 1 || c.maxY == h - 1
            fill[i + 1] = !touchesBorder && minOf(c.width, c.height) <= maxHoleDim
        }
        for (i in binary.indices) if (labels[i] != 0 && fill[labels[i]]) binary[i] = 1
    }

    /**
     * Chữ số nghiêng đứng sát nhau (đặc biệt hàng nhịp tim nhỏ, nhạt) hay dính thành một
     * khối rộng. Một chữ số rộng tối đa ~0.85 chiều cao, nên khối rộng hơn ~1.05 lần chiều
     * cao hàng được cắt thành n phần tại cột ít mực nhất gần điểm chia đều.
     */
    private fun splitFusedGlyph(g: Glyph, binary: IntArray, width: Int, rowH: Int): List<Glyph> {
        if (g.width <= 1.05f * rowH || g.height < 0.6f * rowH) return listOf(g)
        val n = (g.width / (0.72f * rowH) + 0.5f).toInt().coerceIn(2, 3)
        val slice = g.width.toFloat() / n
        val cuts = mutableListOf(g.minX)
        for (k in 1 until n) {
            val ideal = g.minX + (k * slice).toInt()
            val lo = (ideal - 0.18f * slice).toInt().coerceAtLeast(cuts.last() + 2)
            val hi = (ideal + 0.18f * slice).toInt().coerceAtMost(g.maxX - 2)
            var bestX = ideal
            var bestInk = Int.MAX_VALUE
            for (x in lo..hi) {
                var ink = 0
                for (y in g.minY..g.maxY) ink += binary[y * width + x]
                if (ink < bestInk) { bestInk = ink; bestX = x }
            }
            cuts.add(bestX)
        }
        cuts.add(g.maxX + 1)
        val pieces = mutableListOf<Glyph>()
        for (i in 0 until n) {
            val x0 = cuts[i]
            val x1 = cuts[i + 1] - 1
            if (x1 - x0 < 2) continue
            var y0 = Int.MAX_VALUE
            var y1 = -1
            for (y in g.minY..g.maxY) {
                for (x in x0..x1) if (binary[y * width + x] == 1) { if (y < y0) y0 = y; if (y > y1) y1 = y; break }
            }
            if (y1 < y0) continue
            pieces.add(Glyph(Component().apply { minX = x0; maxX = x1; minY = y0; maxY = y1; area = (x1 - x0 + 1) * (y1 - y0 + 1) }))
        }
        return pieces.ifEmpty { listOf(g) }
    }

    /** Bộ lọc max phân tách được, O(n) mỗi hàng/cột (hàng đợi đơn điệu). */
    private fun maxFilter(src: IntArray, w: Int, h: Int, r: Int): IntArray {
        val tmp = IntArray(w * h)
        val dst = IntArray(w * h)
        val dq = IntArray(maxOf(w, h) + 1)
        for (y in 0 until h) {
            val base = y * w
            var head = 0
            var tail = 0
            var next = 0
            for (x in 0 until w) {
                val hi = minOf(w - 1, x + r)
                while (next <= hi) {
                    while (tail > head && src[base + dq[tail - 1]] <= src[base + next]) tail--
                    dq[tail++] = next++
                }
                while (dq[head] < x - r) head++
                tmp[base + x] = src[base + dq[head]]
            }
        }
        for (x in 0 until w) {
            var head = 0
            var tail = 0
            var next = 0
            for (y in 0 until h) {
                val hi = minOf(h - 1, y + r)
                while (next <= hi) {
                    while (tail > head && tmp[dq[tail - 1] * w + x] <= tmp[next * w + x]) tail--
                    dq[tail++] = next++
                }
                while (dq[head] < y - r) head++
                dst[y * w + x] = tmp[dq[head] * w + x]
            }
        }
        return dst
    }

    private fun Glyph.centerY(): Float = (minY + maxY) / 2f

    /**
     * Chữ AM/PM: khối nhỏ bên phải số cuối của giờ. Hai chữ cái thường dính liền
     * thành một khối, nên lấy nửa trái của khối làm chữ cái đầu (A hoặc P).
     */
    private fun connectedComponentsAfter(components: List<Component>, last: Glyph, digitH: Float): Glyph? {
        val blob = components.filter {
            it.minX > last.maxX && it.minX - last.maxX <= 1.5f * digitH &&
                it.height in (0.20f * digitH).toInt()..(0.85f * digitH).toInt() &&
                it.width >= 0.25f * digitH &&
                it.centerY > last.minY - 0.1f * digitH && it.centerY < last.maxY + 0.3f * digitH
        }.minByOrNull { it.minX } ?: return null
        val isPair = blob.width >= 1.3f * blob.height
        val first = Component().apply {
            minX = blob.minX
            maxX = if (isPair) blob.minX + blob.width / 2 - 1 else blob.maxX
            minY = blob.minY
            maxY = blob.maxY
            area = blob.area
        }
        return Glyph(first)
    }

    /**
     * Chữ cái nhỏ chỉ cao ~25px nên các hình chữ nhật mẫu mỏng của chữ số lớn không
     * đủ điểm ảnh. Phân biệt A/P bằng một dấu hiệu duy nhất: nét phải phía DƯỚI.
     * A có nét phải liền cả chiều cao, P chỉ có nửa trên. Không chắc thì trả null.
     */
    private fun classifyMeridiem(binary: IntArray, gray: IntArray, width: Int, letter: Glyph): Meridiem? {
        val w = letter.width
        val h = letter.height
        if (w < 3 || h < 5) return null
        fun ratio(x0: Float, y0: Float, x1: Float, y1: Float): Float = ratioIn(
            binary, gray, width,
            (letter.minX + x0 * w).toInt(), (letter.minY + y0 * h).toInt(),
            (letter.minX + x1 * w).toInt(), (letter.minY + y1 * h).toInt()
        ).first
        val topRight = ratio(0.55f, 0.05f, 1.0f, 0.45f)
        val bottomRight = ratio(0.55f, 0.55f, 1.0f, 0.95f)
        val left = ratio(0.0f, 0.05f, 0.45f, 0.95f)
        if (topRight < 0.15f || left < 0.25f) return null
        val r = bottomRight / topRight
        return when {
            r >= 0.75f -> Meridiem.AM
            r <= 0.45f -> Meridiem.PM
            else -> null
        }
    }

    private class DigitReading(val digit: Int, val confidence: Float)

    /** Độ nghiêng thử (phần của chiều cao glyph): LCD kiểu chữ nghiêng (italic). */
    private const val LEAN_MARGIN = 0.08f
    private const val LEAN_ONE_MAX_ROW_FRAC = 0.33f
    private val LEAN_CANDIDATES = floatArrayOf(0f, 0.12f, -0.12f, 0.20f, -0.20f, 0.28f, -0.28f)

    /**
     * Phân loại một glyph. Màn hình On Call Plus dùng chữ số nghiêng: lấy mẫu theo
     * hình chữ nhật chuẩn sẽ trượt các thanh (7 thành 2, 1 thành 3). Vì vậy thử
     * vài độ nghiêng và giữ kết quả tin cậy nhất; hoà thì ưu tiên ít nghiêng hơn.
     */
    private fun classifyGlyph(
        binary: IntArray,
        gray: IntArray,
        width: Int,
        glyph: Glyph
    ): DigitReading? {
        val h = glyph.height
        var best: DigitReading? = null
        for (lean in LEAN_CANDIDATES) {
            val candidate = classifyGlyphWithLean(binary, gray, width, glyph, lean * h) ?: continue
            // Nghiêng chỉ thắng khi tốt hơn rõ rệt: ảnh mờ dễ "khớp nhầm" khi có thêm tham số.
            if (best == null || candidate.confidence > best.confidence + LEAN_MARGIN) best = candidate
        }
        return best
    }

    private fun classifyGlyphWithLean(
        binary: IntArray,
        gray: IntArray,
        width: Int,
        glyph: Glyph,
        lean: Float
    ): DigitReading? {
        val h = glyph.height
        val w = glyph.width - kotlin.math.abs(lean).toInt()
        if (w < 2) return null
        if (lean != 0f && h.toFloat() / maxOf(1, w) >= NARROW_ONE_ASPECT) {
            // A leaning "1" only looks narrow once the lean is removed, so it is
            // a little less certain than an upright one.
            // Một chữ "7" nghiêng cũng hẹp sau khi bỏ độ nghiêng; phân biệt bằng bề
            // ngang thật của từng hàng điểm ảnh: "1" mảnh ở mọi hàng, "7" có thanh A rộng.
            if (maxRowExtent(binary, width, glyph) <= LEAN_ONE_MAX_ROW_FRAC * h) {
                return DigitReading(1, 0.90f)
            }
            // Không phải "1": tiếp tục lấy mẫu từng thanh theo độ nghiêng này.
        } else if (h.toFloat() / maxOf(1, w) >= NARROW_ONE_ASPECT) {
            return DigitReading(1, 0.95f)
        }
        val centerX = (glyph.minX + glyph.maxX) / 2f
        val active = mutableSetOf<Segment>()
        var maxGray = 0f
        for ((segment, r) in SAMPLE_RECTS) {
            val vMid = (r[1] + r[3]) / 2f
            val rowCenter = centerX + lean * (0.5f - vMid)
            val left = rowCenter - w / 2f
            val x0 = (left + r[0] * w).toInt()
            val y0 = (glyph.minY + r[1] * h).toInt()
            val x1 = (left + r[2] * w).toInt()
            val y1 = (glyph.minY + r[3] * h).toInt()
            val (onRatio, grayRatio) = ratioIn(binary, gray, width, x0, y0, x1, y1)
            if (onRatio >= SEGMENT_ON_THRESHOLD) {
                active.add(segment)
                if (grayRatio > maxGray) maxGray = grayRatio
            }
        }
        if (active.isEmpty()) return null

        var bestDigit = -1
        var bestScore = Float.NEGATIVE_INFINITY
        for (digit in DIGIT_PATTERNS.indices) {
            val pattern = DIGIT_PATTERNS[digit]
            val intersection = pattern.intersect(active).size
            val missing = pattern.minus(active).size
            val extra = active.minus(pattern).size
            val score = intersection - 0.8f * missing - 0.6f * extra
            if (score > bestScore) {
                bestScore = score
                bestDigit = digit
            }
        }
        if (bestDigit < 0) return null

        val pattern = DIGIT_PATTERNS[bestDigit]
        val union = pattern.union(active).size
        var confidence = if (union == 0) 0f else pattern.intersect(active).size.toFloat() / union
        if (maxGray > 0.20f) confidence *= GRAY_PENALTY
        if (confidence < DIGIT_CONFIDENCE) return null
        return DigitReading(bestDigit, confidence)
    }

    /** Bề ngang lớn nhất (minX..maxX của điểm mực) trên một hàng bất kỳ của glyph. */
    private fun maxRowExtent(binary: IntArray, width: Int, glyph: Glyph): Int {
        var best = 0
        for (y in glyph.minY..glyph.maxY) {
            var lo = Int.MAX_VALUE
            var hi = -1
            val row = y * width
            for (x in glyph.minX..glyph.maxX) {
                if (binary[row + x] == 1) {
                    if (x < lo) lo = x
                    if (x > hi) hi = x
                }
            }
            if (hi >= lo) best = maxOf(best, hi - lo + 1)
        }
        return best
    }

    /** Lit-pixel and weak-pixel ratios inside an absolute pixel rectangle. */
    private fun ratioIn(
        binary: IntArray,
        gray: IntArray,
        width: Int,
        rawX0: Int,
        rawY0: Int,
        rawX1: Int,
        rawY1: Int
    ): Pair<Float, Float> {
        val height = binary.size / width
        val x0 = rawX0.coerceIn(0, width - 1)
        val x1 = rawX1.coerceIn(x0 + 1, width)
        val y0 = rawY0.coerceIn(0, height - 1)
        val y1 = rawY1.coerceIn(y0 + 1, height)
        val count = (x1 - x0) * (y1 - y0)
        if (count <= 0) return 0f to 0f
        var on = 0
        var grayCount = 0
        for (y in y0 until y1) {
            val row = y * width
            for (x in x0 until x1) {
                if (binary[row + x] == 1) on++
                else if (gray[row + x] == 1) grayCount++
            }
        }
        return on.toFloat() / count to grayCount.toFloat() / count
    }

    /** Separable box blur (edge-clamped), O(n) per pass via running sums. */
    private fun boxBlur(src: IntArray, w: Int, h: Int, r: Int): IntArray {
        val tmp = IntArray(w * h)
        val dst = IntArray(w * h)
        val size = 2 * r + 1
        for (y in 0 until h) {
            val base = y * w
            var sum = 0
            for (k in -r..r) sum += src[base + k.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[base + x] = sum / size
                sum += src[base + (x + r + 1).coerceAtMost(w - 1)] - src[base + (x - r).coerceAtLeast(0)]
            }
        }
        for (x in 0 until w) {
            var sum = 0
            for (k in -r..r) sum += tmp[k.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                dst[y * w + x] = sum / size
                sum += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x]
            }
        }
        return dst
    }

    private fun otsu(hist: IntArray, total: Int): Int {
        var sumAll = 0.0
        for (i in 0..255) sumAll += i * hist[i]
        var sumB = 0.0
        var wB = 0.0
        var bestVar = -1.0
        var bestT = 127
        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0.0) continue
            val wF = total - wB
            if (wF == 0.0) break
            sumB += t * hist[t]
            val mB = sumB / wB
            val mF = (sumAll - sumB) / wF
            val diff = mB - mF
            val v = wB * wF * diff * diff
            if (v > bestVar) {
                bestVar = v
                bestT = t
            }
        }
        return bestT
    }

    private fun closing(src: IntArray, w: Int, h: Int, r: Int): IntArray =
        erode(dilate(src, w, h, r), w, h, r)

    private fun dilate(src: IntArray, w: Int, h: Int, r: Int): IntArray {
        val tmp = IntArray(w * h)
        val dst = IntArray(w * h)
        for (y in 0 until h) {
            val base = y * w
            for (x in 0 until w) {
                var v = 0
                val lo = maxOf(0, x - r)
                val hi = minOf(w - 1, x + r)
                for (k in lo..hi) {
                    if (src[base + k] == 1) {
                        v = 1
                        break
                    }
                }
                tmp[base + x] = v
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) {
                var v = 0
                val lo = maxOf(0, y - r)
                val hi = minOf(h - 1, y + r)
                for (k in lo..hi) {
                    if (tmp[k * w + x] == 1) {
                        v = 1
                        break
                    }
                }
                dst[y * w + x] = v
            }
        }
        return dst
    }

    private fun erode(src: IntArray, w: Int, h: Int, r: Int): IntArray {
        val tmp = IntArray(w * h)
        val dst = IntArray(w * h)
        for (y in 0 until h) {
            val base = y * w
            for (x in 0 until w) {
                var v = 1
                val lo = maxOf(0, x - r)
                val hi = minOf(w - 1, x + r)
                for (k in lo..hi) {
                    if (src[base + k] == 0) {
                        v = 0
                        break
                    }
                }
                tmp[base + x] = v
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) {
                var v = 1
                val lo = maxOf(0, y - r)
                val hi = minOf(h - 1, y + r)
                for (k in lo..hi) {
                    if (tmp[k * w + x] == 0) {
                        v = 0
                        break
                    }
                }
                dst[y * w + x] = v
            }
        }
        return dst
    }

    /** 8-connectivity flood fill with an explicit IntArray stack (no boxing). */
    private fun connectedComponents(binary: IntArray, w: Int, h: Int): List<Component> =
        connectedComponentsLabeled(binary, w, h).second

    /** Như [connectedComponents] nhưng trả thêm bản đồ nhãn (nhãn i+1 ứng với phần tử i). */
    private fun connectedComponentsLabeled(binary: IntArray, w: Int, h: Int): Pair<IntArray, List<Component>> {
        val labels = IntArray(w * h)
        val components = mutableListOf<Component>()
        val stack = IntArray(w * h)
        for (start in binary.indices) {
            if (binary[start] == 0 || labels[start] != 0) continue
            val component = Component()
            val id = components.size + 1
            var top = 0
            stack[top++] = start
            labels[start] = id
            while (top > 0) {
                val idx = stack[--top]
                val x = idx % w
                val y = idx / w
                component.area++
                if (x < component.minX) component.minX = x
                if (x > component.maxX) component.maxX = x
                if (y < component.minY) component.minY = y
                if (y > component.maxY) component.maxY = y
                val y0 = maxOf(0, y - 1)
                val y1 = minOf(h - 1, y + 1)
                val x0 = maxOf(0, x - 1)
                val x1 = minOf(w - 1, x + 1)
                for (ny in y0..y1) {
                    val row = ny * w
                    for (nx in x0..x1) {
                        if (nx == x && ny == y) continue
                        val n = row + nx
                        if (binary[n] == 1 && labels[n] == 0) {
                            labels[n] = id
                            stack[top++] = n
                        }
                    }
                }
            }
            components.add(component)
        }
        return labels to components
    }
}

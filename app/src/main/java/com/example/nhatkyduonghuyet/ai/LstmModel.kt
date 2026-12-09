package com.example.nhatkyduonghuyet.ai

import kotlin.math.exp
import kotlin.math.tanh

/**
 * LSTM 1 lớp + Dense(1), chạy thuần Kotlin (không cần TensorFlow Lite / Flex delegate).
 * Trọng số do `tools/train_lstm.py` sinh ra (`assets/lstm_weights.json`).
 *
 * Quy ước: thứ tự cổng i, f, g, o (như Keras); đầu vào là độ lệch của chuỗi đã chuẩn hoá so với
 * trung bình cửa sổ, nhân [scale]; đầu ra là độ lệch dự đoán cũng chia [scale] rồi cộng lại trung bình.
 */
class LstmModel private constructor(
    val hidden: Int,
    val scale: Float,
    private val wx: FloatArray,   // [4H]
    private val wh: FloatArray,   // [H * 4H], hàng = đơn vị ẩn trước
    private val b: FloatArray,    // [4H]
    private val wd: FloatArray,   // [H]
    private val bd: Float
) {
    /** [normalized]: chuỗi đã chuẩn hoá 0..1 (độ dài bất kỳ). Trả về giá trị kế tiếp, cũng trong thang 0..1. */
    fun predictNormalized(normalized: FloatArray): Float {
        require(normalized.isNotEmpty()) { "Chuỗi rỗng." }
        val mean = normalized.average().toFloat()
        val h = FloatArray(hidden)
        val c = FloatArray(hidden)
        val z = FloatArray(4 * hidden)
        for (v in normalized) {
            val x = (v - mean) * scale
            for (j in z.indices) z[j] = x * wx[j] + b[j]
            for (k in 0 until hidden) {
                val hk = h[k]
                if (hk == 0f) continue
                val row = k * 4 * hidden
                for (j in z.indices) z[j] += hk * wh[row + j]
            }
            for (k in 0 until hidden) {
                val i = sigmoid(z[k])
                val f = sigmoid(z[hidden + k])
                val g = tanh(z[2 * hidden + k])
                val o = sigmoid(z[3 * hidden + k])
                c[k] = f * c[k] + i * g
                h[k] = o * tanh(c[k])
            }
        }
        var out = bd
        for (k in 0 until hidden) out += h[k] * wd[k]
        return mean + out / scale
    }

    private fun sigmoid(x: Float) = 1f / (1f + exp(-x))

    companion object {
        /** Đọc file JSON phẳng do script huấn luyện sinh ra (không dùng org.json để chạy được trong unit test JVM). */
        fun fromJson(text: String): LstmModel {
            val hidden = number(text, "hidden").toInt()
            val m = LstmModel(
                hidden = hidden,
                scale = number(text, "scale"),
                wx = array(text, "Wx", 4 * hidden),
                wh = array(text, "Wh", hidden * 4 * hidden),
                b = array(text, "b", 4 * hidden),
                wd = array(text, "Wd", hidden),
                bd = array(text, "bd", 1)[0]
            )
            require(m.scale > 0f) { "scale không hợp lệ" }
            return m
        }

        private fun number(text: String, key: String): Float =
            Regex("\"$key\"\\s*:\\s*(-?[0-9.eE+-]+)").find(text)?.groupValues?.get(1)?.toFloat()
                ?: error("Thiếu trường \"$key\" trong file trọng số LSTM.")

        private fun array(text: String, key: String, expected: Int): FloatArray {
            val start = text.indexOf("\"$key\":")
            require(start >= 0) { "Thiếu trường \"$key\" trong file trọng số LSTM." }
            var i = text.indexOf('[', start)
            var depth = 0
            val begin = i
            while (i < text.length) {
                when (text[i]) { '[' -> depth++; ']' -> { depth--; if (depth == 0) break } }
                i++
            }
            val values = Regex("-?[0-9]+\\.?[0-9]*(?:[eE][-+]?[0-9]+)?")
                .findAll(text.substring(begin, i + 1)).map { it.value.toFloat() }.toList()
            require(values.size == expected) { "\"$key\": cần $expected số, có ${values.size}." }
            return values.toFloatArray()
        }
    }
}

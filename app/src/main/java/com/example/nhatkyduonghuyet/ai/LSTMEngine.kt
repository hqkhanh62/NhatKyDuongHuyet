package com.example.nhatkyduonghuyet.ai

import android.content.Context

/**
 * Chạy mô hình LSTM dự báo đường huyết đã huấn luyện trên dữ liệu của người dùng
 * (xem `tools/train_lstm.py`, trọng số ở `assets/lstm_weights.json`).
 * Suy luận thuần Kotlin nên không còn phụ thuộc TensorFlow Lite Flex delegate.
 */
class LSTMEngine(context: Context) {

    private val model: LstmModel? = try {
        context.assets.open(WEIGHTS_ASSET).use { LstmModel.fromJson(it.readBytes().toString(Charsets.UTF_8)) }
    } catch (_: Exception) {
        // Thiếu/hỏng file trọng số: để caller xử lý lỗi thay vì làm app crash khi khởi động.
        null
    }

    fun predict(input: Array<Array<FloatArray>>): Float {
        require(
            input.size == 1 &&
                input[0].size == Normalizer.SEQUENCE_LENGTH &&
                input[0].all { it.size == 1 && it[0].isFinite() }
        ) { "LSTM input phải có dạng [1, ${Normalizer.SEQUENCE_LENGTH}, 1] với giá trị hữu hạn." }

        val lstm = model ?: throw IllegalStateException("Mô hình LSTM chưa được khởi tạo.")
        val next = lstm.predictNormalized(FloatArray(Normalizer.SEQUENCE_LENGTH) { input[0][it][0] })
        check(next.isFinite()) { "Mô hình LSTM trả về giá trị không hợp lệ." }
        return Normalizer.denormalize(next)
    }

    private companion object {
        const val WEIGHTS_ASSET = "lstm_weights.json"
    }
}

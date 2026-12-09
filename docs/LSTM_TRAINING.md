# Mô hình LSTM dự báo đường huyết

- Dữ liệu huấn luyện: file CSV xuất từ app (`nhat_ky_duong_huyet_20261209_1707.csv`): 328 chỉ số (trước + sau ăn) từ 21/04 đến 09/12/2026 → 323 mẫu (5 giá trị liên tiếp → giá trị kế tiếp). File CSV không được đưa vào repo (dữ liệu sức khoẻ cá nhân).
- Kiến trúc: LSTM 1 lớp (8 đơn vị ẩn) + Dense(1). Đầu vào = độ lệch của 5 giá trị (chuẩn hoá 2–25 mmol/L) so với trung bình cửa sổ, nhân 8; đầu ra cộng lại trung bình. Cách này tránh lệch mức nền (tháng 4–6 cao 10–17, tháng 7–12 thấp hơn).
- Chạy trong app bằng Kotlin thuần (`ai/LstmModel.kt`) từ `assets/lstm_weights.json`; bỏ `lstm_model.tflite` và phụ thuộc `tensorflow-lite-select-tf-ops` (Flex). `glucose_model.tflite` (GlucosePredictor) vẫn giữ.
- Huấn luyện lại: `python3 tools/train_lstm.py <file.csv>` (numpy/pandas, không cần TF). Script in baseline và chỉ số test, ghi `lstm_weights.json` + `lstm_weights_probe.json` (vector kiểm thử cho `LstmModelTest`).

## Kết quả (tập test = 49 mẫu cuối theo thời gian, sai số tuyệt đối trung bình, mmol/L)
| Phương pháp | MAE |
|---|---|
| Lặp lại giá trị cuối | 2.16 |
| Trung bình 3 giá trị cuối | 1.44 |
| Trung bình 5 giá trị | 1.33 |
| Giá trị cách 1 lần đo | 1.07 |
| **LSTM (mô hình này)** | **1.03** (RMSE 1.35) |

Mô hình chỉ nhỉnh hơn baseline tốt nhất; với ~320 mẫu và đường huyết sau ăn dao động mạnh, sai số ~1 mmol/L là giới hạn thực tế. Mô hình cuối được huấn luyện lại trên toàn bộ dữ liệu (số epoch chọn từ validation). Dự báo chỉ mang tính tham khảo, không thay thế tư vấn y tế.

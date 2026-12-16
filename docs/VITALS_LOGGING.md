# Nhật ký huyết áp & nhịp tim (máy B.Well)

Dữ liệu lưu **số nguyên** vào `LogEntry.bpSys`, `bpDia`, `heartRate` (đã có sẵn, không cần migration DB).
Khoá bản ghi giống đường huyết: (ngày, buổi Sáng/Trưa/Chiều/Tối); đo trong cùng buổi thì cập nhật, không tạo trùng.

## Cách nhập
- **Dashboard → biểu tượng MonitorHeart / thẻ "Huyết áp & nhịp tim" → QUÉT**: AI OCR, bỏ phiếu 3 frame liên tiếp, tự lưu (tắt được để kiểm tra/sửa trước), có Hoàn tác.
- **Chi tiết ngày**: 3 ô SYS / DIA / PUL, mỗi ô có bàn phím số, micro và camera.
  - Micro: nói cả cụm "huyết áp 124 trên 55 nhịp tim 105" điền một lần, hoặc nói từng số.
  - Camera: điền cả 3 ô, hiện banner xác nhận trước khi điền.
- Ngưỡng hợp lệ: SYS 60-260, DIA 30-160, PUL 30-220, SYS > DIA. Ngoài ngưỡng thì không lưu.

## Độ tin cậy OCR
Đọc LCD bảy thanh bằng hai nguồn độc lập (điểm ảnh + ML Kit); hai nguồn lệch SYS/DIA thì bỏ frame.
Nhịp tim chỉ nhận khi ≥2 frame đồng ý. Trên ảnh thật B.Well: 124/55/105 đúng ở 2/3 khung cắt, khung rộng nhất bỏ trống nhịp tim.
Trên bộ biến thể nhân tạo (xoay, mờ, tối...) khoảng một nửa cho kết quả rỗng/thiếu và một số ít lệch 1 chữ số, vì vậy luôn kiểm tra lại số.

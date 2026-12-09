# Sửa lỗi: AI OCR chỉ quét một lượt rồi thoát / không nhận dạng được màn hình máy đo

## Triệu chứng
Thanh quét chạy hết ROI đúng một vòng (~1,6 s) rồi màn hình "Quét máy đo - AI OCR" đóng
(app sập/treo), chỉ số không được nhận dạng.

## Nguyên nhân (đọc từ mã nguồn)
1. `GlucoseScanner.processHybrid` là chuỗi callback ML Kit lồng 4-5 tầng; bitmap bị recycle ở
   **ba nơi** (preview, watchdog 5 s, scanner) -> dùng lại bitmap đã recycle / recycle hai lần.
2. Bitmap quét chữ nhỏ có thể phình tới ~16 MB/frame (4 fps) -> `OutOfMemoryError`. Đây là
   `Error`, không bị `catch (e: Exception)` bắt -> sập app ngay sau lượt đầu tiên.
3. Analyzer chụp lambda `onResult/onOcrFields`, kích thước view/khung ở lần dựng đầu tiên
   (stale), nên ROI và `liveFields` có thể lệch khi bố cục đổi.
4. Nếu composable rời màn hình trước khi `ProcessCameraProvider` sẵn sàng, camera vẫn bị bind
   vào lifecycle (rò camera) và `shutdownNow()` khiến CameraX đẩy frame vào executor đã đóng.
5. `ScanViewModel.confirm/undo/refreshInsight` chạy `viewModelScope.launch` không có try/catch.

## Thay đổi
- `ml/GlucoseScanner.kt`: `processHybrid` viết lại thành pipeline **tuần tự một luồng**
  (`Tasks.await` có hạn chót 3 s mỗi lượt ML Kit), bitmap giải phóng trong `finally`, bắt cả
  `Throwable` (OOM). Giữ nguyên `combineHybrid`, parser, sweep và các test hook.
- `ui/scanner/GlucoseCameraPreview.kt`: analyzer tách ra `analyzeFrame`, trả `ImageProxy` ngay
  sau khi sao chép bitmap, bỏ cổng `isProcessing` + watchdog, đẩy kết quả về main theo thứ tự,
  dùng `rememberUpdatedState` + `geometryRef` (hết lambda/kích thước cũ), `clearAnalyzer()`
  trước khi `shutdownNow()`, không bind camera nếu đã dispose, bật đèn flash sau khi camera sẵn sàng.
- `ml/ImageUtils.kt`: giới hạn 3 MP cho mọi bitmap OCR phóng to.
- `ui/scanner/ScanViewModel.kt`: bọc `confirm`, `undo`, `refreshInsight` bằng try/catch.
- `app/build.gradle`: bỏ khai báo trùng (CameraX, ML Kit, lifecycle, kapt, buildFeatures) và
  thư viện không dùng (`mlkit:translate`, `tensorflow-lite-support`, viewBinding) -> APK nhẹ hơn.
- Dọn `hs_err_pid*.log`, `replay_pid*.log`, `.kotlin/`; thêm `replay_pid*.log` vào `.gitignore`.

## Cần kiểm tra trên máy thật
Chưa chạy được Gradle/Android SDK trong môi trường này, nên thay đổi chưa được biên dịch.
Chạy `./gradlew testDebugUnitTest assembleDebug`, rồi quét máy đo ≥ 3 lần liên tiếp
(cả từ Dashboard và từ chi tiết ngày) để xác nhận vòng quét không dừng sau lượt đầu.

## Bản vá 2: không nhận dạng được chỉ số
- `combineHybrid`: pixel reader (đã lọc ≥ 0.78) được nhận khi ML Kit không đọc ra gì; trước đây
  ngưỡng 0.85 làm mất các lần đọc đúng.
- `processHybrid`: áp dụng `OCR_ROI_PADDING_X/Y` (đã khai báo nhưng chưa từng dùng) cho vùng crop chính.
- Khi chưa thấy chỉ số, màn hình hiện dòng chẩn đoán `[px=<raw>@<độ tin cậy> ocr='<văn bản>']`.

## Bản vá 3: bộ đọc seven-segment không đọc được On Call Plus (nguyên nhân thật)
Chạy `SevenSegmentDecoder` trực tiếp trên ảnh máy On Call Plus (trình biên dịch Kotlin có sẵn
trong Gradle) cho thấy nó trả `null` ở mọi kiểu crop. Ba lỗi:
1. **Đoán cực sai.** Quy tắc "độ sáng trung bình < 110 => màn hình nền tối" coi nền xám của LCD
   sáng chụp trong phòng tối (trung bình ~100-130) là màn hình backlit -> cả nền thành một
   "chữ số" khổng lồ. Nay thử cả hai cực (LCD sáng trước, backlit sau); cực sai chỉ cho ra
   `null`, không cho ra số sai.
2. **Hạt nhiễu của kính LCD.** Các hạt dưới ngưỡng Otsu bị phép closing dính thành một khối nuốt
   mất chữ số. Nay: làm mờ hộp nhẹ -> ngưỡng cục bộ (0.80 x độ sáng nền cục bộ) -> opening.
3. **Viền máy/khung LCD trong crop rộng** thành khối lớn làm "chiều cao chữ số" tham chiếu bị sai.
   Nay loại các khối chạm mép crop quá lớn hoặc quá dẹt.

Kết quả trên ảnh thật (chưa tăng tương phản và có tăng tương phản 1.6x như app): đọc đúng
`5.7`, độ tin cậy 1.0, ở 17/18 kiểu crop từ sát chữ số tới cả khung ảnh. 21/21 unit test của
decoder đạt (có thêm test hồi quy `reads a light LCD photographed in dim light with grainy glass`,
test này **fail** trên decoder cũ).

## Bản vá 4: không frame nào được phân tích (lỗi do bản vá 1)
`analyzeFrame` đặt lại `lastFrameDoneAt` trong `finally` kể cả với frame bị bỏ qua do throttle 250 ms.
Camera giao ~30 frame/s nên khoảng nghỉ không bao giờ đủ -> **không frame nào được phân tích**
(app hết thoát vì chẳng còn gì chạy, nhưng cũng không bao giờ có dòng chẩn đoán hay chỉ số).
Nay chỉ cập nhật mốc khi frame thực sự được phân tích; lỗi trong analyzer cũng hiện lên màn hình
dưới dạng `[lỗi: ...]`. Decoder: bỏ qua mảnh viền chạm mép crop (trước đây có thể đọc `5.7` thành `15.7`
ở crop rất rộng). Đã kiểm tra trên ảnh chụp màn hình app: khung xanh, khung có đệm và crop rộng đều đọc `5.7`.

## Bản vá 5: nguyên nhân gốc của lỗi "quét một vòng rồi thoát" - regex không tương thích Android
Màn hình hiện `NoClassDefFoundError: ...ml.MeterTextParser`. Khởi tạo tĩnh của `object MeterTextParser`
ném lỗi trên Android vì engine regex của Android là **ICU**, không phải `java.util.regex` như JVM
unit test: ICU hiểu `[:` là cú pháp lớp POSIX (`[:alpha:]`). Hai regex `LOOSE_TIME_STRIP` và
`LOOSE_TIME` có `[:;]` rồi `(?![\d:])` ở cuối nên ICU ghép thành một "lớp POSIX" sai -> lỗi cú pháp
-> `ExceptionInInitializerError` ở lần dùng đầu tiên (sập app ở bản gốc), các lần sau là
`NoClassDefFoundError`. Giả thuyết OOM ở bản vá 1 là sai: đó chỉ là biện pháp phòng thủ thêm.

Sửa: mọi `[:` trong regex đổi thành `[\\:` (9 chỗ). Kiểm tra bằng ICU4C thật
(`libicui18n`, qua ctypes) cho **mọi** `Regex(...)` trong `src/main`: 0 lỗi (trước đó 2 lỗi).
34/34 test `MeterTextParserTest` vẫn đạt.
Quy tắc cho code sau này: không bao giờ viết `[:` trong regex; test chỉ trên JVM là chưa đủ.

## Patch 6 – Đồng bộ AI OCR DayDetail ↔ Dashboard, tối ưu layout Samsung A16
- `domain/scanner/ScanMessages.kt` (mới): lời nhắc/gợi ý + `rejectionMessage` dùng chung; `ScanViewModel` và `CameraScannerDialog` cùng gọi.
- `CameraScannerDialog`: bỏ `StableReadingTracker` riêng, dùng `FrameAccumulator`/`FrameOutcome` như Dashboard (frame bị loại xoá phiếu cũ; mã lỗi máy đo đọc qua ref mới nhất, không còn closure cũ); hiện chỉ số live + dòng chẩn đoán.
- Layout cho ~411dp: tiêu đề/nút `maxLines=1` + ellipsis, banner xác nhận mỗi thông tin một dòng, 2 nút chia đều `weight(1f)`, khung trạng thái cuộn được (tối đa 96dp), `navigationBarsPadding()` ở dialog và Dashboard, overlay hint căn giữa tối đa 4 dòng, chip `maxLines=1`.
- Test mới: `ScanMessagesTest`.

## Patch 7 – Tự lưu không ghi vào database
- Nguyên nhân: ở chế độ "Tự lưu", dự báo LSTM/phân tích được chạy TRƯỚC khi ghi DB và nằm chung `try/catch (Exception)`. Lỗi ở bước AI (kể cả `Error` như UnsatisfiedLinkError của TFLite) làm bỏ qua việc lưu, hoặc sập coroutine.
- Sửa: `ScanViewModel.bestEffort{}` bọc mọi bước phụ (forecast, insight, reload logs, refresh LSTM, retrain, calibrate); DB được ghi trước. Sau `insertLog` lỗi AI không còn biến thành "không lưu được" (fallback `ScanInsight.empty()`).
- Lỗi thật (nếu có) hiện trên màn hình quét: `Không lưu được chỉ số: <Lớp lỗi>: <thông điệp>`.

## Patch 8 – Đọc ngày/giờ trên màn hình máy đo bằng điểm ảnh
- Nguyên nhân: ngày (mm-dd) và giờ (h:mm AM/PM) chỉ được đọc qua ML Kit; ML Kit đọc chữ số bảy thanh cỡ nhỏ rất kém (12-05 thành 05/02, giờ không ra) nên bản ghi thiếu ngày/giờ.
- `SevenSegmentDecoder.decodeStatusRow`: tìm dòng chữ số nhỏ ở nửa trên khung, gom mảnh thành glyph (chữ "1" hay bị tách đôi), tách nhóm ngày/giờ theo khoảng trống lớn nhất, tách tháng/ngày theo dấu gạch, đọc A/P của AM/PM qua nét phải phía dưới. Kiểm thử trên 2 ảnh chụp thật: `11-30 8:58 PM` và `11-30 6:05 AM` đọc đúng.
- `StatusRowMapper`: đổi sang `MeterTime`/`MeterDate` (năm hiện tại, lùi 1 năm nếu ngày rơi vào tương lai; không đọc được AM/PM thì chọn nửa ngày gần giờ hiện tại).
- `GlucoseScanner`: kết quả pixel luôn thắng ML Kit cho cùng trường; diagnostic hiện thêm `sr=<...>`.
- `SessionEntryCard` (DayDetail): máy đo không có giờ thì dùng giờ hệ thống thay vì để trống giờ của bản ghi.
- Test mới: `StatusRowTest` (6 test), toàn bộ 27 test của decoder đạt.

## Patch 9 – Chữ số nghiêng (italic) và ảnh gốc cho dòng ngày/giờ
- Kiểm thử 9 ảnh chụp màn hình quét thật: số lớn `7.2` ở ảnh Dashboard trước đây pixel không đọc được (ML Kit trả 9.0 sai). Nguyên nhân: màn hình On Call Plus dùng chữ số nghiêng nên các hình chữ nhật lấy mẫu chuẩn trượt khỏi thanh B/C; chữ "1" nghiêng bị đọc thành 3.
- `classifyGlyph` thử nhiều độ nghiêng (0, ±0,12, ±0,20, ±0,28 chiều cao), giữ kết quả tin cậy nhất; độ nghiêng chỉ thắng khi hơn ít nhất 0,08 để ảnh mờ không "khớp nhầm". "1" nghiêng nhận ra bằng bề ngang hàng điểm ảnh (`maxRowExtent`).
- Dòng ngày/giờ đọc trên ảnh crop GỐC (không tăng tương phản) vì tăng tương phản làm `6:05` thành `8:05`.
- Test mới: `reads italic leaning digits`; 28 test của decoder đạt.

## Patch 10 – DayDetail chỉ quét chỉ số đường huyết
- Bấm icon máy ảnh ở ô đường huyết trong DayDetail: màn hình AI OCR chỉ nhận dạng chỉ số và điền vào ô tương ứng; bỏ qua nhận dạng ngày/giờ.
- `GlucoseScanner.processHybrid(glucoseOnly = true)`: không đọc dòng ngày/giờ bằng điểm ảnh, không chạy lượt quét chữ nhỏ, xoá time/date khỏi kết quả. `GlucoseCameraPreview(glucoseOnly)` truyền cờ xuống; Dashboard giữ nguyên (đọc cả ngày/giờ).
- `CameraScannerDialog`: bỏ chip giờ/ngày và hint "đang quét dòng trên cùng"; banner chỉ hiện chỉ số. `SessionEntryCard`: chỉ ghi chỉ số vào ô; giờ bản ghi giữ nguyên (chưa có thì dùng giờ điện thoại); ghi chú không còn nhắc giờ.

## Patch 11 – Nút của dialog AI OCR (DayDetail) không đè thanh điều hướng
- Dialog toàn màn hình không nhận insets nên `navigationBarsPadding()` bằng 0: "ĐIỀN VÀO Ô / QUÉT LẠI" nằm dưới nút Quay lại/Home/Gần đây.
- `DialogProperties(decorFitsSystemWindows = false)` để nhận insets; vùng an toàn = max(insets, kích thước chuẩn của hệ thống `navigation_bar_height` / `navigation_bar_gesture_height` / `status_bar_height`).

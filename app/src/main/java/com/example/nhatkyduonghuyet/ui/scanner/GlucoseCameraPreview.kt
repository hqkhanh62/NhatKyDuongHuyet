package com.example.nhatkyduonghuyet.ui.scanner

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.example.nhatkyduonghuyet.ml.GlucoseScanner
import com.example.nhatkyduonghuyet.ml.MeterDisplayFields
import com.example.nhatkyduonghuyet.ml.SCAN_FRAME_ASPECT_RATIO
import com.example.nhatkyduonghuyet.ml.ScannedGlucoseResult
import com.example.nhatkyduonghuyet.ml.ScannedVitalsResult
import com.example.nhatkyduonghuyet.ml.VitalsScanner
import com.example.nhatkyduonghuyet.ml.scanRoiForViewport
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Analysis cadence; slower than the preview to leave CPU for ML Kit. */
const val SCAN_ANALYSIS_INTERVAL_MS = 250L

/**
 * Auto-focus/metering is re-armed this often. The initial request
 * auto-cancels after a few seconds; a handheld meter at 15-20 cm then defocuses
 * and every later frame analyses blurred digits - a major source of misreads.
 */
const val FOCUS_REFRESH_INTERVAL_MS = 2_500L

/**
 * Kích thước (px) của vùng xem và khung xanh, cập nhật mỗi lần bố cục đổi. Analyzer
 * chạy trên luồng riêng và được tạo đúng một lần, nên nó đọc hình học qua tham
 * chiếu này thay vì giá trị chụp lúc dựng lần đầu (xoay màn hình / đổi kích thước
 * dialog sẽ làm ROI lệch nếu dùng số cũ).
 */
private data class ScanGeometry(
    val viewWidthPx: Float,
    val viewHeightPx: Float,
    val frameWidthPx: Float,
    val frameHeightPx: Float
)

/**
 * Camera preview + green guide frame + hybrid scanning loop, shared by the
 * full-screen scanner and the DayDetail dialog.
 *
 * The guide frame keeps a fixed aspect ratio and its measured on-screen size is
 * translated into the analysis-frame ROI, so both entry points feed the OCR the
 * exact same framing of the meter display.
 *
 * Vòng phân tích là **tuần tự trên một luồng**: mỗi frame được chuyển thành
 * bitmap, trả `ImageProxy` ngay, rồi [GlucoseScanner.processHybrid] chạy đồng bộ
 * và giải phóng mọi bitmap trong `finally`. Analyzer chưa quay về thì CameraX chưa
 * giao frame mới, nên không cần cổng "đang xử lý" / watchdog riêng - hai thứ từng
 * là nguồn của lỗi kẹt cổng và recycle bitmap hai lần khiến vòng quét chỉ chạy một
 * lượt. Kết quả được đẩy về luồng chính theo đúng thứ tự (fields trước, kết quả sau).
 */
@OptIn(androidx.camera.core.ExperimentalGetImage::class)
@Composable
fun GlucoseCameraPreview(
    scanner: GlucoseScanner,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    torchEnabled: Boolean = false,
    onCameraReady: (CameraControl) -> Unit = {},
    onError: (Exception) -> Unit = {},
    onOcrFields: (MeterDisplayFields) -> Unit = {},
    /** Chỉ đọc chỉ số đường huyết: bỏ qua đọc ngày/giờ trên màn hình máy đo. */
    glucoseOnly: Boolean = false,
    /** Khác null: quét máy đo HUYẾT ÁP (3 hàng số nguyên) thay vì đường huyết. */
    vitalsScanner: VitalsScanner? = null,
    onVitalsResult: (ScannedVitalsResult) -> Unit = {},
    /** Tỉ lệ rộng/cao của khung xanh; màn hình huyết áp cao hơn rộng nên cần khung đứng. */
    frameAspectRatio: Float = SCAN_FRAME_ASPECT_RATIO,
    overlay: @Composable BoxScope.(ScanFrameSpec) -> Unit = { spec -> ScanGuideFrame(spec) },
    onResult: (ScannedGlucoseResult) -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val stopped = remember { AtomicBoolean(false) }
    val lastFrameDoneAt = remember { AtomicLong(0L) }
    val cameraProviderRef = remember { AtomicReference<ProcessCameraProvider?>(null) }
    val analysisRef = remember { AtomicReference<ImageAnalysis?>(null) }
    val cameraControlRef = remember { AtomicReference<CameraControl?>(null) }
    val focusActionRef = remember { AtomicReference<FocusMeteringAction?>(null) }
    val lastFocusRequestAt = remember { AtomicLong(0L) }
    val previewViewRef = remember { AtomicReference<PreviewView?>(null) }
    val geometryRef = remember { AtomicReference<ScanGeometry?>(null) }
    // The analyzer lambda is created once, so everything it reads must live in
    // refs / updated-state holders, otherwise it keeps the first composition's
    // callbacks (stale `review`, `liveFields`, ViewModel lambdas...).
    val enabledRef = remember { AtomicBoolean(enabled) }
    enabledRef.set(enabled)
    val glucoseOnlyRef = remember { AtomicBoolean(glucoseOnly) }
    glucoseOnlyRef.set(glucoseOnly)
    val torchRef = remember { AtomicBoolean(torchEnabled) }
    torchRef.set(torchEnabled)
    val currentOnResult = rememberUpdatedState(onResult)
    val currentOnVitals = rememberUpdatedState(onVitalsResult)
    val currentOnOcrFields = rememberUpdatedState(onOcrFields)
    val currentOnError = rememberUpdatedState(onError)
    val currentOnCameraReady = rememberUpdatedState(onCameraReady)

    DisposableEffect(Unit) {
        onDispose {
            stopped.set(true)
            // Order matters: stop frame delivery first, then release the camera,
            // then the executor. shutdownNow() also interrupts an in-flight
            // ML Kit wait, which processHybrid treats as "no result".
            runCatching { analysisRef.getAndSet(null)?.clearAnalyzer() }
            runCatching { cameraProviderRef.getAndSet(null)?.unbindAll() }
            cameraExecutor.shutdownNow()
            mainHandler.removeCallbacksAndMessages(null)
        }
    }

    DisposableEffect(torchEnabled) {
        runCatching { cameraControlRef.get()?.enableTorch(torchEnabled) }
        onDispose { }
    }

    BoxWithConstraints(modifier = modifier) {
        val viewWidthPx = with(density) { maxWidth.toPx() }
        val viewHeightPx = with(density) { maxHeight.toPx() }

        // Guide frame: same shape everywhere, ~82% of the shortest usable side.
        val frameWidthPx = minOf(viewWidthPx * 0.86f, viewHeightPx * 0.86f * frameAspectRatio)
        val frameHeightPx = frameWidthPx / frameAspectRatio
        val frameWidthDp = with(density) { frameWidthPx.toDp() }
        val frameHeightDp = with(density) { frameHeightPx.toDp() }
        geometryRef.set(ScanGeometry(viewWidthPx, viewHeightPx, frameWidthPx, frameHeightPx))

        AndroidView(
            factory = { ctx ->
                val previewView = PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                }
                previewViewRef.set(previewView)
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                cameraProviderFuture.addListener({
                    // The composable may already have left composition while the
                    // provider was starting; binding now would leak an open camera.
                    if (stopped.get()) return@addListener
                    val provider = try {
                        cameraProviderFuture.get()
                    } catch (e: Exception) {
                        currentOnError.value(e)
                        return@addListener
                    }
                    cameraProviderRef.set(provider)

                    val preview = Preview.Builder()
                        .setTargetResolution(Size(1280, 720))
                        .build()
                        .also { it.setSurfaceProvider(previewView.surfaceProvider) }

                    val imageAnalysis = ImageAnalysis.Builder()
                        .setTargetResolution(Size(1280, 720))
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysisRef.set(imageAnalysis)
                    imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                        analyzeFrame(
                            imageProxy = imageProxy,
                            scanner = scanner,
                            vitalsScanner = vitalsScanner,
                            enabledRef = enabledRef,
                            glucoseOnlyRef = glucoseOnlyRef,
                            stopped = stopped,
                            lastFrameDoneAt = lastFrameDoneAt,
                            geometryRef = geometryRef,
                            lastFocusRequestAt = lastFocusRequestAt,
                            focusActionRef = focusActionRef,
                            cameraControlRef = cameraControlRef,
                            mainHandler = mainHandler,
                            onOcrFields = { fields -> currentOnOcrFields.value(fields) },
                            onResult = { result -> currentOnResult.value(result) },
                            onVitalsResult = { result -> currentOnVitals.value(result) }
                        )
                    }

                    try {
                        provider.unbindAll()
                        val camera = provider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            imageAnalysis
                        )
                        cameraControlRef.set(camera.cameraControl)
                        runCatching { camera.cameraControl.enableTorch(torchRef.get()) }
                        currentOnCameraReady.value(camera.cameraControl)
                        // Focus and expose on the guide frame itself, not the
                        // whole scene: a bright room next to a dim LCD used to
                        // wash the digits out. The action is kept and re-armed
                        // from the analyzer (see FOCUS_REFRESH_INTERVAL_MS) so
                        // the meter stays sharp for the whole scan.
                        previewView.post {
                            if (stopped.get()) return@post
                            val factory = previewView.meteringPointFactory
                            val frameWidth = geometryRef.get()?.frameWidthPx ?: previewView.width.toFloat()
                            val point = factory.createPoint(
                                previewView.width / 2f,
                                previewView.height / 2f,
                                (frameWidth / maxOf(previewView.width, 1)).coerceIn(0.1f, 1f)
                            )
                            val action = FocusMeteringAction.Builder(
                                point,
                                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                            )
                                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                .build()
                            focusActionRef.set(action)
                            lastFocusRequestAt.set(System.currentTimeMillis())
                            runCatching { camera.cameraControl.startFocusAndMetering(action) }
                        }
                    } catch (error: Exception) {
                        currentOnError.value(error)
                    }
                }, ContextCompat.getMainExecutor(ctx))
                previewView
            },
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { tap ->
                        requestFocusAt(
                            tap = tap,
                            previewView = previewViewRef.get(),
                            cameraControl = cameraControlRef.get(),
                            focusActionRef = focusActionRef,
                            lastFocusRequestAt = lastFocusRequestAt
                        )
                    }
                }
        )

        overlay(
            ScanFrameSpec(
                viewWidth = maxWidth,
                viewHeight = maxHeight,
                frameWidth = frameWidthDp,
                frameHeight = frameHeightDp
            )
        )
    }
}

/**
 * Xử lý đúng một frame của CameraX trên luồng analyzer. Luôn trả `ImageProxy` và
 * giải phóng bitmap, kể cả khi ném lỗi (kể cả OutOfMemoryError) - vì bất kỳ
 * ngoại lệ nào lọt ra khỏi analyzer đều làm CameraX dừng giao frame hoặc sập app.
 */
@OptIn(androidx.camera.core.ExperimentalGetImage::class)
private fun analyzeFrame(
    imageProxy: ImageProxy,
    scanner: GlucoseScanner,
    vitalsScanner: VitalsScanner?,
    enabledRef: AtomicBoolean,
    glucoseOnlyRef: AtomicBoolean,
    stopped: AtomicBoolean,
    lastFrameDoneAt: AtomicLong,
    geometryRef: AtomicReference<ScanGeometry?>,
    lastFocusRequestAt: AtomicLong,
    focusActionRef: AtomicReference<FocusMeteringAction?>,
    cameraControlRef: AtomicReference<CameraControl?>,
    mainHandler: Handler,
    onOcrFields: (MeterDisplayFields) -> Unit,
    onResult: (ScannedGlucoseResult) -> Unit,
    onVitalsResult: (ScannedVitalsResult) -> Unit
) {
    var bitmap: Bitmap? = null
    var analysed = false
    try {
        val now = System.currentTimeMillis()
        val geometry = geometryRef.get()
        val shouldAnalyze = enabledRef.get() && !stopped.get() && geometry != null &&
            now - lastFrameDoneAt.get() >= SCAN_ANALYSIS_INTERVAL_MS
        if (!shouldAnalyze || geometry == null) return
        analysed = true

        // Keep the guide frame in focus for the whole scan (CameraControl is thread-safe).
        val lastFocus = lastFocusRequestAt.get()
        if (now - lastFocus >= FOCUS_REFRESH_INTERVAL_MS &&
            lastFocusRequestAt.compareAndSet(lastFocus, now)
        ) {
            focusActionRef.get()?.let { action ->
                runCatching { cameraControlRef.get()?.startFocusAndMetering(action) }
            }
        }

        val rotation = imageProxy.imageInfo.rotationDegrees
        val frame = imageProxy.toBitmap()
        bitmap = frame
        // The pixels are copied: hand the camera buffer back right away so the
        // preview pipeline never waits on OCR.
        runCatching { imageProxy.close() }

        // Rotated frame dimensions, matching what is displayed.
        val upright = rotation == 90 || rotation == 270
        val roi = scanRoiForViewport(
            imageWidth = if (upright) frame.height else frame.width,
            imageHeight = if (upright) frame.width else frame.height,
            viewWidth = geometry.viewWidthPx.toInt(),
            viewHeight = geometry.viewHeightPx.toInt(),
            frameWidth = geometry.frameWidthPx,
            frameHeight = geometry.frameHeightPx
        )

        if (vitalsScanner != null) {
            vitalsScanner.process(
                fullBitmap = frame,
                rotationDegrees = rotation,
                roi = roi,
                onResult = { result ->
                    if (result != null) {
                        mainHandler.post { if (!stopped.get()) onVitalsResult(result) }
                    }
                },
                onError = { error ->
                    Log.w(SCAN_TAG, "Vitals frame skipped: ${error.message}")
                }
            )
            return
        }

        scanner.processHybrid(
            fullBitmap = frame,
            rotationDegrees = rotation,
            roi = roi,
            glucoseOnly = glucoseOnlyRef.get(),
            onResult = { result ->
                if (result != null) {
                    mainHandler.post { if (!stopped.get()) onResult(result) }
                }
            },
            onError = { error ->
                Log.w(SCAN_TAG, "Frame skipped: ${error.message}")
                mainHandler.post {
                    if (!stopped.get()) onOcrFields(MeterDisplayFields(diagnostic = "lỗi: ${error.message}"))
                }
            },
            onOcrFields = { fields ->
                mainHandler.post { if (!stopped.get()) onOcrFields(fields) }
            }
        )
    } catch (t: Throwable) {
        Log.w(SCAN_TAG, "Frame analysis failed", t)
        mainHandler.post {
            if (!stopped.get()) onOcrFields(MeterDisplayFields(diagnostic = "lỗi: ${t.javaClass.simpleName} ${t.message}"))
        }
    } finally {
        runCatching { imageProxy.close() }
        runCatching { bitmap?.let { if (!it.isRecycled) it.recycle() } }
        // Rest period counts from the *end* of a frame that was really analysed.
        // It must NOT be touched for frames skipped by the throttle: the camera
        // delivers ~30 frames/s, so refreshing the timestamp on every skipped frame
        // meant the 250 ms gap never elapsed and no frame was ever analysed.
        if (analysed) lastFrameDoneAt.set(System.currentTimeMillis())
    }
}

private const val SCAN_TAG = "GlucoseScan"

/**
 * Chạm vào màn hình để lấy nét đúng điểm người dùng chọn (tap-to-focus).
 * Hành động focus được lưu lại vào [focusActionRef] nên vòng lặp cấp lại
 * tiêu cự mỗi ~2.5 giây sẽ giữ nguyên điểm người dùng chạm thay vì nhảy về
 * giữa khung.
 */
private fun requestFocusAt(
    tap: Offset,
    previewView: PreviewView?,
    cameraControl: CameraControl?,
    focusActionRef: AtomicReference<FocusMeteringAction?>,
    lastFocusRequestAt: AtomicLong
) {
    if (previewView == null || cameraControl == null) return
    val action = runCatching {
        val point = previewView.meteringPointFactory.createPoint(tap.x, tap.y)
        FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        )
            .setAutoCancelDuration(TAP_FOCUS_AUTO_CANCEL_SECONDS, TimeUnit.SECONDS)
            .build()
    }.getOrNull() ?: return
    focusActionRef.set(action)
    lastFocusRequestAt.set(System.currentTimeMillis())
    runCatching { cameraControl.startFocusAndMetering(action) }
}

private const val TAP_FOCUS_AUTO_CANCEL_SECONDS = 6L

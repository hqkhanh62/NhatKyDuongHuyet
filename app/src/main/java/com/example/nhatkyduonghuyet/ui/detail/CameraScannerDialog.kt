package com.example.nhatkyduonghuyet.ui.detail

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.example.nhatkyduonghuyet.domain.scanner.AutoImportPipeline
import com.example.nhatkyduonghuyet.domain.scanner.FrameAccumulator
import com.example.nhatkyduonghuyet.domain.scanner.FrameOutcome
import com.example.nhatkyduonghuyet.domain.scanner.ScanMessages
import com.example.nhatkyduonghuyet.domain.scanner.FieldSource
import com.example.nhatkyduonghuyet.domain.scanner.GlucoseSession
import com.example.nhatkyduonghuyet.ml.GlucoseScanner
import com.example.nhatkyduonghuyet.ml.MeterDisplayFields
import com.example.nhatkyduonghuyet.ml.ScannedGlucoseResult
import com.example.nhatkyduonghuyet.ui.scanner.GlucoseCameraPreview
import com.example.nhatkyduonghuyet.ui.scanner.ScanAlignmentOverlay
import com.example.nhatkyduonghuyet.ui.scanner.ScanOverlayState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Scanning dialog opened from DayDetail.
 *
 * Nó dùng lại [GlucoseCameraPreview] và mở preview trên toàn bộ màn hình, đúng
 * như luồng quét từ Dashboard. Vì vậy ROI, dải quét, lấy nét và lượt quét chữ
 * nhỏ phủ toàn chiều cao đều có cùng kích thước vật lý ở cả hai điểm vào. Sau
 * khi AI khoá được chỉ số, banner hiện trên camera để người dùng xác nhận *trước
 * khi* số liệu được điền vào ô đang nhập.
 */
@Composable
fun CameraScannerDialog(
    scanner: GlucoseScanner,
    onDismiss: () -> Unit,
    onResult: (ScannedGlucoseResult) -> Unit
) {
    val context = LocalContext.current
    val hasDeliveredResult = remember { AtomicBoolean(false) }
    val accumulator = remember { FrameAccumulator() }

    var permissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var pendingResult by remember { mutableStateOf<ScannedGlucoseResult?>(null) }
    var liveFields by remember { mutableStateOf<MeterDisplayFields?>(null) }
    var liveValue by remember { mutableStateOf<String?>(null) }
    // Luôn đọc mã lỗi mới nhất qua ref, tránh closure cũ trong analyzer.
    val lastFields = remember { java.util.concurrent.atomic.AtomicReference<MeterDisplayFields?>(null) }
    var hits by remember { mutableStateOf(0) }
    var torchOn by remember { mutableStateOf(false) }
    var cameraControl by remember { mutableStateOf<androidx.camera.core.CameraControl?>(null) }
    var statusText by remember { mutableStateOf(ScanMessages.IDLE_HINT) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionGranted = granted
        if (!granted) statusText = "Cần cấp quyền camera để quét máy đo."
    }

    LaunchedEffect(Unit) {
        if (!permissionGranted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    LaunchedEffect(permissionGranted) {
        if (permissionGranted && pendingResult == null) {
            kotlinx.coroutines.delay(SCAN_FEEDBACK_TIMEOUT_MS)
            if (pendingResult == null) {
                statusText = ScanMessages.NO_RESULT_HELP
            }
        }
    }

    // Từ DayDetail chỉ lấy chỉ số đường huyết: ngày/giờ do bản ghi đang mở quyết định.
    val resolved = pendingResult?.let { result ->
        QuickReviewInfo(
            valueText = AutoImportPipeline.formatMmol(result.value),
            source = result.source,
            confidence = result.confidence
        )
    }

    // Vùng an toàn: lấy kích thước thanh hệ thống từ insets; nếu dialog không nhận được
    // insets (một số máy Samsung trả 0) thì dùng kích thước chuẩn của hệ thống để các nút
    // của app không bị đè lên thanh điều hướng (Quay lại / Home / Gần đây).
    val systemBarFallback = remember(context) { systemBarSizesDp(context) }
    val safeTop = maxOf(WindowInsets.statusBars.asPaddingValues().calculateTopPadding(), systemBarFallback.first)
    val safeBottom = maxOf(
        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
        systemBarFallback.second
    )

    // AlertDialog giới hạn phần text vào một khung ngắn. Điều đó làm ROI ở
    // DayDetail nhỏ hơn Dashboard và thanh quét chỉ chạy trong khung đó. Dialog
    // toàn màn hình giữ cùng viewport với ScannerScreen, nên hình học camera và
    // OCR được dùng hoàn toàn giống Dashboard.
    Dialog(
        onDismissRequest = onDismiss,
        // decorFitsSystemWindows = false: dialog toàn màn hình vẽ dưới thanh hệ thống và nhận
        // đúng kích thước thanh trạng thái/điều hướng (mặc định bị nuốt về 0).
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Black
        ) {
            if (!permissionGranted) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(statusText, color = Color.White)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = {
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    }) {
                        Text("Cấp quyền camera")
                    }
                }
            } else {
                Box(modifier = Modifier.fillMaxSize()) {
                    val review = pendingResult
                    GlucoseCameraPreview(
                            scanner = scanner,
                            modifier = Modifier.fillMaxSize(),
                            enabled = review == null,
                            torchEnabled = torchOn,
                            glucoseOnly = true,
                            onCameraReady = { cameraControl = it },
                            onError = { error ->
                                statusText = "Không thể mở camera: " +
                                    (error.localizedMessage ?: "lỗi không xác định")
                            },
                            onOcrFields = { fields ->
                                lastFields.set(fields)
                                liveFields = fields
                                if (!hasDeliveredResult.get()) {
                                    statusText = ScanMessages.hintFor(fields, glucoseOnly = true) ?: ScanMessages.LOCKING
                                }
                            },
                            overlay = { spec ->
                                ScanAlignmentOverlay(
                                    spec = spec,
                                    state = ScanOverlayState(
                                        locked = review != null,
                                        hits = hits,
                                        required = accumulator.requiredMatches,
                                        liveValue = review?.value?.let { AutoImportPipeline.formatMmol(it) } ?: liveValue,
                                        meterTime = null,
                                        meterDate = null,
                                        hint = null, // trạng thái hiện ở khung dưới, tránh chữ chồng lên nhau
                                        smallTextSweep = false
                                    )
                                )
                            },
                            onResult = { result ->
                                if (hasDeliveredResult.get()) return@GlucoseCameraPreview
                                // Cùng pipeline với Dashboard: Auto Clean -> bỏ phiếu;
                                // frame bị loại sẽ xoá phiếu cũ.
                                when (val outcome = accumulator.accept(result.value, lastFields.get()?.errorCode)) {
                                    is FrameOutcome.Nothing -> {
                                        hits = 0
                                        liveValue = null
                                        statusText = ScanMessages.rejectionMessage(outcome.reason, outcome.detail)
                                    }

                                    is FrameOutcome.Progress -> {
                                        hits = outcome.hits
                                        liveValue = AutoImportPipeline.formatMmol(outcome.liveValue)
                                        statusText = ScanMessages.LOCKING
                                    }

                                    is FrameOutcome.Locked -> {
                                        hasDeliveredResult.set(true)
                                        runCatching { cameraControl?.enableTorch(false) }
                                        hits = outcome.hits
                                        pendingResult = result.copy(value = outcome.stableValue)
                                    }
                                }
                            }
                    )

                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(top = safeTop)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = onDismiss) {
                            Text("HỦY", color = Color.White, maxLines = 1)
                        }
                        Text(
                            text = "Quét máy đo - AI OCR",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { torchOn = !torchOn }) {
                            Icon(
                                Icons.Default.FlashOn,
                                contentDescription = "Bật/tắt đèn",
                                tint = if (torchOn) Color.Yellow else Color.White
                            )
                        }
                    }

                    val info = resolved
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(bottom = safeBottom)
                            .padding(12.dp),
                        color = Color.Black.copy(alpha = 0.72f),
                        contentColor = Color.White,
                        shape = MaterialTheme.shapes.large
                    ) {
                        if (info != null) {
                            ScanQuickReviewBanner(
                                info = info,
                                onConfirm = {
                                    pendingResult?.let {
                                        // Chỉ trả chỉ số: bỏ ngày/giờ phòng khi còn sót lại.
                                        onResult(it.copy(date = null, time = null, fields = it.fields.copy(date = null, time = null)))
                                    }
                                },
                                onRescan = {
                                    accumulator.reset()
                                    hasDeliveredResult.set(false)
                                    hits = 0
                                    liveValue = null
                                    pendingResult = null
                                    statusText = ScanMessages.IDLE_HINT
                                }
                            )
                        } else {
                            // Cuộn được + giới hạn chiều cao: dòng chẩn đoán dài không
                            // đẩy chữ ra ngoài màn hình hẹp (A16 ~411dp).
                            Text(
                                text = statusText,
                                color = Color.White,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 96.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(12.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class QuickReviewInfo(
    val valueText: String,
    val source: String,
    val confidence: Float
)

/** Banner xác nhận nhanh trong đối thoại: chỉ hiện chỉ số đường huyết đã khoá. */
@Composable
private fun ScanQuickReviewBanner(
    info: QuickReviewInfo,
    onConfirm: () -> Unit,
    onRescan: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = info.valueText,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            Text(" mmol/L", fontSize = 13.sp, color = Color.Gray, maxLines = 1)
        }
        Text(
            text = info.source + (if (info.confidence >= 0.6f) " • tin cậy cao" else " • nên kiểm tra lại"),
            fontSize = 11.sp,
            color = Color.Gray,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = "Chỉ số sẽ được điền vào ô đang nhập; ngày/giờ giữ nguyên theo bản ghi.",
            fontSize = 12.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Button(
                onClick = onConfirm,
                modifier = Modifier.weight(1f),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 8.dp)
            ) {
                Text("ĐIỀN VÀO Ô", fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(
                onClick = onRescan,
                modifier = Modifier.weight(1f),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 8.dp)
            ) {
                Text("QUÉT LẠI", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private const val SCAN_FEEDBACK_TIMEOUT_MS = 8_000L

/** (chiều cao thanh trạng thái, chiều cao thanh điều hướng) theo dp, từ tài nguyên hệ thống. */
internal fun systemBarSizesDp(context: android.content.Context): Pair<androidx.compose.ui.unit.Dp, androidx.compose.ui.unit.Dp> {
    val res = context.resources
    fun dimenDp(name: String): androidx.compose.ui.unit.Dp {
        val id = res.getIdentifier(name, "dimen", "android")
        return if (id > 0) (res.getDimensionPixelSize(id) / res.displayMetrics.density).dp else 0.dp
    }
    // Điều hướng cử chỉ (navigation_mode == 2) dùng thanh mảnh hơn nhiều so với 3 nút.
    val gestureNav = runCatching {
        android.provider.Settings.Secure.getInt(context.contentResolver, "navigation_mode", 0) == 2
    }.getOrDefault(false)
    val navName = if (gestureNav) "navigation_bar_gesture_height" else "navigation_bar_height"
    return dimenDp("status_bar_height") to dimenDp(navName)
}

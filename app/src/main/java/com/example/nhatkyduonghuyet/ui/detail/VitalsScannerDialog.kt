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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.example.nhatkyduonghuyet.domain.vitals.VitalsFrameAccumulator
import com.example.nhatkyduonghuyet.domain.vitals.VitalsPolicy
import com.example.nhatkyduonghuyet.domain.vitals.VitalsReading
import com.example.nhatkyduonghuyet.ml.GlucoseScanner
import com.example.nhatkyduonghuyet.ml.VitalsScanner
import com.example.nhatkyduonghuyet.ui.scanner.GlucoseCameraPreview
import com.example.nhatkyduonghuyet.ui.scanner.ScanAlignmentOverlay
import com.example.nhatkyduonghuyet.ui.scanner.ScanOverlayState
import com.example.nhatkyduonghuyet.ui.scanner.VITALS_FRAME_ASPECT_RATIO
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Quét máy đo huyết áp từ DayDetail: toàn màn hình, cùng vùng an toàn với
 * [CameraScannerDialog]. Khoá được số thì hiện banner để người dùng xác nhận trước khi
 * điền cả ba ô (tâm thu, tâm trương, nhịp tim) của buổi đang mở.
 */
@Composable
fun VitalsScannerDialog(
    glucoseScanner: GlucoseScanner,
    vitalsScanner: VitalsScanner,
    onDismiss: () -> Unit,
    onResult: (VitalsReading, source: String) -> Unit
) {
    val context = LocalContext.current
    val delivered = remember { AtomicBoolean(false) }
    val accumulator = remember { VitalsFrameAccumulator() }
    var permissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var pending by remember { mutableStateOf<Pair<VitalsReading, String>?>(null) }
    var hits by remember { mutableStateOf(0) }
    var live by remember { mutableStateOf<String?>(null) }
    var torchOn by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Đưa màn hình LCD (SYS / DIA / PUL) vào khung và giữ yên.") }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionGranted = granted
        if (!granted) status = "Cần cấp quyền camera để quét máy đo."
    }
    LaunchedEffect(Unit) {
        if (!permissionGranted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    val fallback = remember(context) { systemBarSizesDp(context) }
    val safeTop = maxOf(WindowInsets.statusBars.asPaddingValues().calculateTopPadding(), fallback.first)
    val safeBottom = maxOf(WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(), fallback.second)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
            if (!permissionGranted) {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
                    Text(status, color = Color.White)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) { Text("Cấp quyền camera") }
                }
            } else {
                Box(Modifier.fillMaxSize()) {
                    val review = pending
                    GlucoseCameraPreview(
                        scanner = glucoseScanner,
                        modifier = Modifier.fillMaxSize(),
                        enabled = review == null,
                        torchEnabled = torchOn,
                        onCameraReady = {},
                        onError = { status = "Không thể mở camera: " + (it.localizedMessage ?: "lỗi không xác định") },
                        onOcrFields = {},
                        vitalsScanner = vitalsScanner,
                        frameAspectRatio = VITALS_FRAME_ASPECT_RATIO,
                        onVitalsResult = { result ->
                            if (delivered.get()) return@GlucoseCameraPreview
                            when (val outcome = accumulator.accept(result.sys, result.dia, result.pulse)) {
                                is VitalsFrameAccumulator.Outcome.Nothing -> {
                                    hits = 0
                                    live = null
                                    status = "Chưa đọc được số hợp lệ, giữ máy đo yên trong khung."
                                }
                                is VitalsFrameAccumulator.Outcome.Progress -> {
                                    hits = outcome.hits
                                    live = "${outcome.sys}/${outcome.dia}"
                                    status = "Đang xác nhận số đọc…"
                                }
                                is VitalsFrameAccumulator.Outcome.Locked -> {
                                    delivered.set(true)
                                    hits = accumulator.requiredMatches
                                    live = "${outcome.reading.sys}/${outcome.reading.dia}"
                                    pending = outcome.reading to result.source
                                }
                            }
                        },
                        overlay = { spec ->
                            ScanAlignmentOverlay(
                                spec = spec,
                                state = ScanOverlayState(
                                    locked = review != null,
                                    hits = hits,
                                    required = accumulator.requiredMatches,
                                    liveValue = live,
                                    unit = "mmHg"
                                )
                            )
                        },
                        onResult = {}
                    )

                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(top = safeTop)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = onDismiss) { Text("HỦY", color = Color.White, maxLines = 1) }
                        Text(
                            "Quét huyết áp - AI OCR",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { torchOn = !torchOn }) {
                            Icon(Icons.Default.FlashOn, "Bật/tắt đèn", tint = if (torchOn) Color.Yellow else Color.White)
                        }
                    }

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
                        val found = review
                        if (found != null) {
                            val (reading, _) = found
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    VitalsPolicy.format(reading.sys, reading.dia, reading.pulse),
                                    fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1
                                )
                                Text(
                                    VitalsPolicy.categorize(reading.sys, reading.dia).label +
                                        if (reading.pulse == null) " • chưa đọc được nhịp tim" else "",
                                    fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis
                                )
                                Text("Kiểm tra số trước khi điền; ngày/giờ giữ theo bản ghi đang mở.", fontSize = 12.sp, maxLines = 2)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { onResult(found.first, found.second) }, modifier = Modifier.weight(1f)) {
                                        Text("ĐIỀN VÀO Ô", fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            accumulator.reset()
                                            delivered.set(false)
                                            hits = 0
                                            live = null
                                            pending = null
                                            status = "Đưa màn hình LCD (SYS / DIA / PUL) vào khung và giữ yên."
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("QUÉT LẠI", fontSize = 13.sp, maxLines = 1) }
                                }
                            }
                        } else {
                            Text(status, color = Color.White, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.fillMaxWidth().padding(12.dp))
                        }
                    }
                }
            }
        }
    }
}

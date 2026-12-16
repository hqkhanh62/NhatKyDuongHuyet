package com.example.nhatkyduonghuyet.ui.scanner

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import com.example.nhatkyduonghuyet.domain.vitals.VitalsPolicy
import com.example.nhatkyduonghuyet.ml.GlucoseScanner

/** Khung xanh dựng đứng cho màn hình LCD của máy đo huyết áp (rộng/cao ≈ 0.8). */
const val VITALS_FRAME_ASPECT_RATIO = 0.8f

/** Quét máy đo huyết áp B.Well từ Dashboard bằng AI OCR; lưu vào cùng nhật ký với đường huyết. */
@Composable
fun VitalsScannerScreen(
    navController: NavController,
    glucoseScanner: GlucoseScanner,
    viewModel: VitalsScanViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsState()
    var torchOn by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var permissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> permissionGranted = granted }
    LaunchedEffect(Unit) {
        if (!permissionGranted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (!permissionGranted) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Cần cấp quyền Camera để quét máy đo huyết áp.", color = Color.White, fontWeight = FontWeight.Bold)
                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) { Text("Cấp quyền camera") }
            }
            return@Box
        }

        GlucoseCameraPreview(
            scanner = glucoseScanner,
            modifier = Modifier.fillMaxSize(),
            enabled = state.shouldAnalyze,
            torchEnabled = torchOn,
            onCameraReady = {},
            onError = { error ->
                Log.e("VitalsScanner", "Camera error", error)
                cameraError = error.localizedMessage ?: "Không mở được camera"
            },
            onOcrFields = {},
            vitalsScanner = viewModel.vitalsScanner,
            onVitalsResult = viewModel::onFrame,
            frameAspectRatio = VITALS_FRAME_ASPECT_RATIO,
            overlay = { spec -> ScanAlignmentOverlay(spec, state.overlay) },
            onResult = {}
        )

        Surface(
            modifier = Modifier.fillMaxWidth().statusBarsPadding(),
            color = Color.Black.copy(alpha = 0.55f)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { navController.popBackStack() }) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Quay lại", tint = Color.White)
                }
                Text(
                    "Quét huyết áp - AI OCR",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { torchOn = !torchOn }) {
                    Icon(
                        if (torchOn) Icons.Default.FlashOn else Icons.Default.FlashOff,
                        contentDescription = "Bật/tắt đèn",
                        tint = if (torchOn) Color.Yellow else Color.White
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(end = 6.dp)) {
                    Switch(checked = state.autoSave, onCheckedChange = viewModel::setAutoSave)
                    Text("Tự lưu", color = Color.White.copy(alpha = 0.75f), fontSize = 10.sp)
                }
            }
        }

        Column(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding()
        ) {
            cameraError?.let {
                Text("Lỗi camera: $it", color = Color(0xFFFF8A80), fontSize = 12.sp, modifier = Modifier.padding(20.dp, 6.dp))
            }
            when (val phase = state.phase) {
                is VitalsPhase.Review -> VitalsReviewBanner(
                    phase = phase,
                    onEdit = viewModel::editReview,
                    onConfirm = viewModel::confirm,
                    onRescan = viewModel::scanAnother,
                    modifier = Modifier.padding(12.dp)
                )

                is VitalsPhase.Saved -> VitalsSavedBanner(
                    phase = phase,
                    onUndo = viewModel::undo,
                    onScanAgain = viewModel::scanAnother,
                    onDone = { navController.popBackStack() },
                    modifier = Modifier.padding(12.dp)
                )

                VitalsPhase.Scanning -> Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "Đưa màn hình LCD (SYS / DIA / PUL) vào khung và giữ yên",
                        color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp, textAlign = TextAlign.Center
                    )
                    Text(
                        "Cách 15-20cm, tránh loá kính. Luôn kiểm tra lại số trước khi tin dùng.",
                        color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp, textAlign = TextAlign.Center
                    )
                    state.statusMessage?.let {
                        Text(it, color = Color.White, fontSize = 12.sp, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun VitalsReviewBanner(
    phase: VitalsPhase.Review,
    onEdit: (sys: String?, dia: String?, pulse: String?) -> Unit,
    onConfirm: () -> Unit,
    onRescan: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = Color.Black.copy(alpha = 0.8f), contentColor = Color.White) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Kiểm tra số đọc được (${phase.source})", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VitalsIntField("Tâm thu", phase.sys, { onEdit(it, null, null) }, Modifier.weight(1f))
                VitalsIntField("Tâm trương", phase.dia, { onEdit(null, it, null) }, Modifier.weight(1f))
                VitalsIntField("Nhịp tim", phase.pulse, { onEdit(null, null, it) }, Modifier.weight(1f))
            }
            phase.error?.let { Text(it, color = Color(0xFFFF8A80), fontSize = 12.sp) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = onConfirm, enabled = !phase.isSaving, modifier = Modifier.weight(1f)) { Text("LƯU", maxLines = 1) }
                OutlinedButton(onClick = onRescan, modifier = Modifier.weight(1f)) { Text("QUÉT LẠI", maxLines = 1) }
            }
        }
    }
}

@Composable
private fun VitalsIntField(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, maxLines = 1, fontSize = 11.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier
    )
}

@Composable
private fun VitalsSavedBanner(
    phase: VitalsPhase.Saved,
    onUndo: () -> Unit,
    onScanAgain: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    val reading = phase.reading
    val category = VitalsPolicy.categorize(reading.sys, reading.dia)
    Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = Color.Black.copy(alpha = 0.8f), contentColor = Color.White) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                if (phase.duplicate) "Đã có sẵn trong nhật ký" else "Đã lưu vào nhật ký (${phase.entry.date} • ${phase.entry.session})",
                fontWeight = FontWeight.Bold, fontSize = 13.sp
            )
            Text(VitalsPolicy.format(reading.sys, reading.dia, reading.pulse), fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text(category.label, fontSize = 13.sp, color = MaterialTheme.colorScheme.primaryContainer)
            reading.pulse?.let(VitalsPolicy::pulseNote)?.let { Text(it, fontSize = 12.sp) }
            if (reading.pulse == null) Text("Chưa đọc được nhịp tim - có thể nhập tay ở chi tiết ngày.", fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = onUndo, modifier = Modifier.weight(1f)) { Text("HOÀN TÁC", maxLines = 1, fontSize = 12.sp) }
                OutlinedButton(onClick = onScanAgain, modifier = Modifier.weight(1f)) { Text("QUÉT TIẾP", maxLines = 1, fontSize = 12.sp) }
                Button(onClick = onDone, modifier = Modifier.weight(1f)) { Text("XONG", maxLines = 1, fontSize = 12.sp) }
            }
        }
    }
}

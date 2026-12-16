package com.example.nhatkyduonghuyet.ui.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.nhatkyduonghuyet.data.local.entity.LogEntry
import com.example.nhatkyduonghuyet.domain.scanner.AutoImportPipeline
import com.example.nhatkyduonghuyet.domain.vitals.VitalField
import com.example.nhatkyduonghuyet.domain.vitals.VitalsImportPipeline
import com.example.nhatkyduonghuyet.domain.vitals.VitalsPolicy
import com.example.nhatkyduonghuyet.domain.vitals.VitalsReading
import com.example.nhatkyduonghuyet.domain.vitals.VitalsSpeechParser
import com.example.nhatkyduonghuyet.ml.GlucoseScanner
import com.example.nhatkyduonghuyet.ml.VitalsScanner
import com.example.nhatkyduonghuyet.ml.ScannedGlucoseResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionEntryCard(
    sessionName: String,
    logEntryState: MutableState<LogEntry>,
    scanner: GlucoseScanner,
    vitalsScanner: VitalsScanner,
    onSave: (LogEntry) -> Unit
) {
    var logEntry by logEntryState
    var cameraField by remember { mutableStateOf<String?>(null) }
    var statusHint by remember { mutableStateOf<String?>(null) }

    var bgBeforeText by remember(logEntry.id, logEntry.session) {
        mutableStateOf(logEntry.bgBefore?.toString() ?: "")
    }
    var bgAfterText by remember(logEntry.id, logEntry.session) {
        mutableStateOf(logEntry.bgAfter?.toString() ?: "")
    }

    var sysText by remember(logEntry.id, logEntry.session) { mutableStateOf(logEntry.bpSys?.toString() ?: "") }
    var diaText by remember(logEntry.id, logEntry.session) { mutableStateOf(logEntry.bpDia?.toString() ?: "") }
    var pulseText by remember(logEntry.id, logEntry.session) { mutableStateOf(logEntry.heartRate?.toString() ?: "") }
    var showVitalsCamera by remember { mutableStateOf(false) }

    /** Gõ bàn phím: chỉ giữ chữ số; chỉ ghi vào bản ghi khi nằm trong ngưỡng hợp lệ (Int). */
    fun typeVital(field: VitalField, raw: String) {
        val clean = VitalsPolicy.sanitizeTyped(raw)
        val value = VitalsPolicy.parseTyped(clean)?.takeIf { VitalsPolicy.isValid(field, it) }
        when (field) {
            VitalField.SYS -> { sysText = clean; logEntry = logEntry.copy(bpSys = value) }
            VitalField.DIA -> { diaText = clean; logEntry = logEntry.copy(bpDia = value) }
            VitalField.PULSE -> { pulseText = clean; logEntry = logEntry.copy(heartRate = value) }
        }
    }

    /** Điền từ camera/giọng nói; có thiếu nhịp tim thì giữ nhịp tim đang có. */
    fun applyVitals(reading: VitalsReading, note: String?) {
        var updated = logEntry.copy(
            bpSys = reading.sys,
            bpDia = reading.dia,
            heartRate = reading.pulse ?: logEntry.heartRate
        )
        if (updated.time.isNullOrBlank()) {
            updated = updated.copy(time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()))
        }
        if (note != null) updated = updated.copy(note = VitalsImportPipeline.appendNote(updated.note, note))
        sysText = reading.sys.toString()
        diaText = reading.dia.toString()
        updated.heartRate?.let { pulseText = it.toString() }
        logEntry = updated
        onSave(updated)
    }

    fun handleVitalVoice(field: VitalField, speech: String) {
        // Nói cả cụm ("huyết áp 124 trên 55 nhịp tim 105") thì điền một lần cả ba ô.
        val all = VitalsSpeechParser.parseAll(speech)
        if (all != null) {
            applyVitals(all, null)
            return
        }
        val value = VitalsSpeechParser.parseField(field, speech)
        if (value == null || !VitalsPolicy.isValid(field, value)) {
            statusHint = "Không nghe ra ${field.label.lowercase()} hợp lệ (${VitalsPolicy.range(field).first}-${VitalsPolicy.range(field).last})."
            return
        }
        typeVital(field, value.toString())
        onSave(logEntry)
    }

    fun handleVoiceResult(field: String, speech: String) {
        val currentTime = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        var updatedEntry = logEntry.copy()

        when (field) {
            "medType" -> updatedEntry = updatedEntry.copy(medType = speech, time = currentTime)
            "dose" -> updatedEntry = updatedEntry.copy(dose = speech, time = currentTime)
            "time" -> updatedEntry = updatedEntry.copy(time = speech)
            "bgBefore" -> {
                val value = speech.replace(",", ".")
                    .filter { it.isDigit() || it == '.' }
                    .toDoubleOrNull()
                if (value != null) {
                    updatedEntry = updatedEntry.copy(bgBefore = value)
                    bgBeforeText = value.toString()
                }
            }
            "bgAfter" -> {
                val value = speech.replace(",", ".")
                    .filter { it.isDigit() || it == '.' }
                    .toDoubleOrNull()
                if (value != null) {
                    updatedEntry = updatedEntry.copy(bgAfter = value)
                    bgAfterText = value.toString()
                }
            }
            "note" -> updatedEntry = updatedEntry.copy(note = speech)
        }

        logEntry = updatedEntry
        onSave(updatedEntry)
    }

    val sessionColor = when (sessionName) {
        "Sáng" -> Color(0xFF1976D2)
        "Trưa" -> Color(0xFFF57C00)
        "Chiều" -> Color(0xFF7B1FA2)
        "Tối" -> Color(0xFF388E3C)
        else -> MaterialTheme.colorScheme.primary
    }

    val cardBgColor = when (sessionName) {
        "Sáng" -> Color(0xFFE3F2FD)
        "Trưa" -> Color(0xFFFFF3E0)
        "Chiều" -> Color(0xFFF3E5F5)
        "Tối" -> Color(0xFFE8F5E9)
        else -> MaterialTheme.colorScheme.surfaceVariant
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(8.dp),
        colors = CardDefaults.cardColors(containerColor = cardBgColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = sessionName,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = sessionColor
            )
            Spacer(modifier = Modifier.height(12.dp))

            SmartInputTextField(
                value = logEntry.medType ?: "",
                onValueChange = { logEntry = logEntry.copy(medType = it.ifEmpty { null }) },
                label = "Loại insulin/thuốc",
                onVoiceResult = { handleVoiceResult("medType", it) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SmartInputTextField(
                    value = logEntry.dose ?: "",
                    onValueChange = { logEntry = logEntry.copy(dose = it.ifEmpty { null }) },
                    label = "Liều",
                    modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    onVoiceResult = { handleVoiceResult("dose", it) }
                )
                SmartInputTextField(
                    value = logEntry.time ?: "",
                    onValueChange = { logEntry = logEntry.copy(time = it.ifEmpty { null }) },
                    label = "Giờ",
                    modifier = Modifier.weight(1f),
                    onVoiceResult = { handleVoiceResult("time", it) }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            SmartInputTextField(
                value = bgBeforeText,
                onValueChange = { newValue ->
                    if (newValue.isEmpty()) {
                        bgBeforeText = ""
                        logEntry = logEntry.copy(bgBefore = null)
                    } else {
                        val normalized = newValue.replace(',', '.')
                        if (normalized.matches(Regex("""\d+(\.\d*)?"""))) {
                            bgBeforeText = newValue
                            logEntry = logEntry.copy(bgBefore = normalized.toDoubleOrNull())
                        }
                    }
                },
                label = "Đường huyết trước (mmol/L)",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                onVoiceResult = { handleVoiceResult("bgBefore", it) },
                onCameraClick = { cameraField = "bgBefore" }
            )

            Spacer(modifier = Modifier.height(8.dp))

            SmartInputTextField(
                value = bgAfterText,
                onValueChange = { newValue ->
                    if (newValue.isEmpty()) {
                        bgAfterText = ""
                        logEntry = logEntry.copy(bgAfter = null)
                    } else {
                        val normalized = newValue.replace(',', '.')
                        if (normalized.matches(Regex("""\d+(\.\d*)?"""))) {
                            bgAfterText = newValue
                            logEntry = logEntry.copy(bgAfter = normalized.toDoubleOrNull())
                        }
                    }
                },
                label = "Đường huyết sau (mmol/L)",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                onVoiceResult = { handleVoiceResult("bgAfter", it) },
                onCameraClick = { cameraField = "bgAfter" }
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Huyết áp & nhịp tim (số nguyên)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = sessionColor
            )
            Spacer(modifier = Modifier.height(4.dp))
            SmartInputTextField(
                value = sysText,
                onValueChange = { typeVital(VitalField.SYS, it) },
                label = "Tâm thu SYS (mmHg)",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                onVoiceResult = { handleVitalVoice(VitalField.SYS, it) },
                onCameraClick = { showVitalsCamera = true }
            )
            Spacer(modifier = Modifier.height(8.dp))
            SmartInputTextField(
                value = diaText,
                onValueChange = { typeVital(VitalField.DIA, it) },
                label = "Tâm trương DIA (mmHg)",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                onVoiceResult = { handleVitalVoice(VitalField.DIA, it) },
                onCameraClick = { showVitalsCamera = true }
            )
            Spacer(modifier = Modifier.height(8.dp))
            SmartInputTextField(
                value = pulseText,
                onValueChange = { typeVital(VitalField.PULSE, it) },
                label = "Nhịp tim PUL (lần/phút)",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                onVoiceResult = { handleVitalVoice(VitalField.PULSE, it) },
                onCameraClick = { showVitalsCamera = true }
            )
            val invalid = listOf(
                VitalField.SYS to sysText, VitalField.DIA to diaText, VitalField.PULSE to pulseText
            ).filter { (f, t) -> t.isNotEmpty() && !VitalsPolicy.isValid(f, t.toIntOrNull()) }
            if (invalid.isNotEmpty()) {
                Text(
                    text = invalid.joinToString("; ") { (f, _) ->
                        "${f.label}: ${VitalsPolicy.range(f).first}-${VitalsPolicy.range(f).last} (chưa lưu)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            val bs = logEntry.bpSys
            val bd = logEntry.bpDia
            if (bs != null && bd != null) {
                Text(
                    text = VitalsPolicy.categorize(bs, bd).label,
                    style = MaterialTheme.typography.bodySmall,
                    color = sessionColor
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            SmartInputTextField(
                value = logEntry.note ?: "",
                onValueChange = { logEntry = logEntry.copy(note = it.ifEmpty { null }) },
                label = "Ghi chú",
                onVoiceResult = { handleVoiceResult("note", it) }
            )

            Spacer(modifier = Modifier.height(16.dp))

                        Button(
                onClick = { onSave(logEntry) },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = sessionColor)
            ) {
                Text("LƯU DỮ LIỆU", fontWeight = FontWeight.Bold)
            }
        }
    }

    cameraField?.let { field ->
        CameraScannerDialog(
            scanner = scanner,
            onDismiss = { cameraField = null },
            onResult = { result ->
                // Auto Clean: chỉ nhận chỉ số trong ngưỡng an toàn 2.0 - 30.0.
                val stored = when (val cleaned = AutoImportPipeline.clean(result.value)) {
                    is AutoImportPipeline.CleanResult.Accepted -> AutoImportPipeline.toStoredMmol(cleaned.value)
                    is AutoImportPipeline.CleanResult.Rejected -> null
                }
                if (stored == null) {
                    statusHint = "Chỉ số quét không hợp lệ (ngoài ngưỡng 2.0-30.0 mmol/L)."
                } else {
                    var updatedEntry = when (field) {
                        "bgBefore" -> {
                            bgBeforeText = result.value.toInputText()
                            logEntry.copy(bgBefore = stored)
                        }
                        else -> {
                            bgAfterText = result.value.toInputText()
                            logEntry.copy(bgAfter = stored)
                        }
                    }
                    // DayDetail chỉ lấy chỉ số đường huyết; ngày/giờ trên màn hình máy đo bị bỏ qua.
                    // Bản ghi chưa có giờ thì dùng giờ điện thoại (bản ghi thiếu giờ bị
                    // biểu đồ/phiên theo giờ bỏ qua).
                    if (updatedEntry.time.isNullOrBlank()) {
                        updatedEntry = updatedEntry.copy(
                            time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                        )
                    }
                    updatedEntry = updatedEntry.copy(
                        note = appendScanNote(updatedEntry.note, result, field)
                    )
                    logEntry = updatedEntry
                    statusHint = "Đã điền ${result.value.toInputText()} mmol/L bằng AI Camera OCR."
                    onSave(updatedEntry)
                }
                cameraField = null
            }
        )
    }

    if (showVitalsCamera) {
        VitalsScannerDialog(
            glucoseScanner = scanner,
            vitalsScanner = vitalsScanner,
            onDismiss = { showVitalsCamera = false },
            onResult = { reading, source ->
                val label = if (source.contains("ML_KIT") && !source.contains("PIXEL")) "ML Kit" else "đọc điểm ảnh"
                applyVitals(reading, "AI Camera OCR (huyết áp, $label)")
                statusHint = "Đã điền ${VitalsPolicy.format(reading.sys, reading.dia, reading.pulse)} bằng AI Camera OCR."
                showVitalsCamera = false
            }
        )
    }

    statusHint?.let { hint ->
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFFE3F2FD))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { statusHint = null }) { Text("Ẩn") }
            }
        }
    }
}

/** Ghi nguồn gốc chỉ số vào ghi chú để phân biệt dữ liệu quét máy và dữ liệu gõ tay. */
private fun appendScanNote(
    existing: String?,
    result: ScannedGlucoseResult,
    field: String
): String {
    val source = if (result.source == "PIXEL") "đọc điểm ảnh" else "ML Kit"
    val tag = "AI Camera OCR ($source, ${if (field == "bgBefore") "trước ăn" else "sau ăn"})"
    val clean = existing?.trim().orEmpty()
    return when {
        clean.isEmpty() -> tag
        clean.contains(tag) -> clean
        else -> "$clean • $tag"
    }
}

private fun Float.toInputText(): String =
    String.format(Locale.US, "%.1f", this)

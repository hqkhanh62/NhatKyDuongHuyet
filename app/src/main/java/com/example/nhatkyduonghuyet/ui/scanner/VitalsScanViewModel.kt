package com.example.nhatkyduonghuyet.ui.scanner

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.nhatkyduonghuyet.data.local.entity.LogEntry
import com.example.nhatkyduonghuyet.domain.repository.LogRepository
import com.example.nhatkyduonghuyet.domain.scanner.AutoImportPipeline
import com.example.nhatkyduonghuyet.ml.ScannedVitalsResult
import com.example.nhatkyduonghuyet.ml.VitalsScanner
import com.example.nhatkyduonghuyet.domain.vitals.VitalsFrameAccumulator
import com.example.nhatkyduonghuyet.domain.vitals.VitalsImportPipeline
import com.example.nhatkyduonghuyet.domain.vitals.VitalsPolicy
import com.example.nhatkyduonghuyet.domain.vitals.VitalsReading
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

sealed interface VitalsPhase {
    data object Scanning : VitalsPhase

    /** Chờ người dùng kiểm tra/sửa ba ô số nguyên rồi bấm lưu. */
    data class Review(
        val sys: String,
        val dia: String,
        val pulse: String,
        val source: String,
        val error: String? = null,
        val isSaving: Boolean = false
    ) : VitalsPhase

    data class Saved(
        val entry: LogEntry,
        val reading: VitalsReading,
        val previous: LogEntry?,
        val duplicate: Boolean
    ) : VitalsPhase
}

data class VitalsScanState(
    val phase: VitalsPhase = VitalsPhase.Scanning,
    val overlay: ScanOverlayState = ScanOverlayState(required = 3, unit = "mmHg"),
    val autoSave: Boolean = true,
    val statusMessage: String? = null
) {
    val shouldAnalyze: Boolean get() = phase is VitalsPhase.Scanning
}

/**
 * Luồng quét huyết áp từ Dashboard: frame -> bỏ phiếu 3 frame -> (tự lưu hoặc kiểm tra) ->
 * Room. Cùng quy tắc (ngày, buổi) với đường huyết nên một buổi chỉ có một bản ghi.
 */
@HiltViewModel
class VitalsScanViewModel @Inject constructor(
    private val repository: LogRepository,
    val vitalsScanner: VitalsScanner
) : ViewModel() {

    private val accumulator = VitalsFrameAccumulator()

    private val _state = MutableStateFlow(VitalsScanState())
    val state: StateFlow<VitalsScanState> = _state.asStateFlow()

    fun setAutoSave(enabled: Boolean) = _state.update { it.copy(autoSave = enabled) }

    @Synchronized
    fun onFrame(result: ScannedVitalsResult) {
        if (!_state.value.shouldAnalyze) return
        when (val outcome = accumulator.accept(result.sys, result.dia, result.pulse)) {
            is VitalsFrameAccumulator.Outcome.Nothing -> _state.update {
                it.copy(
                    statusMessage = "Chưa đọc được số hợp lệ, giữ máy đo yên trong khung.",
                    overlay = it.overlay.copy(locked = false, hits = 0, liveValue = null)
                )
            }

            is VitalsFrameAccumulator.Outcome.Progress -> _state.update {
                it.copy(
                    statusMessage = "Đang xác nhận số đọc…",
                    overlay = it.overlay.copy(
                        locked = false,
                        hits = outcome.hits,
                        required = outcome.required,
                        liveValue = "${outcome.sys}/${outcome.dia}"
                    )
                )
            }

            is VitalsFrameAccumulator.Outcome.Locked -> lock(outcome.reading, result.source)
        }
    }

    private fun lock(reading: VitalsReading, source: String) {
        _state.update {
            it.copy(
                overlay = it.overlay.copy(
                    locked = true,
                    hits = accumulator.requiredMatches,
                    liveValue = "${reading.sys}/${reading.dia}"
                ),
                statusMessage = null
            )
        }
        if (_state.value.autoSave) {
            viewModelScope.launch { persist(reading, source) }
        } else {
            _state.update {
                it.copy(
                    phase = VitalsPhase.Review(
                        sys = reading.sys.toString(),
                        dia = reading.dia.toString(),
                        pulse = reading.pulse?.toString().orEmpty(),
                        source = source
                    )
                )
            }
        }
    }

    fun editReview(sys: String? = null, dia: String? = null, pulse: String? = null) {
        _state.update { state ->
            val review = state.phase as? VitalsPhase.Review ?: return@update state
            state.copy(
                phase = review.copy(
                    sys = sys?.let(VitalsPolicy::sanitizeTyped) ?: review.sys,
                    dia = dia?.let(VitalsPolicy::sanitizeTyped) ?: review.dia,
                    pulse = pulse?.let(VitalsPolicy::sanitizeTyped) ?: review.pulse,
                    error = null
                )
            )
        }
    }

    fun confirm() {
        val review = _state.value.phase as? VitalsPhase.Review ?: return
        if (review.isSaving) return
        val reading = VitalsPolicy.reading(
            VitalsPolicy.parseTyped(review.sys),
            VitalsPolicy.parseTyped(review.dia),
            VitalsPolicy.parseTyped(review.pulse)
        )
        if (reading == null) {
            _state.update {
                it.copy(
                    phase = review.copy(
                        error = "Tâm thu ${VitalsPolicy.MIN_SYS}-${VitalsPolicy.MAX_SYS}, " +
                            "tâm trương ${VitalsPolicy.MIN_DIA}-${VitalsPolicy.MAX_DIA} và tâm thu phải lớn hơn tâm trương."
                    )
                )
            }
            return
        }
        _state.update { it.copy(phase = review.copy(isSaving = true, error = null)) }
        viewModelScope.launch { persist(reading, review.source + "+EDIT") }
    }

    private suspend fun persist(reading: VitalsReading, source: String) {
        try {
            val now = Date()
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)
            val time = SimpleDateFormat("HH:mm", Locale.US).format(now)
            val entries = repository.getAllLogs().first()
            when (val plan = VitalsImportPipeline.plan(reading, date, time, source, entries)) {
                is VitalsImportPipeline.Plan.Duplicate -> finishSaved(plan.existing, reading, null, duplicate = true)
                is VitalsImportPipeline.Plan.Insert -> {
                    repository.insertLog(plan.entry)
                    // Bản ghi mới chưa có id thật: đọc lại để Hoàn tác xoá đúng dòng.
                    val saved = AutoImportPipeline.findSessionEntry(
                        repository.getAllLogs().first(),
                        plan.entry.date,
                        VitalsImportPipeline.sessionFor(plan.entry.time)
                    ) ?: plan.entry
                    finishSaved(saved, reading, null, duplicate = false)
                }
                is VitalsImportPipeline.Plan.Update -> {
                    repository.insertLog(plan.entry)
                    finishSaved(plan.entry, reading, plan.previous, duplicate = false)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e("VitalsScan", "Không lưu được huyết áp", e)
            accumulator.reset()
            _state.update {
                it.copy(
                    phase = VitalsPhase.Scanning,
                    overlay = it.overlay.copy(locked = false, hits = 0, liveValue = null),
                    statusMessage = "Không lưu được: ${e.message ?: e.javaClass.simpleName}. Thử quét lại."
                )
            }
        }
    }

    private fun finishSaved(entry: LogEntry, reading: VitalsReading, previous: LogEntry?, duplicate: Boolean) {
        _state.update {
            it.copy(phase = VitalsPhase.Saved(entry, reading, previous, duplicate), statusMessage = null)
        }
    }

    fun undo() {
        val saved = _state.value.phase as? VitalsPhase.Saved ?: return
        if (saved.duplicate) {
            scanAnother()
            return
        }
        viewModelScope.launch {
            try {
                if (saved.previous == null) repository.deleteLog(saved.entry) else repository.insertLog(saved.previous)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e("VitalsScan", "Hoàn tác thất bại", e)
            }
            scanAnother()
        }
    }

    fun scanAnother() {
        accumulator.reset()
        _state.update {
            it.copy(
                phase = VitalsPhase.Scanning,
                overlay = it.overlay.copy(locked = false, hits = 0, liveValue = null),
                statusMessage = null
            )
        }
    }
}

/** Chỉ để màn DayDetail lấy [VitalsScanner] (singleton) qua Hilt. */
@HiltViewModel
class VitalsScannerHolder @Inject constructor(val scanner: VitalsScanner) : ViewModel()

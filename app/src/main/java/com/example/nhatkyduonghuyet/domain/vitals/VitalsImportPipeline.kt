package com.example.nhatkyduonghuyet.domain.vitals

import com.example.nhatkyduonghuyet.data.local.entity.LogEntry
import com.example.nhatkyduonghuyet.domain.scanner.AutoImportPipeline
import com.example.nhatkyduonghuyet.domain.scanner.GlucoseSession

/**
 * Quyết định ghi một lần đo huyết áp vào nhật ký, cùng quy tắc với đường huyết:
 * buổi suy ra từ giờ đo, bản ghi (ngày, buổi) đã có thì cập nhật chứ không tạo trùng.
 */
object VitalsImportPipeline {

    sealed interface Plan {
        data class Insert(val entry: LogEntry) : Plan
        data class Update(val entry: LogEntry, val previous: LogEntry) : Plan
        /** Bản ghi đã có đúng các giá trị này. */
        data class Duplicate(val existing: LogEntry) : Plan
    }

    fun sessionFor(time: String?): GlucoseSession = GlucoseSession.fromTime(time) ?: GlucoseSession.MORNING

    fun plan(
        reading: VitalsReading,
        date: String,
        time: String,
        source: String,
        existingEntries: List<LogEntry>
    ): Plan {
        val session = sessionFor(time)
        val existing = AutoImportPipeline.findSessionEntry(existingEntries, date, session)
        if (existing != null &&
            existing.bpSys == reading.sys && existing.bpDia == reading.dia &&
            (reading.pulse == null || existing.heartRate == reading.pulse)
        ) {
            return Plan.Duplicate(existing)
        }
        val base = existing ?: LogEntry(date = date, session = session.label)
        val updated = base.copy(
            bpSys = reading.sys,
            bpDia = reading.dia,
            // Không xoá nhịp tim đã có chỉ vì frame này không đọc được.
            heartRate = reading.pulse ?: base.heartRate,
            time = base.time?.takeIf { it.isNotBlank() } ?: time,
            note = appendNote(base.note, "AI Camera OCR (huyết áp, $source)")
        )
        return if (existing == null) Plan.Insert(updated) else Plan.Update(updated, existing)
    }

    fun appendNote(existing: String?, tag: String): String {
        val clean = existing?.trim().orEmpty()
        return when {
            clean.isEmpty() -> tag
            clean.contains(tag) -> clean
            else -> "$clean • $tag"
        }
    }
}

package com.example.nhatkyduonghuyet.domain.scanner

import com.example.nhatkyduonghuyet.ml.MeterDisplayFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanMessagesTest {
    @Test
    fun `no glucose appends diagnostic line`() {
        val hint = ScanMessages.hintFor(MeterDisplayFields(diagnostic = "px=null"))!!
        assertTrue(hint.startsWith("Chưa thấy chỉ số"))
        assertTrue(hint.endsWith("[px=null]"))
    }

    @Test
    fun `meter error code wins`() {
        assertEquals("Máy đo đang báo lỗi E-3", ScanMessages.hintFor(MeterDisplayFields(errorCode = "E-3")))
    }

    @Test
    fun `rejection messages are non empty`() {
        AutoImportPipeline.RejectReason.values().forEach {
            assertTrue(ScanMessages.rejectionMessage(it, "1.0").isNotBlank())
        }
    }

    @Test
    fun `glucose only mode never asks for date or time`() {
        val fields = MeterDisplayFields(glucose = com.example.nhatkyduonghuyet.ml.GlucoseReading(5.9f, 1f, true, true, true))
        assertNull(ScanMessages.hintFor(fields, glucoseOnly = true))
    }
}

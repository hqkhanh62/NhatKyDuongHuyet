package com.example.nhatkyduonghuyet.domain.vitals

import com.example.nhatkyduonghuyet.ml.VitalsOcrLine
import com.example.nhatkyduonghuyet.ml.VitalsTextParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VitalsTest {
    @Test fun policyRanges() {
        assertEquals(VitalsReading(124, 55, 105), VitalsPolicy.reading(124, 55, 105))
        assertNull(VitalsPolicy.reading(55, 124, 80))      // tâm thu phải > tâm trương
        assertNull(VitalsPolicy.reading(300, 80, 70))
        assertEquals(null, VitalsPolicy.reading(120, 80, 10)?.pulse) // nhịp ngoài ngưỡng bị bỏ
    }

    @Test fun typedInputIsIntegerOnly() {
        assertEquals("124", VitalsPolicy.sanitizeTyped("1a2.4"))
        assertEquals("123", VitalsPolicy.sanitizeTyped("12345"))
        assertNull(VitalsPolicy.parseTyped(""))
    }

    @Test fun categories() {
        assertEquals(VitalsPolicy.Category.NORMAL, VitalsPolicy.categorize(115, 75))
        assertEquals(VitalsPolicy.Category.STAGE_2, VitalsPolicy.categorize(150, 85))
        assertEquals(VitalsPolicy.Category.CRISIS, VitalsPolicy.categorize(185, 100))
        assertEquals(VitalsPolicy.Category.LOW, VitalsPolicy.categorize(124, 55))
    }

    @Test fun speechDigits() {
        assertEquals(124, VitalsSpeechParser.parseField(VitalField.SYS, "124"))
        assertEquals(55, VitalsSpeechParser.parseField(VitalField.DIA, "năm mươi lăm"))
        assertNull(VitalsSpeechParser.parseField(VitalField.SYS, "20"))
    }

    @Test fun speechWords() {
        assertEquals(listOf(124), VitalsSpeechParser.numbers("một trăm hai mươi tư"))
        assertEquals(listOf(105), VitalsSpeechParser.numbers("một trăm linh năm"))
        assertEquals(listOf(105), VitalsSpeechParser.numbers("một trăm lẻ năm"))
        assertEquals(listOf(115), VitalsSpeechParser.numbers("một trăm mười lăm"))
        assertEquals(listOf(90), VitalsSpeechParser.numbers("chín mươi"))
        assertEquals(listOf(121), VitalsSpeechParser.numbers("một trăm hai mươi mốt"))
        assertEquals(listOf(124, 55), VitalsSpeechParser.numbers("một trăm hai mươi tư năm mươi lăm"))
        assertEquals(124, VitalsSpeechParser.parseField(VitalField.SYS, "một hai bốn"))
    }

    @Test fun speechWholeSet() {
        assertEquals(VitalsReading(124, 55, 105), VitalsSpeechParser.parseAll("huyết áp 124 trên 55 nhịp tim 105"))
        assertEquals(VitalsReading(124, 55, 105), VitalsSpeechParser.parseAll("124 55 105"))
        assertEquals(VitalsReading(130, 85, null), VitalsSpeechParser.parseAll("huyết áp một trăm ba mươi trên tám mươi lăm"))
        assertEquals(VitalsReading(120, 80, 72), VitalsSpeechParser.parseAll("120/80 mạch 72"))
        assertNull(VitalsSpeechParser.parseAll("xin chào"))
    }

    @Test fun ocrTextOrderedByPosition() {
        val lines = listOf(
            VitalsOcrLine("105", 700f), VitalsOcrLine("SYS", 100f), VitalsOcrLine("124", 150f),
            VitalsOcrLine("55", 400f), VitalsOcrLine("mmHg", 200f)
        )
        val r = VitalsTextParser.extract(lines)!!
        assertEquals(Triple(124, 55, 105), Triple(r.sys, r.dia, r.pulse))
    }

    @Test fun ocrTextRejectsImplausible() {
        assertNull(VitalsTextParser.extract(listOf(VitalsOcrLine("55", 1f), VitalsOcrLine("124", 2f))))
        assertNull(VitalsTextParser.extract(listOf(VitalsOcrLine("7", 1f))))
        val lk = VitalsTextParser.extract(listOf(VitalsOcrLine("12S", 1f), VitalsOcrLine("5O", 2f)))!!
        assertEquals(125 to 50, lk.sys to lk.dia)
    }
}

class VitalsPipelineTest {
    private fun acc(vararg r: Triple<Int, Int, Int?>): VitalsFrameAccumulator.Outcome {
        val a = VitalsFrameAccumulator(3)
        var last: VitalsFrameAccumulator.Outcome = VitalsFrameAccumulator.Outcome.Nothing
        r.forEach { last = a.accept(it.first, it.second, it.third) }
        return last
    }

    @Test fun locksAfterThreeIdenticalFrames() {
        val o = acc(Triple(124, 55, 105), Triple(124, 55, 105), Triple(124, 55, 105))
        assertEquals(VitalsReading(124, 55, 105), (o as VitalsFrameAccumulator.Outcome.Locked).reading)
    }

    @Test fun misreadFrameResetsVotes() {
        val o = acc(Triple(124, 55, 105), Triple(124, 56, 105), Triple(124, 55, 105))
        assert(o is VitalsFrameAccumulator.Outcome.Progress) { o.toString() }
    }

    @Test fun unstablePulseIsDropped() {
        val o = acc(Triple(124, 55, 105), Triple(124, 55, 75), Triple(124, 55, 85)) as VitalsFrameAccumulator.Outcome.Locked
        assertEquals(124 to 55, o.reading.sys to o.reading.dia)
        assertNull(o.reading.pulse)
    }

    @Test fun majorityPulseIsKept() {
        val o = acc(Triple(124, 55, 105), Triple(124, 55, null), Triple(124, 55, 105)) as VitalsFrameAccumulator.Outcome.Locked
        assertEquals(105, o.reading.pulse)
    }

    @Test fun implausibleFrameGivesNothing() {
        assert(acc(Triple(50, 80, 70)) is VitalsFrameAccumulator.Outcome.Nothing)
    }

    private val reading = VitalsReading(124, 55, 105)

    @Test fun insertsNewEntryInTheRightSession() {
        val p = VitalsImportPipeline.plan(reading, "2026-12-15", "15:06", "PIXEL", emptyList())
        val e = (p as VitalsImportPipeline.Plan.Insert).entry
        assertEquals("Chiều", e.session)
        assertEquals(Triple(124, 55, 105), Triple(e.bpSys, e.bpDia, e.heartRate))
        assertEquals("15:06", e.time)
    }

    @Test fun updatesExistingEntryKeepingGlucoseAndTime() {
        val old = com.example.nhatkyduonghuyet.data.local.entity.LogEntry(
            id = 7, date = "2026-12-15", session = "Chiều", time = "14:30", bgBefore = 6.1, heartRate = 80
        )
        val p = VitalsImportPipeline.plan(VitalsReading(130, 85, null), "2026-12-15", "15:06", "ML_KIT", listOf(old))
        val u = p as VitalsImportPipeline.Plan.Update
        assertEquals(7L, u.entry.id)
        assertEquals(6.1, u.entry.bgBefore!!, 0.0)
        assertEquals("14:30", u.entry.time)
        assertEquals(80, u.entry.heartRate) // không xoá nhịp tim cũ
        assertEquals(130, u.entry.bpSys)
    }

    @Test fun sameValuesAreDuplicate() {
        val old = com.example.nhatkyduonghuyet.data.local.entity.LogEntry(
            id = 1, date = "2026-12-15", session = "Chiều", bpSys = 124, bpDia = 55, heartRate = 105
        )
        assert(VitalsImportPipeline.plan(reading, "2026-12-15", "16:00", "PIXEL", listOf(old)) is VitalsImportPipeline.Plan.Duplicate)
    }
}

package com.example.nhatkyduonghuyet.domain.medication

import org.junit.Assert.assertEquals
import org.junit.Test

class MedicationScheduleParserTest {

    @Test
    fun parsesSingleVietnameseSessions() {
        assertEquals(listOf("MORNING"), MedicationScheduleParser.parsePrescribedSessions("Sáng 1/2 v"))
        assertEquals(listOf("NOON"), MedicationScheduleParser.parsePrescribedSessions("Trưa 1 v"))
        assertEquals(listOf("AFTERNOON"), MedicationScheduleParser.parsePrescribedSessions("Chiều 1 v"))
        assertEquals(listOf("EVENING"), MedicationScheduleParser.parsePrescribedSessions("Tối 1 v"))
        assertEquals(listOf("BEDTIME"), MedicationScheduleParser.parsePrescribedSessions("Trước khi ngủ 1 v"))
        assertEquals(listOf("BEDTIME"), MedicationScheduleParser.parsePrescribedSessions("Ngủ 1 v"))
    }

    @Test
    fun parsesMultipleSessionsInPrescriptionOrder() {
        assertEquals(
            listOf("NOON", "AFTERNOON"),
            MedicationScheduleParser.parsePrescribedSessions("Trưa 6 đơn vị; chiều 8 đơn vị")
        )
        assertEquals(
            listOf("NOON", "AFTERNOON"),
            MedicationScheduleParser.parsePrescribedSessions("Trưa 1 v; chiều 1 v")
        )
        assertEquals(
            listOf("MORNING", "EVENING"),
            MedicationScheduleParser.parsePrescribedSessions("Tối 1v, sáng 1v")
        )
        assertEquals(
            listOf("MORNING", "NOON", "AFTERNOON", "EVENING", "BEDTIME"),
            MedicationScheduleParser.parsePrescribedSessions("Sáng, trưa, chiều, tối, ngủ")
        )
    }

    @Test
    fun supportsUnaccentedAndMixedCaseInstructions() {
        assertEquals(
            listOf("MORNING", "AFTERNOON"),
            MedicationScheduleParser.parsePrescribedSessions("SANG 1 v; chieu 1 v")
        )
        assertEquals(
            listOf("BEDTIME"),
            MedicationScheduleParser.parsePrescribedSessions("truoc khi di ngu 1v")
        )
    }

    @Test
    fun avoidsFalsePositivesForVietnameseWords() {
        assertEquals(emptyList<String>(), MedicationScheduleParser.parsePrescribedSessions(""))
        assertEquals(emptyList<String>(), MedicationScheduleParser.parsePrescribedSessions(null))
        assertEquals(emptyList<String>(), MedicationScheduleParser.parsePrescribedSessions("Uống 2 lần/ngày"))
        assertEquals(emptyList<String>(), MedicationScheduleParser.parsePrescribedSessions("Từ 6 tới 8 đơn vị"))
        assertEquals(
            listOf("BEDTIME"),
            MedicationScheduleParser.parsePrescribedSessions("Tối trước khi ngủ 1 v")
        )
        assertEquals(
            listOf("EVENING", "BEDTIME"),
            MedicationScheduleParser.parsePrescribedSessions("Tối 1 v; trước khi ngủ 1 v")
        )
    }
}

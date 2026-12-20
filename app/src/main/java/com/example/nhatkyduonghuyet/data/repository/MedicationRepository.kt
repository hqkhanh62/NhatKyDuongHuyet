package com.example.nhatkyduonghuyet.data.repository

import android.content.Context
import com.example.nhatkyduonghuyet.data.local.dao.MedicationDao
import com.example.nhatkyduonghuyet.data.local.entity.Medication
import com.example.nhatkyduonghuyet.data.local.entity.MedicationLog
import com.example.nhatkyduonghuyet.domain.medication.MedicationScheduleParser
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MedicationRepository @Inject constructor(
    private val medicationDao: MedicationDao,
    @ApplicationContext private val context: Context
) {
    private companion object {
        const val PREFS_NAME = "medication_daily_defaults"
        const val KEY_DATE = "date"
        const val KEY_INITIALIZED = "initialized_keys"
    }

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val defaultsMutex = Mutex()

    private fun todayDate(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    fun getAllMedications(): Flow<List<Medication>> = medicationDao.getAllMedications()

    suspend fun insertMedication(medication: Medication) = medicationDao.insertMedication(medication)

    /**
     * Tự động đánh dấu tick mặc định cho các buổi được chỉ định ở cột "Liều dùng" trong ngày hôm nay.
     *
     * Mỗi cặp (thuốc, buổi) chỉ tự khởi tạo một lần mỗi ngày để khi người dùng chủ động bỏ tick
     * thì lựa chọn đó được giữ nguyên và không bị tự tick lại.
     */
    suspend fun ensureDailyDefaultsForToday(medications: List<Medication>) {
        if (medications.isEmpty()) return
        withContext(Dispatchers.IO) {
            defaultsMutex.withLock {
                val dateStr = todayDate()
                val savedDate = prefs.getString(KEY_DATE, null)
                val initialized = if (savedDate == dateStr) {
                    prefs.getStringSet(KEY_INITIALIZED, emptySet()).orEmpty().toMutableSet()
                } else {
                    mutableSetOf()
                }
                var changed = savedDate != dateStr

                for (medication in medications) {
                    val prescribed = MedicationScheduleParser.parsePrescribedSessions(medication.instruction)
                    val pending = prescribed.filter { "${medication.id}:$it" !in initialized }
                    if (pending.isEmpty()) continue

                    val existingSessions = medicationDao.getLogsForDateOnce(medication.id, dateStr)
                        .map { it.session }
                        .toSet()

                    for (session in pending) {
                        if (session !in existingSessions) {
                            medicationDao.upsertLog(
                                MedicationLog(
                                    medicationId = medication.id,
                                    medicationNameSnapshot = medication.name,
                                    dosageSnapshot = medication.dosage,
                                    timestamp = System.currentTimeMillis(),
                                    date = dateStr,
                                    session = session
                                )
                            )
                        }
                        initialized.add("${medication.id}:$session")
                        changed = true
                    }
                }

                if (changed) {
                    prefs.edit()
                        .putString(KEY_DATE, dateStr)
                        .putStringSet(KEY_INITIALIZED, initialized)
                        .apply()
                }
            }
        }
    }

    suspend fun logMedication(medication: Medication, session: String, taken: Boolean) {
        val dateStr = todayDate()

        defaultsMutex.withLock {
            val savedDate = prefs.getString(KEY_DATE, null)
            val initialized = if (savedDate == dateStr) {
                prefs.getStringSet(KEY_INITIALIZED, emptySet()).orEmpty().toMutableSet()
            } else {
                mutableSetOf()
            }
            if (initialized.add("${medication.id}:$session") || savedDate != dateStr) {
                prefs.edit()
                    .putString(KEY_DATE, dateStr)
                    .putStringSet(KEY_INITIALIZED, initialized)
                    .apply()
            }
        }

        if (taken) {
            medicationDao.upsertLog(
                MedicationLog(
                    medicationId = medication.id,
                    medicationNameSnapshot = medication.name,
                    dosageSnapshot = medication.dosage,
                    timestamp = System.currentTimeMillis(),
                    date = dateStr,
                    session = session
                )
            )
        } else {
            medicationDao.deleteLog(medication.id, session, dateStr)
        }
    }

    fun getCountSince(medicationId: Long, startTime: Long): Flow<Int> =
        medicationDao.getCountSince(medicationId, startTime)

    fun getLogsForToday(medicationId: Long): Flow<List<MedicationLog>> =
        medicationDao.getLogsForDate(medicationId, todayDate())

    suspend fun replaceMedications(medications: List<Medication>) {
        // Transactional replace to avoid inconsistent state (P1-MED-01)
        medicationDao.replaceAllMedications(medications)
        defaultsMutex.withLock {
            prefs.edit().remove(KEY_DATE).remove(KEY_INITIALIZED).apply()
        }
    }
}

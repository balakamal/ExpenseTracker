package com.innovatex.spendwell.features.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.innovatex.spendwell.data.preferences.UserPreferencesRepository
import com.innovatex.spendwell.data.seeder.SampleFinancialDataSeeder
import com.innovatex.spendwell.database.SpendwellDatabase
import com.innovatex.spendwell.transactionengine.LedgerAuditScheduler
import com.innovatex.spendwell.transactionengine.LedgerAuditWorker
import com.innovatex.spendwell.transactionengine.LedgerDeduplicationAuditor
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val userPreferencesRepository: UserPreferencesRepository,
    private val database: SpendwellDatabase,
    private val ledgerDeduplicationAuditor: LedgerDeduplicationAuditor,
    @ApplicationContext private val context: Context
) : ViewModel() {

    val cycleStartDay: StateFlow<Int> = userPreferencesRepository.cycleStartDay
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 1)

    val isPrivateMode: StateFlow<Boolean> = userPreferencesRepository.isPrivateMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val isModelDownloaded: StateFlow<Boolean> = userPreferencesRepository.isModelDownloaded
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val userName: StateFlow<String> = userPreferencesRepository.userName
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    val themeMode: StateFlow<String> = userPreferencesRepository.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "SYSTEM")

    val aiEngineMode: StateFlow<String> = userPreferencesRepository.aiEngineMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "AUTO")

    val auditScheduleEnabled: StateFlow<Boolean> = userPreferencesRepository.auditScheduleEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val auditHour: StateFlow<Int> = userPreferencesRepository.auditHour
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 2)

    private val _isAuditRunning = MutableStateFlow(false)
    val isAuditRunning: StateFlow<Boolean> = _isAuditRunning.asStateFlow()

    private val _lastAuditSummary = MutableStateFlow<String?>(null)
    val lastAuditSummary: StateFlow<String?> = _lastAuditSummary.asStateFlow()

    fun setAuditSchedule(enabled: Boolean, hour: Int = auditHour.value) {
        viewModelScope.launch {
            userPreferencesRepository.setAuditScheduleEnabled(enabled)
            userPreferencesRepository.setAuditHour(hour)
            LedgerAuditScheduler.scheduleOrCancel(context, enabled, hour)
        }
    }

    fun runAuditNow() {
        if (_isAuditRunning.value) return
        viewModelScope.launch {
            _isAuditRunning.value = true
            _lastAuditSummary.value = "Running background audit (see notification)..."
            try {
                val workId = LedgerAuditScheduler.enqueueImmediateAudit(context, lookbackDays = 30)
                WorkManager.getInstance(context)
                    .getWorkInfoByIdFlow(workId)
                    .collect { info ->
                        if (info == null) return@collect
                        when (info.state) {
                            WorkInfo.State.SUCCEEDED -> {
                                val scanned = info.outputData.getInt(LedgerAuditWorker.KEY_SCANNED_COUNT, 0)
                                val dupes = info.outputData.getInt(LedgerAuditWorker.KEY_DUPLICATES_FLAGGED, 0)
                                val reclass = info.outputData.getInt(LedgerAuditWorker.KEY_RECLASSIFIED, 0)
                                val usedLlm = info.outputData.getBoolean(LedgerAuditWorker.KEY_USED_LLM, false)
                                val engineLabel = if (usedLlm) "Regex + Gemma 2B" else "Regex"
                                _lastAuditSummary.value =
                                    "Scanned $scanned items ($engineLabel) · $dupes duplicate(s) flagged · $reclass transfer/bill(s) adjusted"
                                _isAuditRunning.value = false
                            }
                            WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                                _lastAuditSummary.value = "Audit did not complete (${info.state.name.lowercase()})"
                                _isAuditRunning.value = false
                            }
                            else -> Unit
                        }
                    }
            } catch (e: Throwable) {
                _lastAuditSummary.value = "Audit failed: ${e.message ?: "Unknown error"}"
                _isAuditRunning.value = false
            }
        }
    }

    fun setAiEngineMode(mode: String) {
        viewModelScope.launch {
            userPreferencesRepository.setAiEngineMode(mode)
        }
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch {
            userPreferencesRepository.setThemeMode(mode)
        }
    }

    fun setUserName(name: String) {
        viewModelScope.launch {
            userPreferencesRepository.setUserName(name)
        }
    }

    fun setCycleStartDay(day: Int) {
        viewModelScope.launch {
            userPreferencesRepository.setCycleStartDay(day)
        }
    }

    fun setPrivateMode(isPrivate: Boolean) {
        viewModelScope.launch {
            userPreferencesRepository.setPrivateMode(isPrivate)
        }
    }

    fun seedRealisticDemoData(onCompleted: () -> Unit = {}) {
        viewModelScope.launch {
            SampleFinancialDataSeeder.seedDemoLedger(database, context)
            onCompleted()
        }
    }

    fun clearAllData(onCompleted: () -> Unit = {}) {
        viewModelScope.launch {
            SampleFinancialDataSeeder.clearAllData(database, context)
            onCompleted()
        }
    }
}

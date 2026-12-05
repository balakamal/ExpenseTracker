package com.innovatex.spendwell.features.dashboard

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.innovatex.spendwell.analytics.CustomRangeFinancialSummary
import com.innovatex.spendwell.analytics.DailyFinancialSummary
import com.innovatex.spendwell.analytics.FinancialAnalyticsEngine
import com.innovatex.spendwell.analytics.MonthlyFinancialSummary
import com.innovatex.spendwell.analytics.TimeGranularity
import com.innovatex.spendwell.analytics.WeeklyFinancialSummary
import com.innovatex.spendwell.common.Money
import com.innovatex.spendwell.data.preferences.UserPreferencesRepository
import com.innovatex.spendwell.domain.model.Account
import com.innovatex.spendwell.domain.model.AccountType
import com.innovatex.spendwell.domain.model.Transaction
import com.innovatex.spendwell.domain.repository.AccountRepository
import com.innovatex.spendwell.domain.repository.TransactionRepository
import com.innovatex.spendwell.integrations.sms.SmsHistoryImportResult
import com.innovatex.spendwell.integrations.sms.SmsHistoryImporter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject

data class DayStripItem(
    val dayOfWeek: String,
    val dayOfMonth: String,
    val timestamp: Long,
    val spent: Money,
    val isSelected: Boolean
)

data class DashboardUiState(
    val isLoading: Boolean = true,
    val netBalance: Money = Money.ZERO,
    val isBalanceObfuscated: Boolean = false,
    val selectedGranularity: TimeGranularity = TimeGranularity.MONTHLY,
    val selectedDailyTimestamp: Long = System.currentTimeMillis(),
    val dayStrip: List<DayStripItem> = emptyList(),
    val selectedCustomRange: Pair<Long, Long> = Pair(
        System.currentTimeMillis() - (7L * 24 * 60 * 60 * 1000L),
        System.currentTimeMillis()
    ),
    val monthlySummary: MonthlyFinancialSummary? = null,
    val weeklySummary: WeeklyFinancialSummary? = null,
    val dailySummary: DailyFinancialSummary? = null,
    val customSummary: CustomRangeFinancialSummary? = null,
    val recentTransactions: List<Transaction> = emptyList(),
    val accounts: List<Account> = emptyList(),
    val pendingReviewCount: Int = 0,
    val isImporting: Boolean = false,
    val importMessage: String? = null,
    val userName: String = "",
    val error: String? = null
)

private data class DashboardRepoData(
    val transactions: List<Transaction>,
    val accounts: List<Account>,
    val pendingReviewCount: Int
)

private data class Tuple5Dashboard(
    val cycleStartDay: Int,
    val userName: String,
    val granularity: TimeGranularity,
    val customRange: Pair<Long, Long>,
    val selectedDayTimestamp: Long
)

@HiltViewModel
class DashboardViewModel @Inject constructor(
    private val transactionRepository: TransactionRepository,
    private val accountRepository: AccountRepository,
    private val smsHistoryImporter: SmsHistoryImporter,
    private val userPreferencesRepository: UserPreferencesRepository
) : ViewModel() {

    private val isObfuscated = MutableStateFlow(false)
    private val isImportingFlow = MutableStateFlow(false)
    private val importMessageFlow = MutableStateFlow<String?>(null)
    private val selectedGranularityFlow = MutableStateFlow(TimeGranularity.MONTHLY)
    private val selectedDailyTimestampFlow = MutableStateFlow(System.currentTimeMillis())
    private val selectedCustomRangeFlow = MutableStateFlow(
        Pair(
            System.currentTimeMillis() - (7L * 24 * 60 * 60 * 1000L),
            System.currentTimeMillis()
        )
    )

    private val repositoryDataFlow = combine(
        transactionRepository.observeAllTransactions().catch { e ->
            Log.e("DashboardViewModel", "Error observing all transactions", e)
            emit(emptyList())
        },
        accountRepository.observeAccounts().catch { e ->
            Log.e("DashboardViewModel", "Error observing accounts", e)
            emit(emptyList())
        },
        transactionRepository.observePendingReviewCount().catch { e ->
            Log.e("DashboardViewModel", "Error observing pending review count", e)
            emit(0)
        }
    ) { transactions, accounts, pendingCount ->
        DashboardRepoData(transactions, accounts, pendingCount)
    }

    private val filterPrefsFlow = combine(
        userPreferencesRepository.cycleStartDay,
        userPreferencesRepository.userName,
        selectedGranularityFlow,
        selectedCustomRangeFlow,
        selectedDailyTimestampFlow
    ) { cycleStartDay, userName, granularity, customRange, selectedDayTs ->
        Tuple5Dashboard(cycleStartDay, userName, granularity, customRange, selectedDayTs)
    }

    val uiState: StateFlow<DashboardUiState> = combine(
        repositoryDataFlow,
        isObfuscated,
        isImportingFlow,
        importMessageFlow,
        filterPrefsFlow
    ) { repoData, obfuscated, importing, importMsg, filterPrefs ->
        val (cycleStartDay, userName, granularity, customRange, selectedDayTs) = filterPrefs
        try {
            var totalBalance = Money.ZERO
            repoData.accounts
                .filter { it.accountType != AccountType.CREDIT_CARD && it.accountType != AccountType.LOAN }
                .forEach { totalBalance += it.currentBalance }

            val validTransactions = FinancialAnalyticsEngine.filterValidTransactions(repoData.transactions)
            val cal = Calendar.getInstance()
            val summary = FinancialAnalyticsEngine.analyze(
                transactions = validTransactions,
                year = cal.get(Calendar.YEAR),
                monthZeroIndexed = cal.get(Calendar.MONTH),
                cycleStartDay = cycleStartDay
            )
            val weekly = FinancialAnalyticsEngine.analyzeWeekly(
                transactions = validTransactions,
                weekOffset = 0
            )
            val daily = FinancialAnalyticsEngine.analyzeDaily(
                transactions = validTransactions,
                targetTimestamp = selectedDayTs
            )
            val custom = FinancialAnalyticsEngine.analyzeCustomRange(
                transactions = validTransactions,
                startTime = customRange.first,
                endTime = customRange.second
            )

            val dayStrip = buildDayStrip(validTransactions, selectedDayTs)
            val dayFilteredTx = if (granularity == TimeGranularity.DAILY) {
                val selCal = Calendar.getInstance().apply { timeInMillis = selectedDayTs }
                val selYear = selCal.get(Calendar.YEAR)
                val selDay = selCal.get(Calendar.DAY_OF_YEAR)
                validTransactions.filter { tx ->
                    val tc = Calendar.getInstance().apply { timeInMillis = tx.timestamp }
                    tc.get(Calendar.YEAR) == selYear && tc.get(Calendar.DAY_OF_YEAR) == selDay
                }
            } else {
                validTransactions.take(6)
            }

            DashboardUiState(
                isLoading = false,
                netBalance = totalBalance,
                isBalanceObfuscated = obfuscated,
                selectedGranularity = granularity,
                selectedDailyTimestamp = selectedDayTs,
                dayStrip = dayStrip,
                selectedCustomRange = customRange,
                monthlySummary = summary,
                weeklySummary = weekly,
                dailySummary = daily,
                customSummary = custom,
                recentTransactions = dayFilteredTx,
                accounts = repoData.accounts,
                pendingReviewCount = repoData.pendingReviewCount,
                isImporting = importing,
                importMessage = importMsg,
                userName = userName
            )
        } catch (e: Throwable) {
            Log.e("DashboardViewModel", "Error processing dashboard calculation", e)
            DashboardUiState(
                isLoading = false,
                netBalance = Money.ZERO,
                error = e.stackTraceToString()
            )
        }
    }.catch { e ->
        Log.e("DashboardViewModel", "Fatal error in uiState flow", e)
        emit(
            DashboardUiState(
                isLoading = false,
                netBalance = Money.ZERO,
                error = e.stackTraceToString()
            )
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = DashboardUiState(isLoading = true)
    )

    fun toggleBalanceObfuscation() {
        isObfuscated.value = !isObfuscated.value
    }

    fun setGranularity(granularity: TimeGranularity) {
        selectedGranularityFlow.value = granularity
    }

    fun selectDay(timestamp: Long) {
        selectedDailyTimestampFlow.value = timestamp
        selectedGranularityFlow.value = TimeGranularity.DAILY
    }

    private fun buildDayStrip(transactions: List<Transaction>, selectedTs: Long): List<DayStripItem> {
        val selCal = Calendar.getInstance().apply { timeInMillis = selectedTs }
        val selYear = selCal.get(Calendar.YEAR)
        val selDay = selCal.get(Calendar.DAY_OF_YEAR)
        val dowFmt = SimpleDateFormat("EEE", Locale.ENGLISH)
        val domFmt = SimpleDateFormat("d", Locale.ENGLISH)

        return (13 downTo 0).map { daysAgo ->
            val dayCal = Calendar.getInstance().apply {
                add(Calendar.DAY_OF_YEAR, -daysAgo)
            }
            val ts = dayCal.timeInMillis
            val summary = FinancialAnalyticsEngine.analyzeDaily(transactions, ts)
            val isSel = dayCal.get(Calendar.YEAR) == selYear && dayCal.get(Calendar.DAY_OF_YEAR) == selDay
            DayStripItem(
                dayOfWeek = dowFmt.format(Date(ts)),
                dayOfMonth = domFmt.format(Date(ts)),
                timestamp = ts,
                spent = summary.totalExpenses,
                isSelected = isSel
            )
        }
    }

    fun setCustomRange(startTime: Long, endTime: Long) {
        selectedCustomRangeFlow.value = Pair(startTime, endTime)
        selectedGranularityFlow.value = TimeGranularity.CUSTOM
    }

    fun saveTransaction(transaction: Transaction) {
        viewModelScope.launch {
            transactionRepository.saveTransaction(transaction)
        }
    }

    fun importSmsHistory(
        onComplete: ((SmsHistoryImportResult) -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        if (isImportingFlow.value) return
        viewModelScope.launch {
            isImportingFlow.value = true
            importMessageFlow.value = null
            try {
                val result = smsHistoryImporter.importRecentHistory(days = 30)
                val cal = Calendar.getInstance()
                val monthKey = "%04d-%02d".format(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
                userPreferencesRepository.addSyncedMonth(monthKey)
                importMessageFlow.value = "Imported ${result.imported} transactions from SMS"
                onComplete?.invoke(result)
            } catch (e: Exception) {
                val msg = e.message ?: "Failed to import SMS history"
                importMessageFlow.value = msg
                onError?.invoke(msg)
            } finally {
                isImportingFlow.value = false
            }
        }
    }
}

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
import java.util.Calendar
import javax.inject.Inject

data class DashboardUiState(
    val isLoading: Boolean = true,
    val netBalance: Money = Money.ZERO,
    val isBalanceObfuscated: Boolean = false,
    val selectedGranularity: TimeGranularity = TimeGranularity.MONTHLY,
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

private data class Tuple4Dashboard(
    val cycleStartDay: Int,
    val userName: String,
    val granularity: TimeGranularity,
    val customRange: Pair<Long, Long>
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
        selectedCustomRangeFlow
    ) { cycleStartDay, userName, granularity, customRange ->
        Tuple4Dashboard(cycleStartDay, userName, granularity, customRange)
    }

    val uiState: StateFlow<DashboardUiState> = combine(
        repositoryDataFlow,
        isObfuscated,
        isImportingFlow,
        importMessageFlow,
        filterPrefsFlow
    ) { repoData, obfuscated, importing, importMsg, filterPrefs ->
        val (cycleStartDay, userName, granularity, customRange) = filterPrefs
        try {
            var totalBalance = Money.ZERO
            repoData.accounts.forEach { totalBalance += it.currentBalance }

            val cal = Calendar.getInstance()
            val summary = FinancialAnalyticsEngine.analyze(
                transactions = repoData.transactions,
                year = cal.get(Calendar.YEAR),
                monthZeroIndexed = cal.get(Calendar.MONTH),
                cycleStartDay = cycleStartDay
            )
            val weekly = FinancialAnalyticsEngine.analyzeWeekly(
                transactions = repoData.transactions,
                weekOffset = 0
            )
            val daily = FinancialAnalyticsEngine.analyzeDaily(
                transactions = repoData.transactions,
                targetTimestamp = cal.timeInMillis
            )
            val custom = FinancialAnalyticsEngine.analyzeCustomRange(
                transactions = repoData.transactions,
                startTime = customRange.first,
                endTime = customRange.second
            )

            DashboardUiState(
                isLoading = false,
                netBalance = totalBalance,
                isBalanceObfuscated = obfuscated,
                selectedGranularity = granularity,
                selectedCustomRange = customRange,
                monthlySummary = summary,
                weeklySummary = weekly,
                dailySummary = daily,
                customSummary = custom,
                recentTransactions = repoData.transactions.take(6),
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

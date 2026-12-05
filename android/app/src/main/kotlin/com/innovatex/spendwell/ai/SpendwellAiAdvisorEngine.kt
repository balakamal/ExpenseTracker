package com.innovatex.spendwell.ai

import android.content.Context
import android.util.Log
import com.innovatex.spendwell.ai.model.ModelDownloadManager
import com.innovatex.spendwell.analytics.FinancialAnalyticsEngine
import com.innovatex.spendwell.analytics.MonthlyFinancialSummary
import com.innovatex.spendwell.common.Money
import com.innovatex.spendwell.core.DispatcherProvider
import com.innovatex.spendwell.data.preferences.UserPreferencesRepository
import com.innovatex.spendwell.database.dao.ChatDao
import com.innovatex.spendwell.database.entity.ChatMessageEntity
import com.innovatex.spendwell.database.entity.ChatSessionEntity
import com.innovatex.spendwell.domain.model.Account
import com.innovatex.spendwell.domain.model.RecurringPayment
import com.innovatex.spendwell.domain.model.Transaction
import com.innovatex.spendwell.domain.model.TransactionType
import com.innovatex.spendwell.domain.repository.AccountRepository
import com.innovatex.spendwell.domain.repository.BudgetRepository
import com.innovatex.spendwell.domain.repository.CategoryRepository
import com.innovatex.spendwell.domain.repository.RecurringPaymentRepository
import com.innovatex.spendwell.domain.repository.TransactionRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class AiChatMessage(
    val id: String,
    val sender: MessageSender,
    val text: String,
    val timestamp: Long = System.currentTimeMillis()
)

enum class MessageSender {
    USER,
    ADVISOR
}

data class AiRefinementResult(
    val transactionId: String,
    val originalMerchant: String,
    val cleanedMerchant: String,
    val suggestedCategoryId: String,
    val suggestedCategoryName: String,
    val confidence: Float,
    val tags: List<String>
)

data class Tuple4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

@Singleton
class SpendwellAiAdvisorEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val transactionRepository: TransactionRepository,
    private val accountRepository: AccountRepository,
    private val budgetRepository: BudgetRepository,
    private val recurringPaymentRepository: RecurringPaymentRepository,
    private val modelDownloadManager: ModelDownloadManager,
    private val preferencesRepository: UserPreferencesRepository,
    private val dispatchers: DispatcherProvider,
    private val chatDao: ChatDao,
    private val categoryRepository: CategoryRepository
) {
    companion object {
        private const val TAG = "SpendwellAiAdvisor"
    }

    val isModelDownloaded: Flow<Boolean> = preferencesRepository.isModelDownloaded
    val aiEngineMode: Flow<String> = preferencesRepository.aiEngineMode

    suspend fun setAiEngineMode(mode: String) {
        preferencesRepository.setAiEngineMode(mode)
    }

    private val llmLock = Any()
    private val llmGuardPrefs by lazy {
        context.getSharedPreferences("spendwell_llm_guard", Context.MODE_PRIVATE)
    }

    private fun logAiDebug(msg: String) {
        Log.i(TAG, msg)
        try {
            val logFile = File(context.filesDir, "ai_debug.log")
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ENGLISH).format(Date())
            logFile.appendText("[$ts] $msg\n")
        } catch (_: Throwable) {}
    }

    private fun isModelBinaryValid(file: File): Boolean {
        if (!file.exists() || file.length() < 50_000_000L) {
            lastInitErrorMessage = "Model file missing or too small (${file.length()} bytes)"
            return false
        }
        return try {
            val header = ByteArray(32)
            val read = file.inputStream().use { it.read(header) }
            if (read < 8) {
                lastInitErrorMessage = "Model file unreadable ($read bytes)"
                return false
            }
            val headText = String(header, 0, read, Charsets.UTF_8).trimStart()
            if (headText.startsWith("<") || headText.startsWith("{") ||
                headText.startsWith("AccessDenied", ignoreCase = true) ||
                headText.startsWith("Unauthorized", ignoreCase = true)
            ) {
                lastInitErrorMessage = "Downloaded file is HTML/JSON error text, not a binary model"
                logAiDebug("Invalid model header detected: ${headText.take(24)}")
                return false
            }
            val hexHead = header.take(8).joinToString("") { "%02x".format(it) }
            logAiDebug("Validated model binary: size=${file.length()}, header=0x$hexHead")
            true
        } catch (t: Throwable) {
            lastInitErrorMessage = "Header check failed: ${t.message}"
            false
        }
    }

    private fun isNativeCrashTrippedFor(file: File): Boolean {
        val inFlight = llmGuardPrefs.getBoolean("llm_in_flight", false)
        val trippedSize = llmGuardPrefs.getLong("tripped_file_size", -1L)
        if (inFlight) {
            val stage = llmGuardPrefs.getString("in_flight_stage", "unknown") ?: "unknown"
            logAiDebug("CIRCUIT BREAKER: Previous native crash detected at stage='$stage', size=${file.length()}")
            llmGuardPrefs.edit()
                .putBoolean("llm_in_flight", false)
                .putLong("tripped_file_size", file.length())
                .putString("last_native_crash_stage", stage)
                .commit()
            lastInitErrorMessage = "Native crash occurred previously at $stage; using fast on-device engine."
            return true
        }
        if (trippedSize == file.length()) {
            val stage = llmGuardPrefs.getString("last_native_crash_stage", "native_init")
            lastInitErrorMessage = "Gemma 2B disabled after native crash at $stage (re-download to retry)."
            return true
        }
        return false
    }

    fun clearNativeCrashGuard() {
        llmGuardPrefs.edit().clear().commit()
    }

    fun isGemmaModelReady(): Boolean {
        val file = modelDownloadManager.getModelFile()
        return file.exists() && file.length() > 50_000_000L
    }

    @Volatile
    private var llmInferenceInstance: Any? = null
    @Volatile
    private var lastLoadedPath: String? = null

    @Volatile
    var lastInitErrorMessage: String? = null
        private set

    @Volatile
    var lastInferenceErrorMessage: String? = null
        private set

    private fun getOrInitLlmInference(modelFile: File): Any? = synchronized(llmLock) {
        if (llmInferenceInstance != null && lastLoadedPath == modelFile.absolutePath) {
            return@synchronized llmInferenceInstance
        }
        if (!isModelBinaryValid(modelFile) || isNativeCrashTrippedFor(modelFile)) {
            return@synchronized null
        }

        // 1. Try MediaPipe Tasks GenAI LlmInference (with explicit CPU backend for Adreno/S24 stability)
        try {
            val optionsClass = Class.forName("com.google.mediapipe.tasks.genai.llminference.LlmInference\$LlmInferenceOptions")
            val builderMethod = optionsClass.getMethod("builder")
            val builder = builderMethod.invoke(null)
            builder.javaClass.getMethod("setModelPath", String::class.java).invoke(builder, modelFile.absolutePath)
            builder.javaClass.getMethod("setMaxTokens", Int::class.javaPrimitiveType).invoke(builder, 512)
            // Explicitly prefer CPU backend for gemma-2b-it-cpu-int4.bin to avoid GPU/OpenCL driver crashes
            try {
                val backendEnum = Class.forName("com.google.mediapipe.tasks.genai.llminference.LlmInference\$Backend")
                val cpuVal = backendEnum.enumConstants?.firstOrNull { it.toString() == "CPU" }
                if (cpuVal != null) {
                    builder.javaClass.methods.firstOrNull { it.name == "setPreferredBackend" && it.parameterTypes.size == 1 }
                        ?.invoke(builder, cpuVal)
                }
            } catch (_: Throwable) {}
            val options = builder.javaClass.getMethod("build").invoke(builder)

            val llmClass = Class.forName("com.google.mediapipe.tasks.genai.llminference.LlmInference")
            val createMethod = llmClass.getMethod("createFromOptions", Context::class.java, optionsClass)

            logAiDebug("Initializing MediaPipe LlmInference (size=${modelFile.length()})")
            llmGuardPrefs.edit()
                .putBoolean("llm_in_flight", true)
                .putString("in_flight_stage", "mediapipe_createFromOptions")
                .commit()

            val instance = createMethod.invoke(null, context, options)

            llmGuardPrefs.edit().putBoolean("llm_in_flight", false).commit()
            llmInferenceInstance = instance
            lastLoadedPath = modelFile.absolutePath
            lastInitErrorMessage = null
            logAiDebug("MediaPipe LlmInference initialized successfully")
            return@synchronized instance
        } catch (e: Throwable) {
            llmGuardPrefs.edit().putBoolean("llm_in_flight", false).commit()
            val causeMsg = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            logAiDebug("MediaPipe LlmInference init failed: $causeMsg")
            lastInitErrorMessage = "MediaPipe: $causeMsg"
        }

        // 2. Try LiteRT-LM Engine
        try {
            val engineConfigClass = Class.forName("com.google.ai.edge.litertlm.EngineConfig")
            val backendClass = Class.forName("com.google.ai.edge.litertlm.Backend\$CPU")
            val backendInstance = backendClass.getDeclaredConstructor().newInstance()

            // Find best matching constructor (supports 1-arg, 2-arg, or full multi-arg with default padding)
            val constructors = engineConfigClass.constructors
            val targetConstructor = constructors.firstOrNull { c ->
                val p = c.parameterTypes
                p.isNotEmpty() && p[0] == String::class.java && (p.size == 1 || (p.size == 2 && p[1].isAssignableFrom(backendClass)))
            } ?: constructors.firstOrNull { c ->
                val p = c.parameterTypes
                p.isNotEmpty() && p[0] == String::class.java
            }

            if (targetConstructor != null) {
                val paramTypes = targetConstructor.parameterTypes
                val paramCount = paramTypes.size
                val args = arrayOfNulls<Any>(paramCount)
                args[0] = modelFile.absolutePath
                if (paramCount > 1 && paramTypes[1].isAssignableFrom(backendClass)) {
                    args[1] = backendInstance
                }
                for (i in 2 until paramCount) {
                    val pType = paramTypes[i]
                    args[i] = when (pType) {
                        Int::class.javaPrimitiveType -> 0
                        Boolean::class.javaPrimitiveType -> false
                        Long::class.javaPrimitiveType -> 0L
                        Float::class.javaPrimitiveType -> 0.0f
                        Double::class.javaPrimitiveType -> 0.0
                        else -> null
                    }
                }

                val config = targetConstructor.newInstance(*args)
                if (config != null) {
                    val engineClass = Class.forName("com.google.ai.edge.litertlm.Engine")
                    val engineInstance = engineClass.getConstructor(engineConfigClass).newInstance(config)
                    val initMethod = engineClass.getMethod("initialize")
                    logAiDebug("Initializing LiteRT-LM Engine (size=${modelFile.length()})")
                    llmGuardPrefs.edit()
                        .putBoolean("llm_in_flight", true)
                        .putString("in_flight_stage", "litert_initialize")
                        .commit()
                    initMethod.invoke(engineInstance)
                    llmGuardPrefs.edit().putBoolean("llm_in_flight", false).commit()

                    llmInferenceInstance = engineInstance
                    lastLoadedPath = modelFile.absolutePath
                    lastInitErrorMessage = null
                    logAiDebug("LiteRT-LM Engine initialized successfully")
                    return@synchronized engineInstance
                }
            }
        } catch (e: Throwable) {
            llmGuardPrefs.edit().putBoolean("llm_in_flight", false).commit()
            val causeMsg = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            logAiDebug("LiteRT-LM Engine init failed: $causeMsg")
            lastInitErrorMessage = (lastInitErrorMessage?.let { "$it; LiteRT: $causeMsg" }) ?: "LiteRT: $causeMsg"
        }

        return@synchronized null
    }

    private fun runGemmaInference(instance: Any, prompt: String): String? = synchronized(llmLock) {
        lastInferenceErrorMessage = null
        // 1. Try generateResponse (MediaPipe LlmInference)
        try {
            val generateMethod = instance.javaClass.getMethod("generateResponse", String::class.java)
            logAiDebug("Running MediaPipe generateResponse (promptChars=${prompt.length})")
            llmGuardPrefs.edit()
                .putBoolean("llm_in_flight", true)
                .putString("in_flight_stage", "mediapipe_generateResponse")
                .commit()
            val response = generateMethod.invoke(instance, prompt) as? String
            llmGuardPrefs.edit().putBoolean("llm_in_flight", false).commit()
            if (!response.isNullOrBlank()) return@synchronized response.trim()
        } catch (e: Throwable) {
            llmGuardPrefs.edit().putBoolean("llm_in_flight", false).commit()
            lastInferenceErrorMessage = e.cause?.message ?: e.message
            logAiDebug("MediaPipe generateResponse failed: $lastInferenceErrorMessage")
        }

        // 2. Try LiteRT-LM createConversation + sendMessage
        try {
            val createConvMethod = instance.javaClass.getMethod("createConversation")
            val conversation = createConvMethod.invoke(instance)
            if (conversation != null) {
                val sendMethod = conversation.javaClass.methods.firstOrNull {
                    it.name == "sendMessage" && it.parameterTypes.size == 1
                } ?: conversation.javaClass.methods.firstOrNull {
                    it.name == "sendMessageAsync" && it.parameterTypes.size == 1
                }
                if (sendMethod != null) {
                    val result = sendMethod.invoke(conversation, prompt)
                    if (result is String && result.isNotBlank()) {
                        return@synchronized result.trim()
                    } else if (result != null) {
                        val textProp = result.javaClass.methods.firstOrNull {
                            it.name == "getText" || it.name == "getContent"
                        }
                        val str = (textProp?.invoke(result) as? String) ?: result.toString()
                        if (str.isNotBlank() && !str.startsWith(result.javaClass.name)) {
                            return@synchronized str.trim()
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            lastInferenceErrorMessage = e.cause?.message ?: e.message
        }

        return@synchronized null
    }

    fun buildGemmaPrompt(
        userName: String,
        query: String,
        summary: MonthlyFinancialSummary,
        recurring: List<RecurringPayment>,
        accounts: List<Account>,
        recentTransactions: List<Transaction> = emptyList(),
        priorSummary: String? = null,
        recentChatTurns: List<Pair<String, String>> = emptyList()
    ): String {
        val name = userName.ifBlank { "User" }
        val topCats = summary.categoryBreakdown.take(4).joinToString(", ") {
            "${it.categoryName}: ${it.amount.formatInr(true)} (${String.format(Locale.ENGLISH, "%.1f", it.percentageOfTotal)}%)"
        }
        val subs = recurring.take(4).joinToString(", ") { "${it.title}: ${it.amount.formatInr(true)}" }
        val accts = accounts.take(4).joinToString(", ") { "${it.bankName} ${it.accountName}: ${it.currentBalance.formatInr(true)}" }

        val acctMap = accounts.associateBy { it.id }
        val txListing = if (recentTransactions.isEmpty()) {
            "No individual transactions recorded yet."
        } else {
            recentTransactions.take(15).joinToString("\n") { tx ->
                val dateStr = SimpleDateFormat("dd MMM", Locale.ENGLISH).format(Date(tx.timestamp))
                val sign = if (tx.type == TransactionType.CREDIT) "+" else "−"
                val acct = tx.accountId?.let { acctMap[it] }
                val acctTag = if (acct != null) " (${acct.bankName} ••${acct.accountNumberLast4})" else ""
                "• $dateStr: ${tx.merchantName} ${sign}${tx.amount.formatInr(true)} [${tx.categoryName}]$acctTag"
            }
        }

        val priorContextBlock = if (!priorSummary.isNullOrBlank()) {
            "\n[Summary of Prior Discussion]:\n$priorSummary\n"
        } else ""

        val dialogueBlock = if (recentChatTurns.isNotEmpty()) {
            "\n[Recent Dialogue]:\n" + recentChatTurns.joinToString("\n") { (u, a) -> "User: $u\nAdvisor: $a" } + "\n"
        } else ""

        return """
<start_of_turn>user
CRITICAL OPERATING CONTEXT:
You are Spendwell AI, an expert, trustworthy personal financial advisor operating 100% locally and privately on the user's phone.
You HAVE full, authorized offline access to the user's actual financial ledger records, bank accounts, and transactions listed below.
NEVER state that you cannot access their bank account, financial records, or ledger—because their offline transaction history is explicitly provided right here in your context.
Answer the user's question directly, concisely, and warmly. Address $name by name if appropriate. Ground all financial numbers accurately in the ledger data and recent transactions provided below.

User Profile: $name
Current Financial Ledger Summary for this month:
- Total Income: ${summary.totalIncome.formatInr(true)}
- Total Expenses: ${summary.totalExpenses.formatInr(true)}
- Net Savings: ${summary.netSavings.formatInr(true)} (${String.format(Locale.ENGLISH, "%.1f", summary.savingsRatePercentage)}% savings rate)
- Average Daily Spend: ${summary.averageDailySpend.formatInr(true)}
- Projected Month-End Spend: ${summary.projectedMonthEndSpend.formatInr(true)}
- Top Spending Categories: ${if (topCats.isBlank()) "None recorded" else topCats}
- Active Recurring Commitments: ${if (subs.isBlank()) "None" else subs}
- Registered Accounts: ${if (accts.isBlank()) "None" else accts}

Recent Transactions (Offline Ledger):
$txListing
$priorContextBlock$dialogueBlock
User Question: $query
<end_of_turn>
<start_of_turn>model
""".trimIndent()
    }

    /**
     * Executes a user query using on-device Gemma 2B LLM or deterministic
     * Spendwell financial analytics engine, routed by selected engine mode.
     */
    suspend fun answerQuery(query: String, explicitEngineMode: String? = null): String = withContext(dispatchers.io) {
        answerQueryInternal(query = query, explicitEngineMode = explicitEngineMode)
    }

    private suspend fun answerQueryInternal(
        query: String,
        explicitEngineMode: String? = null,
        priorSummary: String? = null,
        recentChatTurns: List<Pair<String, String>> = emptyList()
    ): String = withContext(dispatchers.io) {
        val selectedEngineMode = explicitEngineMode ?: preferencesRepository.aiEngineMode.first()
        val userName = preferencesRepository.userName.first()
        val allTx = transactionRepository.observeAllTransactions().first()
        val cal = Calendar.getInstance()
        val cycleDay = preferencesRepository.cycleStartDay.first()
        val summary = FinancialAnalyticsEngine.analyze(
            transactions = allTx,
            year = cal.get(Calendar.YEAR),
            monthZeroIndexed = cal.get(Calendar.MONTH),
            cycleStartDay = cycleDay
        )
        val recurring = recurringPaymentRepository.observeActiveRecurring().first()
        val accounts = accountRepository.observeAccounts().first()

        val dailySummary = FinancialAnalyticsEngine.analyzeDaily(
            transactions = allTx,
            targetTimestamp = cal.timeInMillis
        )
        val weeklySummary = FinancialAnalyticsEngine.analyzeWeekly(
            transactions = allTx,
            weekOffset = 0
        )

        fun runDeterministicAppEngine(): String {
            val namePrefix = if (userName.isNotBlank()) "$userName, " else ""
            val lower = query.lowercase(Locale.ROOT).trim()

            // 0. Normal conversational & general finance queries
            if (lower in listOf("hi", "hello", "hey", "hii", "yo", "good morning", "good afternoon", "good evening") ||
                lower.startsWith("hi ") || lower.startsWith("hello ") || lower.startsWith("hey ")
            ) {
                val greeting = if (userName.isNotBlank()) "Hi $userName!" else "Hi!"
                return "$greeting I'm your on-device financial advisor. Ask me about today's, this week's, or this month's spending, specific merchants, or general money tips."
            }

            if (lower.contains("how are you") || lower.contains("who are you") || lower.contains("what can you do")) {
                return "I'm doing great and running privately on your device. I can answer general finance questions (like the 50/30/20 rule or emergency funds) or look up your daily, weekly, and monthly spending, balances, and recurring bills."
            }

            if (lower.contains("thank")) {
                return "You're welcome! Let me know whenever you want a quick check-in on your finances."
            }

            if (lower.contains("50/30/20") || lower.contains("50 30 20")) {
                val rate = String.format(Locale.ENGLISH, "%.1f%%", summary.savingsRatePercentage)
                return "The 50/30/20 rule suggests 50% of after-tax income for needs, 30% for wants, and 20% for savings. This month your savings rate is $rate (${summary.netSavings.formatInr(true)} saved)."
            }

            if (lower.contains("emergency fund")) {
                val monthlyOut = summary.totalExpenses.formatInr(true)
                return "A solid emergency fund covers 3 to 6 months of essential expenses. Based on your current monthly spend of $monthlyOut, a 3-month cushion would be roughly ${(summary.totalExpenses * 3L).formatInr(true)}."
            }

            // 1. Check for specific merchant in user query
            val matchingTx = allTx.filter { tx ->
                tx.merchantName.isNotBlank() && lower.contains(tx.merchantName.lowercase(Locale.ROOT))
            }
            if (matchingTx.isNotEmpty()) {
                val sample = matchingTx.first()
                val totalSpent = matchingTx.fold(Money.ZERO) { acc, t -> acc + t.amount }
                val txLines = matchingTx.take(4).joinToString("\n") { t ->
                    val dateStr = SimpleDateFormat("dd MMM yyyy", Locale.ENGLISH).format(Date(t.timestamp))
                    "• $dateStr: ${t.amount.formatInr(true)} (${t.categoryName})"
                }
                return "I found ${matchingTx.size} transaction(s) for ${sample.merchantName} totaling ${totalSpent.formatInr(true)}:\n$txLines"
            }

            // 2. Period-specific summaries (Today / This Week / Summary)
            if (lower.contains("today") || lower.contains("daily")) {
                val topCat = dailySummary.categoryBreakdown.firstOrNull()?.categoryName ?: "General"
                return if (dailySummary.transactionCount == 0) {
                    "${namePrefix}you haven't recorded any expenses today."
                } else {
                    "${namePrefix}today you've spent ${dailySummary.totalExpenses.formatInr(true)} across ${dailySummary.transactionCount} transaction(s). Top category: $topCat."
                }
            }

            if (lower.contains("week") || lower.contains("weekly")) {
                val peak = weeklySummary.peakDayLabel.ifBlank { "—" }
                return "${namePrefix}this week you've spent ${weeklySummary.totalExpenses.formatInr(true)} (averaging ${weeklySummary.averageDailySpend.formatInr(true)}/day), with ${weeklySummary.netSavings.formatInr(true)} net saved. Peak day: $peak."
            }

            if (lower.contains("summary") || lower.contains("digest") || lower.contains("overview")) {
                val rate = String.format(Locale.ENGLISH, "%.1f%%", summary.savingsRatePercentage)
                return "${namePrefix}here is your snapshot:\n• Today: ${dailySummary.totalExpenses.formatInr(true)} (${dailySummary.transactionCount} items)\n• This Week: ${weeklySummary.totalExpenses.formatInr(true)}\n• This Month: ${summary.totalExpenses.formatInr(true)} spent vs ${summary.totalIncome.formatInr(true)} income ($rate saved)"
            }

            // 3. Check for "last transaction" or "latest transaction"
            if (lower.contains("last") || lower.contains("latest") || lower.contains("recent transaction")) {
                val latest = allTx.maxByOrNull { it.timestamp }
                return if (latest != null) {
                    val dateStr = SimpleDateFormat("dd MMM yyyy, h:mm a", Locale.ENGLISH).format(Date(latest.timestamp))
                    "Your most recent transaction was ${latest.merchantName} for ${latest.amount.formatInr(true)} on $dateStr (${latest.categoryName})."
                } else {
                    "You don't have any transactions recorded yet."
                }
            }

            // 4. Check for bank / accounts / balance inquiry
            if (lower.contains("bank") || lower.contains("account") || lower.contains("balance")) {
                return if (accounts.isEmpty()) {
                    "No bank accounts or cards are registered yet."
                } else {
                    val acctLines = accounts.joinToString("\n") { "• ${it.bankName} (${it.accountName}): ${it.currentBalance.formatInr(true)}" }
                    "Here are your registered account balances:\n$acctLines"
                }
            }

            return when {
                lower.contains("spent") || lower.contains("expense") || lower.contains("outflow") -> {
                    val totalExpenses = summary.totalExpenses.formatInr(true)
                    val avgDaily = summary.averageDailySpend.formatInr(true)
                    "You've spent $totalExpenses so far this month, averaging $avgDaily/day. Projected month-end spend is ${summary.projectedMonthEndSpend.formatInr(true)}."
                }

                lower.contains("income") || lower.contains("earned") || lower.contains("salary") -> {
                    val totalIncome = summary.totalIncome.formatInr(true)
                    val savings = summary.netSavings.formatInr(true)
                    "Your recorded income this month is $totalIncome, with net savings of $savings (${String.format(Locale.ENGLISH, "%.1f", summary.savingsRatePercentage)}% savings rate)."
                }

                lower.contains("category") || lower.contains("top category") || lower.contains("where") -> {
                    if (summary.categoryBreakdown.isEmpty()) {
                        "No categorized expenses are recorded yet."
                    } else {
                        val top3 = summary.categoryBreakdown.take(3).joinToString("\n") {
                            "• ${it.categoryName}: ${it.amount.formatInr(true)} (${String.format(Locale.ENGLISH, "%.1f", it.percentageOfTotal)}%)"
                        }
                        "Your top spending categories this month:\n$top3"
                    }
                }

                lower.contains("subscription") || lower.contains("recurring") || lower.contains("bills") -> {
                    if (recurring.isEmpty()) {
                        "No active recurring subscriptions or bills were found."
                    } else {
                        var total = Money.ZERO
                        val items = recurring.joinToString("\n") {
                            total += it.amount
                            "• ${it.title}: ${it.amount.formatInr(true)} (${it.cadence.lowercase()})"
                        }
                        "Active recurring commitments:\n$items\n\nTotal: ${total.formatInr(true)}"
                    }
                }

                lower.contains("cut") || lower.contains("save") || lower.contains("recommend") || lower.contains("advice") -> {
                    val topCat = summary.categoryBreakdown.firstOrNull()
                    if (topCat != null) {
                        val potentialSave = Money.fromPaisa((topCat.amount.toPaisa() * 15L) / 100L)
                        "${topCat.categoryName} is your largest expense at ${String.format(Locale.ENGLISH, "%.1f", topCat.percentageOfTotal)}% (${topCat.amount.formatInr(true)}). Trimming it by 15% would save about ${potentialSave.formatInr(true)} next month."
                    } else {
                        "Keep tracking your daily alerts and verify any flagged items in the Review Center to keep your ledger accurate."
                    }
                }

                else -> {
                    "This month you've spent ${summary.totalExpenses.formatInr(true)} against ${summary.totalIncome.formatInr(true)} income (${String.format(Locale.ENGLISH, "%.1f", summary.savingsRatePercentage)}% saved). Ask me about today, this week, any merchant, or general budgeting tips."
                }
            }
        }

        // Direct Route: App Engine selected
        if (selectedEngineMode == "APP_ENGINE") {
            return@withContext runDeterministicAppEngine()
        }

        val modelFile = modelDownloadManager.getModelFile()
        val isModelFileExisting = modelFile.exists() && modelFile.length() > 10_000_000L

        // Direct Route: Gemma LLM selected but file missing
        if (selectedEngineMode == "GEMMA_LLM" && !isModelFileExisting) {
            return@withContext "Gemma 2B isn't downloaded yet (${modelFile.name}). Download it in Settings → AI Engine, or switch to Auto for instant on-device answers.\n\n" +
                runDeterministicAppEngine()
        }

        // Attempt isolated :llm inference safely (never crashes the main app process)
        var llmFailureReason: String? = null
        if (!isModelFileExisting) {
            llmFailureReason = "Model file not found (${modelFile.name})"
        } else if (!isModelBinaryValid(modelFile)) {
            llmFailureReason = lastInitErrorMessage ?: "Model binary validation failed"
        } else {
            // Clear any stale in-process crash guard since :llm runs in an isolated process
            if (isNativeCrashTrippedFor(modelFile)) {
                clearNativeCrashGuard()
            }
            val prompt = buildGemmaPrompt(
                userName = userName,
                query = query,
                summary = summary,
                recurring = recurring.take(5),
                accounts = accounts.take(5),
                recentTransactions = allTx.sortedByDescending { it.timestamp }.take(8),
                priorSummary = priorSummary?.take(200),
                recentChatTurns = recentChatTurns.takeLast(2)
            )
            val (gemmaResponse, err) = LlmProcessClient.runIsolatedInference(
                context = context,
                modelPath = modelFile.absolutePath,
                prompt = prompt
            )
            if (!gemmaResponse.isNullOrBlank()) {
                lastInferenceErrorMessage = null
                return@withContext gemmaResponse.trim()
            }
            llmFailureReason = err ?: "Empty response from on-device model"
            logAiDebug("Isolated :llm fallback triggered: $llmFailureReason")
            lastInferenceErrorMessage = llmFailureReason
        }

        // Fallback with transparent error reporting when Gemma was explicitly requested or failed
        val fallbackAnswer = runDeterministicAppEngine()
        if (selectedEngineMode == "GEMMA_LLM" || llmFailureReason != null) {
            val reason = llmFailureReason ?: "Unknown inference error"
            return@withContext "⚠️ Gemma 2B couldn't run ($reason). Showing fast on-device summary instead:\n\n$fallbackAnswer"
        }
        fallbackAnswer
    }

    // ---------------------------------------------------------
    // Professional Multi-Session Chat Harness Management (Item 4)
    // ---------------------------------------------------------

    fun observeAllSessions(): Flow<List<ChatSessionEntity>> = chatDao.observeAllSessions()

    fun observeMessages(sessionId: String): Flow<List<ChatMessageEntity>> = chatDao.observeMessages(sessionId)

    suspend fun getOrCreateActiveSession(): ChatSessionEntity = withContext(dispatchers.io) {
        val latest = chatDao.getLatestSession()
        if (latest != null) return@withContext latest
        val newSession = ChatSessionEntity(
            id = UUID.randomUUID().toString(),
            title = "New Chat",
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )
        chatDao.insertSession(newSession)
        newSession
    }

    suspend fun createNewSession(title: String = "New Chat"): ChatSessionEntity = withContext(dispatchers.io) {
        val newSession = ChatSessionEntity(
            id = UUID.randomUUID().toString(),
            title = title,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )
        chatDao.insertSession(newSession)
        newSession
    }

    suspend fun deleteSession(sessionId: String) = withContext(dispatchers.io) {
        chatDao.deleteSession(sessionId)
    }

    suspend fun renameSession(sessionId: String, newTitle: String) = withContext(dispatchers.io) {
        val session = chatDao.getSessionById(sessionId)
        if (session != null) {
            chatDao.updateSession(session.copy(title = newTitle, updatedAt = System.currentTimeMillis()))
        }
    }

    suspend fun sendChatMessage(
        sessionId: String,
        userQuery: String,
        explicitEngineMode: String? = null
    ): String = withContext(dispatchers.io) {
        // 1. Record user message
        val userMsg = ChatMessageEntity(
            id = UUID.randomUUID().toString(),
            sessionId = sessionId,
            sender = "USER",
            text = userQuery.trim(),
            timestamp = System.currentTimeMillis()
        )
        chatDao.insertMessage(userMsg)

        // 2. Context Window Assessment & Compression
        val existingMessages = chatDao.getMessages(sessionId)
        val session = chatDao.getSessionById(sessionId)
        var priorSummary = session?.summary
        val recentTurns = mutableListOf<Pair<String, String>>()

        // When conversation exceeds 8 messages, summarize older turns
        if (existingMessages.size > 8) {
            val olderMessages = existingMessages.take(existingMessages.size - 6)
            val olderSummaryText = olderMessages.chunked(2).joinToString("; ") { chunk ->
                val u = chunk.firstOrNull { it.sender == "USER" }?.text?.take(45) ?: ""
                val a = chunk.firstOrNull { it.sender == "ADVISOR" }?.text?.take(45) ?: ""
                "Q: '$u' -> A: '$a'"
            }
            priorSummary = if (priorSummary.isNullOrBlank()) olderSummaryText else "$priorSummary; $olderSummaryText"
            session?.copy(summary = priorSummary, updatedAt = System.currentTimeMillis())?.let {
                chatDao.updateSession(it)
            }
        }

        // Build recent dialog turns (last 6 messages)
        val recentMsgs = existingMessages.takeLast(6)
        var idx = 0
        while (idx < recentMsgs.size - 1) {
            if (recentMsgs[idx].sender == "USER" && recentMsgs[idx + 1].sender == "ADVISOR") {
                recentTurns.add(Pair(recentMsgs[idx].text, recentMsgs[idx + 1].text))
                idx += 2
            } else {
                idx++
            }
        }

        // 3. Compute Response with full ledger grounding
        val response = answerQueryInternal(
            query = userQuery,
            explicitEngineMode = explicitEngineMode,
            priorSummary = priorSummary,
            recentChatTurns = recentTurns
        )

        // 4. Record Advisor Response
        val advisorMsg = ChatMessageEntity(
            id = UUID.randomUUID().toString(),
            sessionId = sessionId,
            sender = "ADVISOR",
            text = response,
            timestamp = System.currentTimeMillis()
        )
        chatDao.insertMessage(advisorMsg)

        // 5. Auto-title session if default "New Chat"
        if (session != null) {
            val updatedTitle = if (session.title == "New Chat") {
                userQuery.take(28).trim().replaceFirstChar { it.uppercase() }
            } else session.title
            chatDao.updateSession(session.copy(title = updatedTitle, updatedAt = System.currentTimeMillis()))
        }

        response
    }

    /**
     * Runs an on-device Gemma 2B audit pass over ambiguous transaction snippets to identify
     * hidden credit-card bill payments or self-transfers. Returns a map of txId -> FinancialNature name.
     */
    suspend fun auditTransactionsWithLlm(candidates: List<Pair<String, String>>): Pair<Boolean, Map<String, String>> =
        withContext(dispatchers.io) {
            if (candidates.isEmpty() || !isGemmaModelReady()) return@withContext Pair(false, emptyMap())
            val mode = preferencesRepository.aiEngineMode.first()
            if (mode == "APP_ENGINE") return@withContext Pair(false, emptyMap())

            val modelFile = modelDownloadManager.getModelFile()
            if (!isModelBinaryValid(modelFile)) {
                return@withContext Pair(false, emptyMap())
            }

            val lines = candidates.take(10).joinToString("\n") { (id, desc) -> "$id: $desc" }
            val prompt = """
<start_of_turn>user
Classify each transaction ID as EXPENSE, CREDIT_CARD_BILL_PAYMENT, or INTERNAL_TRANSFER.
Reply only with lines in the format `ID=LABEL`.
$lines
<end_of_turn>
<start_of_turn>model
""".trimIndent()

            val (raw, err) = LlmProcessClient.runIsolatedInference(
                context = context,
                modelPath = modelFile.absolutePath,
                prompt = prompt
            )
            if (raw.isNullOrBlank()) {
                if (!err.isNullOrBlank()) {
                    logAiDebug("Audit :llm fallback: $err")
                    lastInferenceErrorMessage = err
                }
                return@withContext Pair(false, emptyMap())
            }

            val result = mutableMapOf<String, String>()
            raw.lines().forEach { line ->
                val parts = line.split("=", limit = 2)
                if (parts.size == 2) {
                    val id = parts[0].trim()
                    val label = parts[1].trim().uppercase(Locale.ROOT)
                    if (label == "CREDIT_CARD_BILL_PAYMENT" || label == "INTERNAL_TRANSFER") {
                        result[id] = label
                    }
                }
            }
            Pair(true, result)
        }

    // ---------------------------------------------------------
    // AI Transaction Intelligence & Accuracy Processing (Item 5)
    // ---------------------------------------------------------

    suspend fun refineTransactionsWithAi(candidates: List<Transaction>): List<AiRefinementResult> = withContext(dispatchers.io) {
        val categories = categoryRepository.observeCategories().first()
        val catMap = categories.associateBy { it.id }

        candidates.map { tx ->
            val clean = tx.merchantName.trim().ifBlank { tx.description.trim() }
            val lower = clean.lowercase(Locale.ROOT)

            val (suggestedCatId, confidence, cleanMerchant, tags) = when {
                lower.contains("country delight") || lower.contains("countrydelight") ->
                    Tuple4("cat_groceries", 0.98f, "Country Delight", listOf("#Milk", "#Groceries", "#DailyNeeds"))
                lower.contains("swiggy") || lower.contains("zomato") || lower.contains("mcdonald") ->
                    Tuple4("cat_food", 0.95f, clean.replaceFirstChar { it.uppercase() }, listOf("#Food", "#DiningOut"))
                lower.contains("blinkit") || lower.contains("zepto") || lower.contains("instamart") || lower.contains("bigbasket") ->
                    Tuple4("cat_groceries", 0.95f, clean.replaceFirstChar { it.uppercase() }, listOf("#QuickCommerce", "#Groceries"))
                lower.contains("uber") || lower.contains("ola") || lower.contains("rapido") ->
                    Tuple4("cat_transport", 0.95f, clean.replaceFirstChar { it.uppercase() }, listOf("#Commute", "#Cabs"))
                lower.contains("amazon") || lower.contains("flipkart") || lower.contains("myntra") || lower.contains("ajio") ->
                    Tuple4("cat_shopping", 0.95f, clean.replaceFirstChar { it.uppercase() }, listOf("#Shopping", "#Online"))
                lower.contains("apollo") || lower.contains("1mg") || lower.contains("pharmeasy") ->
                    Tuple4("cat_health", 0.95f, clean.replaceFirstChar { it.uppercase() }, listOf("#Pharmacy", "#Health"))
                lower.contains("netflix") || lower.contains("spotify") || lower.contains("prime video") || lower.contains("hotstar") ->
                    Tuple4("cat_entertainment", 0.95f, clean.replaceFirstChar { it.uppercase() }, listOf("#Subscription", "#OTT"))
                lower.contains("airtel") || lower.contains("jio") || lower.contains("bescom") || lower.contains("electricity") ->
                    Tuple4("cat_utilities", 0.95f, clean.replaceFirstChar { it.uppercase() }, listOf("#Bills", "#Utilities"))
                lower.contains("zerodha") || lower.contains("groww") ->
                    Tuple4("cat_investment", 0.95f, clean.replaceFirstChar { it.uppercase() }, listOf("#Investments", "#Stocks"))
                else ->
                    Tuple4("cat_other", 0.75f, clean.replaceFirstChar { it.uppercase() }, listOf("#Expense"))
            }

            val categoryName = catMap[suggestedCatId]?.name ?: "Miscellaneous"
            AiRefinementResult(
                transactionId = tx.id,
                originalMerchant = tx.merchantName,
                cleanedMerchant = cleanMerchant,
                suggestedCategoryId = suggestedCatId,
                suggestedCategoryName = categoryName,
                confidence = confidence,
                tags = tags
            )
        }
    }
}

package com.innovatex.spendwell.transactionengine

import androidx.room.withTransaction
import com.innovatex.spendwell.ai.SpendwellAiAdvisorEngine
import com.innovatex.spendwell.core.DispatcherProvider
import com.innovatex.spendwell.database.SpendwellDatabase
import com.innovatex.spendwell.database.entity.DuplicateCandidateEntity
import com.innovatex.spendwell.database.entity.TransactionEntity
import com.innovatex.spendwell.domain.model.FinancialNature
import com.innovatex.spendwell.domain.model.TransactionStatus
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

data class LedgerAuditReport(
    val scannedCount: Int,
    val creditCardBillsReclassified: Int,
    val newDuplicatesFlagged: Int,
    val usedLlm: Boolean = false
)

/**
 * Runs an atomic, 100% on-device audit sweep (daily or on-demand) to guarantee
 * zero double/triple-counted credit card statements or cross-channel duplicates.
 */
@Singleton
class LedgerDeduplicationAuditor @Inject constructor(
    private val database: SpendwellDatabase,
    private val aiAdvisorEngine: SpendwellAiAdvisorEngine,
    private val dispatchers: DispatcherProvider
) {

    suspend fun runAuditSweep(lookbackDays: Int = 30): LedgerAuditReport = withContext(dispatchers.io) {
        val now = System.currentTimeMillis()
        val start = now - (lookbackDays.toLong() * 24 * 60 * 60 * 1000L)

        var reclassifiedCount = 0
        var flaggedDuplicates = 0
        var scanned = 0
        var llmCandidates: List<TransactionEntity> = emptyList()

        database.withTransaction {
            val txDao = database.transactionDao()
            val dupDao = database.duplicateCandidateDao()
            val recent = txDao.getTransactionsByRange(start, now)
                .filter { it.status != TransactionStatus.FAILED.name && it.status != TransactionStatus.REVERSED.name }
            scanned = recent.size

            // 1. Reclassify any Credit Card Bill Payments or Self-Transfers accidentally marked as CONSUMPTION_EXPENSE
            for (tx in recent) {
                if (tx.financialNature == FinancialNature.CONSUMPTION_EXPENSE.name) {
                    val combined = "${tx.description} ${tx.rawMessageSnippet ?: ""}".lowercase(Locale.ROOT)
                    val isCardBillPayment = combined.contains("credit card payment") ||
                        combined.contains("towards credit card") ||
                        combined.contains("towards your credit card") ||
                        combined.contains("towards card") ||
                        combined.contains("card bill paid") ||
                        combined.contains("credit card bill") ||
                        combined.contains("cc bill") ||
                        combined.contains("cred club") ||
                        combined.contains("card payment") ||
                        (combined.contains("cred") && combined.contains("bill"))

                    val isSelfTransfer = combined.contains("transfer to self") ||
                        combined.contains("self transfer") ||
                        combined.contains("own account") ||
                        combined.contains("to own a/c") ||
                        combined.contains("sent to self")

                    when {
                        isCardBillPayment -> {
                            txDao.update(
                                tx.copy(
                                    financialNature = FinancialNature.CREDIT_CARD_BILL_PAYMENT.name,
                                    updatedAt = now
                                )
                            )
                            reclassifiedCount++
                        }
                        isSelfTransfer -> {
                            txDao.update(
                                tx.copy(
                                    financialNature = FinancialNature.INTERNAL_TRANSFER.name,
                                    updatedAt = now
                                )
                            )
                            reclassifiedCount++
                        }
                    }
                }
            }

            // 2. Cross-check duplicates & paired self-transfers (Earned vs Spent accuracy)
            val crossChannelWindowMs = 15 * 60 * 1000L
            val windowMs = 20 * 60 * 1000L
            val genericWindowMs = 2 * 60 * 60 * 1000L
            val flaggedIds = mutableSetOf<String>()
            for (i in recent.indices) {
                val a = recent[i]
                if (a.status == TransactionStatus.NEEDS_REVIEW.name || a.id in flaggedIds) continue
                for (j in i + 1 until recent.size) {
                    val b = recent[j]
                    if (b.status == TransactionStatus.NEEDS_REVIEW.name || b.id in flaggedIds) continue
                    val deltaMs = abs(a.timestamp - b.timestamp)

                    // 2a. Same-amount, opposite-direction across accounts within 2h -> Self/Internal Transfer
                    if (a.amountPaisa == b.amountPaisa &&
                        a.type != b.type &&
                        deltaMs <= genericWindowMs &&
                        a.accountId != null && b.accountId != null && a.accountId != b.accountId
                    ) {
                        if (a.financialNature != FinancialNature.INTERNAL_TRANSFER.name) {
                            txDao.update(a.copy(financialNature = FinancialNature.INTERNAL_TRANSFER.name, updatedAt = now))
                            reclassifiedCount++
                        }
                        if (b.financialNature != FinancialNature.INTERNAL_TRANSFER.name) {
                            txDao.update(b.copy(financialNature = FinancialNature.INTERNAL_TRANSFER.name, updatedAt = now))
                            reclassifiedCount++
                        }
                        continue
                    }

                    // 2b. Same-amount, same-direction duplicate check (15m cross-channel, 20m named, 2h generic/bank-fallback)
                    if (a.amountPaisa == b.amountPaisa &&
                        a.type == b.type &&
                        deltaMs <= genericWindowMs
                    ) {
                        val aRefs = listOfNotNull(a.referenceId, a.utrNumber).filter { it.isNotBlank() }.toSet()
                        val bRefs = listOfNotNull(b.referenceId, b.utrNumber).filter { it.isNotBlank() }.toSet()
                        val sameRef = aRefs.isNotEmpty() && aRefs.intersect(bRefs).isNotEmpty()
                        val crossChannelTight = deltaMs <= crossChannelWindowMs
                        val similarDesc = deltaMs <= windowMs && a.description.equals(b.description, ignoreCase = true)
                        val genericMatch = isGenericLabel(a.description) || isGenericLabel(b.description)
                        if (sameRef || crossChannelTight || similarDesc || genericMatch) {
                            txDao.update(
                                b.copy(
                                    status = TransactionStatus.NEEDS_REVIEW.name,
                                    isReviewed = false,
                                    updatedAt = now
                                )
                            )
                            flaggedIds.add(b.id)
                            dupDao.insert(
                                DuplicateCandidateEntity(
                                    id = UUID.randomUUID().toString(),
                                    originalTransactionId = a.id,
                                    duplicateTransactionId = b.id,
                                    similarityScore = if (sameRef) 1.0f else 0.90f,
                                    reasonsJson = JSONArray().apply {
                                        put(
                                            when {
                                                sameRef -> "Audit: identical reference/UTR"
                                                crossChannelTight -> "Audit: identical amount & type within 15 minutes"
                                                genericMatch -> "Audit: identical amount within 2 hours"
                                                else -> "Audit: identical amount within 20 minutes"
                                            }
                                        )
                                    }.toString(),
                                    resolved = false
                                )
                            )
                            flaggedDuplicates++
                        }
                    }
                }
            }

            llmCandidates = recent.filter {
                it.financialNature == FinancialNature.CONSUMPTION_EXPENSE.name &&
                    isGenericLabel(it.description)
            }.take(10)
        }

        // 3. Optional On-Device Gemma 2B LLM verification pass (outside DB lock, then atomic commit)
        val (usedLlm, llmUpdates) = aiAdvisorEngine.auditTransactionsWithLlm(
            llmCandidates.map { it.id to "${it.description} | ${it.rawMessageSnippet ?: ""}" }
        )
        if (llmUpdates.isNotEmpty()) {
            database.withTransaction {
                val txDao = database.transactionDao()
                for (tx in llmCandidates) {
                    val newNature = llmUpdates[tx.id] ?: continue
                    if (newNature != tx.financialNature) {
                        txDao.update(tx.copy(financialNature = newNature, updatedAt = System.currentTimeMillis()))
                        reclassifiedCount++
                    }
                }
            }
        }

        LedgerAuditReport(
            scannedCount = scanned,
            creditCardBillsReclassified = reclassifiedCount,
            newDuplicatesFlagged = flaggedDuplicates,
            usedLlm = usedLlm
        )
    }

    private fun isGenericLabel(label: String): Boolean {
        val lower = label.trim().lowercase(Locale.ROOT)
        return lower.isBlank() || lower == "transfer" || lower == "upi" || lower == "payment" || lower.endsWith(" bank")
    }
}

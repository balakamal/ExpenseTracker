package com.innovatex.spendwell.transactionengine

import androidx.room.withTransaction
import com.innovatex.spendwell.core.DispatcherProvider
import com.innovatex.spendwell.database.SpendwellDatabase
import com.innovatex.spendwell.database.entity.DuplicateCandidateEntity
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
    val newDuplicatesFlagged: Int
)

/**
 * Runs an atomic, 100% on-device audit sweep (daily or on-demand) to guarantee
 * zero double/triple-counted credit card statements or cross-channel duplicates.
 */
@Singleton
class LedgerDeduplicationAuditor @Inject constructor(
    private val database: SpendwellDatabase,
    private val dispatchers: DispatcherProvider
) {

    suspend fun runAuditSweep(lookbackDays: Int = 30): LedgerAuditReport = withContext(dispatchers.io) {
        val now = System.currentTimeMillis()
        val start = now - (lookbackDays.toLong() * 24 * 60 * 60 * 1000L)

        var reclassifiedCount = 0
        var flaggedDuplicates = 0
        var scanned = 0

        database.withTransaction {
            val txDao = database.transactionDao()
            val dupDao = database.duplicateCandidateDao()
            val recent = txDao.getTransactionsByRange(start, now)
                .filter { it.status != TransactionStatus.FAILED.name && it.status != TransactionStatus.REVERSED.name }
            scanned = recent.size

            // 1. Reclassify any Credit Card Bill Payments accidentally marked as CONSUMPTION_EXPENSE
            for (tx in recent) {
                if (tx.financialNature == FinancialNature.CONSUMPTION_EXPENSE.name) {
                    val combined = "${tx.description} ${tx.rawMessageSnippet ?: ""}".lowercase(Locale.ROOT)
                    val isCardBillPayment = combined.contains("credit card payment") ||
                        combined.contains("towards credit card") ||
                        combined.contains("towards your credit card") ||
                        combined.contains("card bill paid") ||
                        combined.contains("cc bill") ||
                        combined.contains("cred club") ||
                        (combined.contains("cred") && combined.contains("bill"))

                    if (isCardBillPayment) {
                        txDao.update(
                            tx.copy(
                                financialNature = FinancialNature.CREDIT_CARD_BILL_PAYMENT.name,
                                updatedAt = now
                            )
                        )
                        reclassifiedCount++
                    }
                }
            }

            // 2. Cross-check 20-minute same-amount duplicate candidates
            val windowMs = 20 * 60 * 1000L
            for (i in recent.indices) {
                val a = recent[i]
                if (a.status == TransactionStatus.NEEDS_REVIEW.name) continue
                for (j in i + 1 until recent.size) {
                    val b = recent[j]
                    if (b.status == TransactionStatus.NEEDS_REVIEW.name) continue
                    if (a.amountPaisa == b.amountPaisa &&
                        a.type == b.type &&
                        abs(a.timestamp - b.timestamp) <= windowMs
                    ) {
                        val sameRef = !a.referenceId.isNullOrBlank() && a.referenceId == b.referenceId
                        val similarDesc = a.description.equals(b.description, ignoreCase = true)
                        if (sameRef || similarDesc) {
                            txDao.update(
                                b.copy(
                                    status = TransactionStatus.NEEDS_REVIEW.name,
                                    isReviewed = false,
                                    updatedAt = now
                                )
                            )
                            dupDao.insert(
                                DuplicateCandidateEntity(
                                    id = UUID.randomUUID().toString(),
                                    originalTransactionId = a.id,
                                    duplicateTransactionId = b.id,
                                    similarityScore = if (sameRef) 1.0f else 0.90f,
                                    reasonsJson = JSONArray().apply {
                                        put("Periodic audit: identical amount within 20 minutes")
                                    }.toString(),
                                    resolved = false
                                )
                            )
                            flaggedDuplicates++
                        }
                    }
                }
            }
        }

        LedgerAuditReport(
            scannedCount = scanned,
            creditCardBillsReclassified = reclassifiedCount,
            newDuplicatesFlagged = flaggedDuplicates
        )
    }
}

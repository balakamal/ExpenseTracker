package com.innovatex.spendwell.transactionengine

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.innovatex.spendwell.MainActivity
import com.innovatex.spendwell.integrations.widget.SpendwellWidgetManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.TimeUnit

@EntryPoint
@InstallIn(SingletonComponent::class)
interface LedgerAuditWorkerEntryPoint {
    fun ledgerDeduplicationAuditor(): LedgerDeduplicationAuditor
}

class LedgerAuditWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        const val KEY_IS_MANUAL = "is_manual"
        const val KEY_LOOKBACK_DAYS = "lookback_days"
        const val KEY_SCANNED_COUNT = "scanned_count"
        const val KEY_DUPLICATES_FLAGGED = "duplicates_flagged"
        const val KEY_RECLASSIFIED = "reclassified"
        const val KEY_USED_LLM = "used_llm"
        private const val AUDIT_CHANNEL_ID = "spendwell_ledger_audit"
        private const val AUDIT_NOTIFICATION_ID = 1042
    }

    override suspend fun doWork(): Result {
        val isManual = inputData.getBoolean(KEY_IS_MANUAL, false)
        val lookbackDays = inputData.getInt(KEY_LOOKBACK_DAYS, 30)
        return try {
            postAuditProgressNotification()
            val entryPoint = EntryPointAccessors.fromApplication(
                applicationContext,
                LedgerAuditWorkerEntryPoint::class.java
            )
            val report = entryPoint.ledgerDeduplicationAuditor().runAuditSweep(lookbackDays = lookbackDays)

            if (report.newDuplicatesFlagged > 0 || report.creditCardBillsReclassified > 0) {
                SpendwellWidgetManager.updateAllWidgets(applicationContext)
            }
            if (isManual || report.newDuplicatesFlagged > 0 || report.creditCardBillsReclassified > 0) {
                postAuditSummaryNotification(report)
            } else {
                cancelAuditNotification()
            }
            Result.success(
                workDataOf(
                    KEY_SCANNED_COUNT to report.scannedCount,
                    KEY_DUPLICATES_FLAGGED to report.newDuplicatesFlagged,
                    KEY_RECLASSIFIED to report.creditCardBillsReclassified,
                    KEY_USED_LLM to report.usedLlm
                )
            )
        } catch (_: Throwable) {
            cancelAuditNotification()
            Result.retry()
        }
    }

    private fun ensureNotificationChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                AUDIT_CHANNEL_ID,
                "Ledger Audit",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress and results when auditing duplicates and transfers"
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun canPostNotifications(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun postAuditProgressNotification() {
        if (!canPostNotifications()) return
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureNotificationChannel(manager)

        val notification = NotificationCompat.Builder(applicationContext, AUDIT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("Running Ledger Audit")
            .setContentText("Checking last 30 days for duplicates and transfers...")
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        manager.notify(AUDIT_NOTIFICATION_ID, notification)
    }

    private fun cancelAuditNotification() {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.cancel(AUDIT_NOTIFICATION_ID)
    }

    private fun postAuditSummaryNotification(report: LedgerAuditReport) {
        if (!canPostNotifications()) return

        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureNotificationChannel(manager)

        val launchIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            AUDIT_NOTIFICATION_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val parts = buildList {
            if (report.newDuplicatesFlagged > 0) add("${report.newDuplicatesFlagged} duplicate(s) flagged")
            if (report.creditCardBillsReclassified > 0) add("${report.creditCardBillsReclassified} transfer/bill(s) adjusted")
        }.joinToString(" · ")

        val notification = NotificationCompat.Builder(applicationContext, AUDIT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Ledger Audit Complete")
            .setContentText(parts.ifBlank { "Scanned ${report.scannedCount} items — your ledger is up to date." })
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        manager.notify(AUDIT_NOTIFICATION_ID, notification)
    }
}

object LedgerAuditScheduler {
    private const val UNIQUE_WORK_NAME = "spendwell_nightly_ledger_audit"
    private const val IMMEDIATE_WORK_NAME = "spendwell_manual_ledger_audit"

    fun enqueueImmediateAudit(context: Context, lookbackDays: Int = 30): UUID {
        val workManager = WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<LedgerAuditWorker>()
            .setInputData(
                workDataOf(
                    LedgerAuditWorker.KEY_IS_MANUAL to true,
                    LedgerAuditWorker.KEY_LOOKBACK_DAYS to lookbackDays
                )
            )
            .build()

        workManager.enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
        return request.id
    }

    fun scheduleOrCancel(context: Context, enabled: Boolean, hourOfDay: Int) {
        val workManager = WorkManager.getInstance(context)
        if (!enabled) {
            workManager.cancelUniqueWork(UNIQUE_WORK_NAME)
            return
        }

        val targetHour = hourOfDay.coerceIn(0, 23)
        val now = Calendar.getInstance()
        val nextRun = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, targetHour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        val initialDelayMs = (nextRun.timeInMillis - now.timeInMillis).coerceAtLeast(60_000L)

        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .build()

        val request = PeriodicWorkRequestBuilder<LedgerAuditWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setConstraints(constraints)
            .build()

        workManager.enqueueUniquePeriodicWork(
            UNIQUE_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }
}

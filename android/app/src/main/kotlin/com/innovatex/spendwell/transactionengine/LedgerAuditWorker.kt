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
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.innovatex.spendwell.MainActivity
import com.innovatex.spendwell.integrations.widget.SpendwellWidgetManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.Calendar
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

    override suspend fun doWork(): Result {
        return try {
            val entryPoint = EntryPointAccessors.fromApplication(
                applicationContext,
                LedgerAuditWorkerEntryPoint::class.java
            )
            val report = entryPoint.ledgerDeduplicationAuditor().runAuditSweep(lookbackDays = 30)

            if (report.newDuplicatesFlagged > 0 || report.creditCardBillsReclassified > 0) {
                SpendwellWidgetManager.updateAllWidgets(applicationContext)
                postAuditSummaryNotification(report)
            }
            Result.success()
        } catch (_: Throwable) {
            Result.retry()
        }
    }

    private fun postAuditSummaryNotification(report: LedgerAuditReport) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channelId = "spendwell_ledger_audit"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Nightly Ledger Audit",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Notifies when duplicate or transfer items are cleaned up"
            }
            manager.createNotificationChannel(channel)
        }

        val launchIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            1042,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val parts = buildList {
            if (report.newDuplicatesFlagged > 0) add("${report.newDuplicatesFlagged} duplicate(s) flagged")
            if (report.creditCardBillsReclassified > 0) add("${report.creditCardBillsReclassified} transfer/bill(s) adjusted")
        }.joinToString(" · ")

        val notification = NotificationCompat.Builder(applicationContext, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Ledger Audit Complete")
            .setContentText(parts.ifBlank { "Your ledger is up to date." })
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        manager.notify(1042, notification)
    }
}

object LedgerAuditScheduler {
    private const val UNIQUE_WORK_NAME = "spendwell_nightly_ledger_audit"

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

        val constraintsBuilder = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            constraintsBuilder.setRequiresDeviceIdle(true)
        }

        val request = PeriodicWorkRequestBuilder<LedgerAuditWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setConstraints(constraintsBuilder.build())
            .build()

        workManager.enqueueUniquePeriodicWork(
            UNIQUE_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }
}

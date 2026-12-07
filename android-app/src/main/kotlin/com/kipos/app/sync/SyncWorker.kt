package com.kipos.app.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Implemented by `KiposApplication` (or test fixtures) so [SyncWorker] resolves [SyncManager]
 * without hard-coding UI/Application concrete classes.
 */
interface SyncManagerProvider {
    fun provideSyncManager(): SyncManager
}

/**
 * WorkManager worker running crash-recovery + [SyncManager.syncAll] in background or expedited
 * foreground mode (`FOREGROUND_SERVICE_DATA_SYNC`) for Transsion / Android 14+ reliability.
 */
class SyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val syncManager = resolveSyncManager(applicationContext)
            ?: return Result.failure()

        runCatching {
            setForeground(createForegroundInfo())
        }

        return try {
            syncManager.recoverCrashInFlightState()
            val outcome = syncManager.syncAll()
            if (outcome.hasTransientFailures && runAttemptCount < MAX_TRANSIENT_RETRIES) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (_: Exception) {
            if (runAttemptCount < MAX_TRANSIENT_RETRIES) {
                Result.retry()
            } else {
                Result.failure()
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo()

    private fun createForegroundInfo(): ForegroundInfo {
        ensureNotificationChannel(applicationContext)
        val notification = NotificationCompat.Builder(applicationContext, SYNC_CHANNEL_ID)
            .setContentTitle("Kipos eTIMS Sync")
            .setContentText("Syncing fiscal receipts and M-Pesa status")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                SYNC_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(SYNC_NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val PERIODIC_WORK_NAME = "kipos_periodic_etims_sync"
        const val IMMEDIATE_WORK_NAME = "kipos_immediate_etims_sync"
        const val SYNC_CHANNEL_ID = "kipos_sync_channel"
        const val SYNC_NOTIFICATION_ID = 4102
        const val MAX_TRANSIENT_RETRIES = 6

        @Volatile
        internal var overrideProvider: SyncManagerProvider? = null

        internal fun resolveSyncManager(context: Context): SyncManager? {
            overrideProvider?.let { return it.provideSyncManager() }
            val app = context.applicationContext
            return (app as? SyncManagerProvider)?.provideSyncManager()
        }

        fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return
                if (manager.getNotificationChannel(SYNC_CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        SYNC_CHANNEL_ID,
                        "Kipos eTIMS Sync",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "Background synchronization for KRA eTIMS receipts and M-Pesa payments"
                        setShowBadge(false)
                    }
                    manager.createNotificationChannel(channel)
                }
            }
        }
    }
}

object SyncScheduler {
    const val PERIODIC_INTERVAL_MINUTES = 15L
    const val INITIAL_BACKOFF_SECONDS = 30L

    fun buildPeriodicRequest(): PeriodicWorkRequest {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        return PeriodicWorkRequestBuilder<SyncWorker>(
            PERIODIC_INTERVAL_MINUTES,
            TimeUnit.MINUTES,
        )
            .setConstraints(constraints)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                INITIAL_BACKOFF_SECONDS,
                TimeUnit.SECONDS,
            )
            .build()
    }

    fun buildExpeditedOneTimeRequest(): OneTimeWorkRequest {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        return OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                INITIAL_BACKOFF_SECONDS,
                TimeUnit.SECONDS,
            )
            .build()
    }

    fun schedulePeriodicSync(context: Context) {
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            SyncWorker.PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            buildPeriodicRequest(),
        )
    }

    fun triggerImmediateSync(context: Context) {
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            SyncWorker.IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            buildExpeditedOneTimeRequest(),
        )
    }
}

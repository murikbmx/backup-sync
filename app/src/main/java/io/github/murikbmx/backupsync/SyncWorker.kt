package io.github.murikbmx.backupsync

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Syncing while the app is closed or in the background: the system wakes the app about every 15 minutes,
 * only on Wi-Fi, and puts these wake-ups together with those of other apps. It sends what changed in the
 * folder, takes what changed in the cloud, and the app sleeps again: no service and no notification.
 * While the app is on the screen the service does this at once, and this run does nothing.
 */
class SyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val context = applicationContext
        if (!SyncService.canRun(context) || SyncService.isRunning) return Result.success()
        try {
            synchronized(Sync.lock) {
                val up = Sync.upload(context)
                val down = Sync.refresh(context, afterUpload = true)
                if (up > 0) SyncLog.add(str(R.string.auto_uploaded, up))
                if (up + down > 0) SyncLog.changed()
            }
            lastError = null
        } catch (e: Exception) {
            // the next wake-up tries again; a lost network is not worth a word, other errors once per kind
            if (!SyncService.isOffline(e)) {
                val msg = SyncService.explain(e)
                if (msg != lastError) { lastError = msg; SyncLog.add(str(R.string.auto_error, msg)) }
            }
        }
        return Result.success()
    }

    companion object {
        private const val NAME = "sync"
        @Volatile private var lastError: String? = null

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}

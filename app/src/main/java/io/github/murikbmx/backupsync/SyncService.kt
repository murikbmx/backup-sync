package io.github.murikbmx.backupsync

import io.github.murikbmx.backupsync.core.WrongPasswordException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.content.ContextCompat
import io.github.murikbmx.backupsync.core.Mega
import io.github.murikbmx.backupsync.core.MegaWatch
import java.io.File

/**
 * Always on while a storage is set: a file put into the own subfolder goes to the storage a moment later,
 * and the files of the other systems show up as placeholders (checked every few minutes; the storage
 * cannot tell the phone about changes by itself).
 */
class SyncService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private val observers = ArrayList<FileObserver>()

    private val uploadTask = Runnable { upload() }
    private var refreshEvery = GITHUB_REFRESH_MS
    private val refreshTask = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, refreshEvery)
        }
    }
    private val quickRefresh = Runnable { refresh() }
    private var watch: MegaWatch? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("sync").also { it.start() }
        handler = Handler(thread.looper)
        createChannel()
        val n = notification(str(R.string.sync_on))
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        handler.post { watch() }
        // MEGA tells about changes at once; GitHub is asked every minute (unchanged answers cost nothing)
        val prefs = Prefs(this)
        val mega = if (prefs.storage == "mega") Mega.Session.decode(prefs.megaSession) else null
        if (mega != null) {
            refreshEvery = MEGA_REFRESH_MS
            watch = MegaWatch(mega) {
                handler.removeCallbacks(quickRefresh)
                handler.postDelayed(quickRefresh, 1_500) // one check for a burst of changes
            }.also { it.start() }
        }
        schedule(0) // catch up with what changed while the service was not running
        handler.post(refreshTask)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!canRun(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH) handler.post { refresh() }
        return START_STICKY
    }

    override fun onDestroy() {
        watch?.stop()
        watch = null
        observers.forEach { it.stopWatching() }
        observers.clear()
        thread.quitSafely()
        super.onDestroy()
    }

    /** One observer per folder of the own subfolder: FileObserver does not look into subfolders by itself */
    private fun watch() {
        observers.forEach { it.stopWatching() }
        observers.clear()
        if (!Sync.hasFilesAccess()) return
        Sync.prepareFolder()
        val dirs = Sync.ownDir.walkTopDown().filter { it.isDirectory }.toList()
        for (d in dirs) {
            val o = object : FileObserver(d, CLOSE_WRITE or MOVED_TO or CREATE or DELETE_SELF) {
                override fun onEvent(event: Int, path: String?) {
                    if (path != null && path.endsWith(".part")) return
                    val ev = event and ALL_EVENTS
                    if (ev == CREATE || ev == DELETE_SELF) {
                        // a new subfolder (or a removed one): watch the new set of folders
                        if (ev == DELETE_SELF || (path != null && File(d, path).isDirectory)) {
                            handler.post { watch() }
                        }
                        // a file is complete on CLOSE_WRITE; a new folder goes up as it is (an empty one too)
                        if (ev == CREATE && (path == null || !File(d, path).isDirectory)) return
                    }
                    schedule(DEBOUNCE_MS)
                }
            }
            o.startWatching()
            observers += o
        }
    }

    private fun schedule(delay: Long) {
        handler.removeCallbacks(uploadTask)
        handler.postDelayed(uploadTask, delay)
    }

    private fun upload() {
        if (!canRun(this)) {
            stopSelf()
            return
        }
        try {
            val n = Sync.upload(this)
            if (n > 0) SyncLog.add(str(R.string.auto_uploaded, n))
            update(str(R.string.sync_on))
        } catch (e: Exception) {
            fail(e)
            schedule(RETRY_MS)
        }
    }

    private fun refresh() {
        if (!canRun(this)) return
        try {
            Sync.refresh(this)
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun fail(e: Exception) {
        val msg = if (e is WrongPasswordException) str(R.string.password_mismatch) else e.message ?: e.javaClass.simpleName
        SyncLog.add(str(R.string.auto_error, msg))
        update(str(R.string.error_retry, msg))
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, str(R.string.auto_sync), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Backup Sync")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun update(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    companion object {
        private const val CHANNEL = "auto"
        private const val NOTIFICATION_ID = 1
        private const val DEBOUNCE_MS = 2_000L
        private const val RETRY_MS = 60_000L
        private const val GITHUB_REFRESH_MS = 60_000L
        private const val MEGA_REFRESH_MS = 10 * 60_000L
        private const val ACTION_REFRESH = "refresh"

        fun canRun(context: Context) = Prefs(context).configured && Sync.hasFilesAccess()

        fun start(context: Context) {
            if (!canRun(context)) return
            ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java))
        }

        /** After the storage or the password changed: everything is checked again */
        fun restart(context: Context) {
            stop(context)
            start(context)
        }

        /** Checks the other systems' files now (the app was opened) */
        fun refreshNow(context: Context) {
            if (!canRun(context)) return
            ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java).setAction(ACTION_REFRESH))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SyncService::class.java))
        }
    }
}

/** Starts auto sync again after a reboot or an app update */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SyncService.start(context)
    }
}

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
import android.database.ContentObserver
import android.provider.ContactsContract
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.content.ContextCompat
import java.io.File

/**
 * Auto sync: watches the backup folder and uploads shortly after a file appears or changes.
 * Also checks the whole folder (and the contacts) every hour, and retries after errors.
 */
class SyncService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private val observers = ArrayList<FileObserver>()
    private var contactsObserver: ContentObserver? = null

    private val syncTask = Runnable { sync() }
    private var period = PERIOD_MS
    private val periodicTask = object : Runnable {
        override fun run() {
            schedule(0)
            handler.postDelayed(this, period)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("sync").also { it.start() }
        handler = Handler(thread.looper)
        createChannel()
        val n = notification(intervalText(Prefs(this).interval))
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        val interval = Prefs(this).interval
        if (interval == 0) {
            // right after a change, plus a full check every hour (contacts, missed events)
            handler.post { watch() }
            watchContacts()
        } else {
            period = interval * 60_000L
        }
        handler.postDelayed(periodicTask, period)
        schedule(DEBOUNCE_MS) // catch up with what changed while the service was not running
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Prefs(this).autoSync) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        contactsObserver?.let { contentResolver.unregisterContentObserver(it) }
        contactsObserver = null
        observers.forEach { it.stopWatching() }
        observers.clear()
        thread.quitSafely()
        super.onDestroy()
    }

    /** One observer per folder: FileObserver does not look into subfolders by itself */
    private fun watch() {
        observers.forEach { it.stopWatching() }
        observers.clear()
        if (!Sync.hasFilesAccess()) return
        Sync.prepareFolder()
        // only the own subfolder: files that an import writes into the others are not uploaded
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
                        if (ev == CREATE) return // the file is complete on CLOSE_WRITE
                    }
                    schedule(DEBOUNCE_MS)
                }
            }
            o.startWatching()
            observers += o
        }
    }

    /** A new or edited contact is uploaded like a changed file (contacts.vcf is written on upload) */
    private fun watchContacts() {
        val prefs = Prefs(this)
        if (!prefs.withContacts) return
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val o = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                schedule(DEBOUNCE_MS)
            }
        }
        contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, o)
        contactsObserver = o
    }

    private fun schedule(delay: Long) {
        handler.removeCallbacks(syncTask)
        handler.postDelayed(syncTask, delay)
    }

    private fun sync() {
        val prefs = Prefs(this)
        if (!prefs.autoSync) {
            stopSelf()
            return
        }
        if (!prefs.configured) {
            update(str(R.string.no_repo))
            return
        }
        try {
            val n = Sync.upload(this, auto = true)
            if (n > 0) SyncLog.add(str(R.string.auto_uploaded, n))
            update(str(R.string.synced_at, prefs.lastSync.removePrefix("↑ "), intervalText(prefs.interval).lowercase()))
        } catch (e: Exception) {
            val msg = if (e is WrongPasswordException) str(R.string.password_mismatch) else e.message ?: e.javaClass.simpleName
            SyncLog.add(str(R.string.auto_error, msg))
            update(str(R.string.error_retry, msg))
            schedule(RETRY_MS)
        }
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
        private const val DEBOUNCE_MS = 15_000L
        private const val RETRY_MS = 5 * 60_000L
        private const val PERIOD_MS = 60 * 60_000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java))
        }

        /** Applies a new interval: the service reads it when it starts */
        fun restart(context: Context) {
            stop(context)
            start(context)
        }

        val INTERVALS = listOf(0, 15, 30, 60, 180, 360, 720, 1440)

        fun intervalText(minutes: Int): String = when {
            minutes == 0 -> str(R.string.interval_now)
            minutes < 60 -> str(R.string.interval_min, minutes)
            minutes == 60 -> str(R.string.interval_hour)
            minutes == 1440 -> str(R.string.interval_day)
            else -> str(R.string.interval_hours, minutes / 60)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SyncService::class.java))
        }
    }
}

/** Starts auto sync again after a reboot or an app update */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs(context).autoSync) SyncService.start(context)
    }
}

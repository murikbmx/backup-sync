package io.github.murikbmx.backupsync

import io.github.murikbmx.backupsync.core.SyncEngine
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
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.content.ContextCompat
import io.github.murikbmx.backupsync.core.Mega
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * On while the app is on the screen: a file put into the folder goes to the storage a moment later, and
 * what the computers changed shows up at once (MEGA tells about it on Wi-Fi) or within a minute (GitHub).
 * When the app goes to the background, what is going on is finished and the service ends with its
 * notification; from then on [SyncWorker] syncs about every 15 minutes on Wi-Fi. A service that stayed on
 * kept the mobile radio awake all day.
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
    private var mega: Mega.Session? = null
    private var listener: MegaListener? = null

    /** The app is on the screen; when it is not, the service finishes what is going on and ends */
    private var shown = false
    private val finishTask = Runnable { finish() }

    /** Something waits for Wi-Fi: automatic syncing does not use mobile data */
    @Volatile private var waitingUpload = false
    @Volatile private var waitingRefresh = false
    private var lastError: String? = null

    private fun onWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
                stopListening() // mobile data: no waiting for MEGA's news
                return
            }
            listen()
            if (!shown) return
            if (waitingUpload) schedule(1_000)
            if (waitingRefresh) { handler.removeCallbacks(quickRefresh); handler.postDelayed(quickRefresh, 1_000) }
        }

        override fun onLost(n: Network) = stopListening()
    }

    /** MEGA's news, only while the app is on the screen and the phone is on Wi-Fi (runs on the handler) */
    private fun listen() {
        val session = mega ?: return
        if (!shown || listener != null || !onWifi()) return
        listener = MegaListener(session) {
            handler.removeCallbacks(quickRefresh)
            handler.postDelayed(quickRefresh, 1_500) // one check for a burst of changes
        }.also { it.start() }
    }

    private fun stopListening() {
        listener?.stop()
        listener = null
    }

    /** The app came to the screen: everything at once again */
    private fun show() {
        handler.removeCallbacks(finishTask)
        if (shown) return
        shown = true
        listen()
        schedule(0)
        handler.removeCallbacks(refreshTask)
        handler.post(refreshTask)
    }

    /** The app left the screen; a moment later (a screen turned, another window of the app) the service ends */
    private fun hide() {
        if (!shown) return
        shown = false
        stopListening()
        handler.removeCallbacks(refreshTask)
        handler.removeCallbacks(quickRefresh)
        handler.removeCallbacks(finishTask)
        handler.postDelayed(finishTask, FINISH_DELAY_MS)
    }

    /** Sends what is still waiting (the handler runs it after what is going on), then the service ends */
    private fun finish() {
        if (shown) return
        if (handler.hasCallbacks(uploadTask)) {
            handler.removeCallbacks(uploadTask)
            if (onWifi()) upload()
        }
        if (shown) return
        instance = null
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("sync").also { it.start() }
        handler = Handler(thread.looper)
        createChannel()
        val n = notification(str(R.string.state_checking), str(R.string.sync_on))
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        instance = this
        handler.post { watch() }
        // a file going up: its percentage and "Cancel" in the notification
        SyncLog.onProgress = { text -> showProgress(text) }
        // MEGA tells about changes at once; GitHub is asked every minute (unchanged answers cost nothing)
        val prefs = Prefs(this)
        mega = if (prefs.storage == "mega") Mega.Session.decode(prefs.megaSession) else null
        if (mega != null) refreshEvery = MEGA_REFRESH_MS
        runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network, handler) }
        // catches up with what changed while the service was not running
        handler.post { if (BackupSyncApp.visible) show() else { schedule(0); handler.postDelayed(finishTask, FINISH_DELAY_MS) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!canRun(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH) handler.post { if (shown) refresh() else show() }
        if (intent?.action == ACTION_SHOW) handler.post { show() }
        // not through the handler: it is busy with the very upload being stopped
        if (intent?.action == ACTION_CANCEL) intent.getStringExtra(EXTRA_PATH)?.let { Sync.cancelUpload(it) }
        // not started again by the system after it is killed: SyncWorker syncs in the background
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network) }
        if (instance === this) instance = null
        SyncLog.onProgress = null
        listener?.stop()
        listener = null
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
            val o = object : FileObserver(d, CLOSE_WRITE or MOVED_TO or CREATE or DELETE_SELF or DELETE or MOVED_FROM) {
                override fun onEvent(event: Int, path: String?) {
                    if (path != null && (path.endsWith(".part") || path.endsWith(".cloud"))) return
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
        if (!onWifi()) {
            waitingUpload = true
            SyncLog.setWaitingWifi(true)
            update(str(R.string.state_wifi), str(R.string.waiting_wifi))
            return
        }
        waitingUpload = false
        SyncLog.setWaitingWifi(false)
        try {
            val n = synchronized(Sync.lock) { Sync.upload(this) }
            if (n > 0) { SyncLog.add(str(R.string.auto_uploaded, n)); SyncLog.changed() }
            offline = false
            update(str(R.string.state_synced), str(R.string.sync_on))
            clearError()
        } catch (e: Exception) {
            if (isOffline(e)) {
                waitingUpload = true // tried again as soon as the network is back, or in a moment anyway
                goneOffline()
                schedule(OFFLINE_RETRY_MS)
            } else {
                fail(e)
                schedule(RETRY_MS)
            }
        }
    }

    private fun refresh() {
        if (!canRun(this)) return
        if (!onWifi()) {
            waitingRefresh = true
            return
        }
        waitingRefresh = false
        try {
            if (synchronized(Sync.lock) { Sync.refresh(this) } > 0) SyncLog.changed()
            if (offline || lastError != null) { offline = false; update(str(R.string.state_synced), str(R.string.sync_on)) }
            clearError()
        } catch (e: Exception) {
            if (isOffline(e)) {
                waitingRefresh = true
                goneOffline()
            } else {
                fail(e)
            }
        }
    }

    @Volatile private var offline = false

    private fun goneOffline() {
        offline = true
        update(str(R.string.state_offline), str(R.string.offline_text))
    }

    private fun fail(e: Exception) {
        offline = false
        val msg = explain(e)
        update(str(R.string.state_error), str(R.string.error_retry, msg))
        // once per kind of error: the log, and a separate notice that is seen (the one above is silent)
        if (msg != lastError) {
            lastError = msg
            SyncLog.add(str(R.string.auto_error, msg))
            val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(this, ERRORS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(str(R.string.error_title))
                .setContentText(msg)
                .setStyle(Notification.BigTextStyle().bigText(msg))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            runCatching { getSystemService(NotificationManager::class.java).notify(ERROR_ID, n) }
        }
    }

    /** Things work again: the error notice goes */
    private fun clearError() {
        if (lastError == null) return
        lastError = null
        getSystemService(NotificationManager::class.java).cancel(ERROR_ID)
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, str(R.string.auto_sync), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(NotificationChannel(ERRORS, str(R.string.error_channel), NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun notification(title: String, text: String, cancelPath: String? = null, percent: Int = -1): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (percent >= 0) b.setProgress(100, percent, false)
        if (cancelPath != null) {
            val cancel = PendingIntent.getService(
                this, 3, Intent(this, SyncService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_PATH, cancelPath),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            b.addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, str(R.string.upload_cancel), cancel).build())
        }
        return b.build()
    }

    private var progressShown = 0L

    /** A file going up: its name, percentage and "Cancel"; back to the usual text when it is done */
    private fun showProgress(text: String?) {
        val path = SyncEngine.sendingNow
        if (text == null || !text.startsWith("↑ ") || path == null) {
            if (progressShown != 0L) { progressShown = 0L; update(str(R.string.state_synced), str(R.string.sync_on)) }
            return
        }
        val now = System.currentTimeMillis()
        if (now - progressShown < 1_000) return // the system drops notifications that come too often
        progressShown = now
        val percent = text.substringAfterLast("  ").removeSuffix("%").toIntOrNull() ?: -1
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(str(R.string.state_sending), text.removePrefix("↑ "), path, percent)) }
    }

    private fun update(title: String, text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(title, text))
    }

    companion object {
        private const val CHANNEL = "auto"
        private const val NOTIFICATION_ID = 1
        private const val ERRORS = "errors"
        private const val ERROR_ID = 2
        private const val DEBOUNCE_MS = 2_000L
        private const val RETRY_MS = 60_000L
        private const val OFFLINE_RETRY_MS = 30_000L
        private const val GITHUB_REFRESH_MS = 60_000L
        private const val MEGA_REFRESH_MS = 10 * 60_000L
        private const val FINISH_DELAY_MS = 3_000L
        private const val ACTION_REFRESH = "refresh"
        private const val ACTION_SHOW = "show"
        private const val ACTION_CANCEL = "cancel"
        private const val EXTRA_PATH = "path"

        @Volatile private var instance: SyncService? = null

        /** The service is on (the app is on the screen, or is finishing what it was doing) */
        val isRunning get() = instance != null

        fun canRun(context: Context) = Prefs(context).configured && Sync.hasFilesAccess()

        /** The app came to the screen (any of its windows) */
        fun appShown(context: Context) {
            if (!canRun(context)) return
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java).setAction(ACTION_SHOW))
            }
        }

        /** None of the app's windows is on the screen any more */
        fun appHidden() {
            val s = instance ?: return
            s.handler.post { s.hide() }
        }

        /** No network for a moment (Wi-Fi coming back, the servers not found): not worth a word in the log */
        fun isOffline(e: Throwable): Boolean {
            var c: Throwable? = e
            while (c != null) {
                if (c is UnknownHostException || c is ConnectException || c is NoRouteToHostException ||
                    c is SocketTimeoutException || c is SocketException) return true
                c = c.cause
            }
            return false
        }

        /** What went wrong, in words a person understands */
        fun explain(e: Exception): String {
            if (e is WrongPasswordException) return str(R.string.password_mismatch)
            val m = e.message ?: return str(R.string.error_unknown, e.javaClass.simpleName)
            return when {
                e is javax.net.ssl.SSLException -> str(R.string.error_secure)
                m.contains("ENOSPC") || m.contains("No space left", ignoreCase = true) -> str(R.string.error_no_space)
                m.contains("EACCES") || m.contains("Permission denied", ignoreCase = true) -> str(R.string.error_access)
                else -> m
            }
        }

        fun start(context: Context) {
            if (!canRun(context)) return
            SyncWorker.schedule(context)
            runCatching { ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java)) }
        }

        /** After the storage or the password changed: everything is checked again */
        fun restart(context: Context) {
            stop(context)
            start(context)
        }

        /** Checks the other systems' files now (the app was opened) */
        fun refreshNow(context: Context) {
            if (!canRun(context)) return
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java).setAction(ACTION_REFRESH))
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SyncService::class.java))
        }
    }
}

/** After a reboot or an app update: background syncing is on (no service until the app is opened) */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SyncWorker.schedule(context)
    }
}

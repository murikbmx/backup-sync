package io.github.murikbmx.backupsync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import io.github.murikbmx.backupsync.core.GitHubStorage
import io.github.murikbmx.backupsync.core.Mega
import io.github.murikbmx.backupsync.core.MegaStorage
import io.github.murikbmx.backupsync.core.Storage
import io.github.murikbmx.backupsync.core.SyncEngine
import java.io.File
import io.github.murikbmx.backupsync.core.GitHubException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class Prefs(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** A sealed value (see [Secrets]); one stored plain by an older version is sealed on first read */
    private fun secret(key: String): String {
        val raw = p.getString(key, "") ?: ""
        if (raw.startsWith(Secrets.PREFIX)) return Secrets.open(raw) ?: ""
        if (raw.isNotEmpty()) runCatching { p.edit().putString(key, Secrets.seal(raw)).apply() }
        return raw
    }

    private fun setSecret(key: String, value: String) {
        val stored = if (value.isEmpty()) "" else runCatching { Secrets.seal(value) }.getOrDefault(value)
        p.edit().putString(key, stored).apply()
    }

    var token: String
        get() = secret("token")
        set(v) = setSecret("token", v.trim())
    var repo: String
        get() = p.getString("repo", "") ?: ""
        set(v) = p.edit().putString("repo", v.trim().removePrefix("https://github.com/").trim('/')).apply()
    var password: String
        get() = secret("password")
        set(v) = setSecret("password", v)
    var lastSync: String
        get() = p.getString("last", "") ?: ""
        set(v) = p.edit().putString("last", v).apply()

    /** "github" or "mega" */
    var storage: String
        get() = p.getString("storage", "github") ?: "github"
        set(v) = p.edit().putString("storage", v).apply()
    /** MEGA session (sid + master key), not the password */
    var megaSession: String
        get() = secret("mega")
        set(v) = setSecret("mega", v)

    val configured
        get() = if (storage == "mega") Mega.Session.decode(megaSession) != null
        else token.isNotBlank() && repo.contains('/')
}

/** Log and status shared by the screen and the background service */
object SyncLog {
    private val main = Handler(Looper.getMainLooper())
    val lines = mutableStateListOf<String>()
    val lastSync = mutableStateOf("")
    val busy = mutableStateOf<String?>(null)
    /** Grows whenever the service sent or got something: the Cloud screen reads the storage again */
    val changes = mutableIntStateOf(0)
    /** Files wait for Wi-Fi to go up */
    val waitingWifi = mutableStateOf(false)

    fun add(line: String) = main.post {
        lines.add(0, "${time()}  $line")
        if (lines.size > 200) lines.removeRange(200, lines.size)
    }

    /** Percentage of a big file going up or down (null when it is done), for the notification */
    @Volatile var onProgress: ((String?) -> Unit)? = null

    fun setBusy(title: String?) = main.post { busy.value = title }
    fun setLast(text: String) = main.post { lastSync.value = text }
    fun changed() = main.post { changes.intValue++ }
    fun setWaitingWifi(waiting: Boolean) = main.post { waitingWifi.value = waiting }

    fun time(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
}

object Sync {
    const val FOLDER = "BackupSync"

    const val PLATFORM = "Android"

    /** The backup folder in the root of the shared storage, with the Android, Windows and Linux subfolders */
    val dir: File get() = File(Environment.getExternalStorageDirectory(), FOLDER)

    /** The folder the phone syncs (all of it): exports of the apps can go anywhere in it */
    val ownDir: File get() = dir

    fun hasFilesAccess() = Environment.isExternalStorageManager()

    /** No placeholders on the phone: what is only in the storage is shown on the Cloud screen of the app */
    private fun engine(context: Context? = null) =
        SyncEngine(dir, PLATFORM, context?.filesDir ?: File(dir, ".state")) { SyncLog.add(it) }.apply {
            placeholders = false
            progress = { what, done, total ->
                val text = if (done >= total) null else "$what  ${done * 100 / total}%"
                SyncLog.setBusy(text)
                SyncLog.onProgress?.invoke(text)
            }
        }

    /**
     * Stops sending [path] ("Docs/film.mkv"): it goes from the phone (only the copy in BackupSync, the original
     * the user picked stays where it was) and from the cloud. A file still waiting (for Wi-Fi, say) is removed now.
     */
    /** One sync at a time: the service (app on the screen) and the background run never overlap */
    val lock = Any()

    fun cancelUpload(path: String) {
        if (SyncEngine.cancelUpload(path)) return
        val f = File(dir, path)
        if (f.isFile && !f.delete()) return
        SyncLog.add(str(R.string.upload_cancelled, path))
        SyncLog.changed()
    }

    fun prepareFolder() {
        dir.mkdirs()
        engine().prepare()
        // the first version used "Backups": remove it if it was left empty
        val old = File(Environment.getExternalStorageDirectory(), "Backups")
        if (old.isDirectory && old.listFiles().isNullOrEmpty()) old.delete()
    }

    fun localFiles(): Map<String, File> = engine().localFiles()

    private fun storage(context: Context, prefs: Prefs): Storage {
        if (!prefs.configured) throw GitHubException(str(R.string.no_repo))
        if (prefs.storage == "mega") {
            val session = Mega.Session.decode(prefs.megaSession)!!
            return MegaStorage(Mega(session), session.email, context.cacheDir)
        }
        return GitHubStorage(prefs.token, prefs.repo)
    }

    /** Signs in to MEGA and keeps the session; throws a MegaException with code -26 when the 2FA code is needed */
    fun megaLogin(context: Context, email: String, password: String, code: String?) {
        SyncLog.setBusy(str(R.string.signing_in))
        try {
            val session = Mega().login(email, password, code)
            Prefs(context).megaSession = session.encode()
        } finally {
            SyncLog.setBusy(null)
        }
    }

    private fun now(): String = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date())

    /** Uploads new and changed files of the own subfolder. Returns the number uploaded. */
    fun upload(context: Context, auto: Boolean = true): Int {
        val prefs = Prefs(context)
        if (!prefs.configured) throw GitHubException(str(R.string.no_repo))
        if (!hasFilesAccess()) throw IOException(str(R.string.no_files_access))
        SyncLog.setBusy(str(if (auto) R.string.auto_sync else R.string.uploading))
        try {
            prepareFolder()
            if (engine(context).nothingToUpload()) {
                if (!auto) SyncLog.add(str(R.string.folder_empty, FOLDER))
                return 0
            }
            val n = engine(context).upload(storage(context, prefs), prefs.password, "Backup from ${Build.MODEL}, ${now()}")
            finish(prefs, "↑ ${now()}")
            return n
        } finally {
            SyncLog.setBusy(null)
        }
    }

    /** Placeholders for the computers' files, updates of downloaded ones. Returns the number of changes. */
    fun refresh(context: Context, afterUpload: Boolean = false): Int {
        val prefs = Prefs(context)
        prepareFolder()
        return engine(context).refresh(storage(context, prefs), prefs.password, afterUpload)
    }

    /** The backup path ("Windows/a.txt") of a placeholder or a downloaded file of a computer; null for others */
    fun cloudPath(file: File): String? = engine().cloudPath(file)

    fun info(context: Context, path: String): SyncEngine.CloudFile? = engine(context).info(storage(context, Prefs(context)), path)

    /** Downloads a file of a computer in place of its placeholder */
    fun fetch(context: Context, path: String): File {
        val prefs = Prefs(context)
        SyncLog.setBusy(str(R.string.downloading))
        try {
            return engine(context).fetch(storage(context, prefs), prefs.password, path)
        } finally {
            SyncLog.setBusy(null)
        }
    }

    fun freeUp(context: Context, path: String) = engine(context).freeUp(storage(context, Prefs(context)), path)

    /** Deletes a file of a computer from the storage and from the phone */
    fun delete(context: Context, path: String) =
        engine(context).delete(storage(context, Prefs(context)), path, "Deleted on ${Build.MODEL}: $path")

    /** What is in the trash of the storage, the newest first */
    fun trash(context: Context): List<SyncEngine.TrashItem> = engine(context).trash(storage(context, Prefs(context)))

    /** Puts files of the trash back where they were (they show on the Cloud screen) */
    fun restore(context: Context, ids: Collection<String>): Int {
        val prefs = Prefs(context)
        return engine(context).restore(storage(context, prefs), prefs.password, ids, "Restored on ${Build.MODEL}")
    }

    /** Deletes files of the trash for good; all of it if [ids] is null */
    fun purge(context: Context, ids: Collection<String>?): Int =
        engine(context).purge(storage(context, Prefs(context)), ids, "Trash emptied on ${Build.MODEL}")

    /** Everything in the storage, for the Cloud screen */
    fun index(context: Context): SyncEngine.CloudIndex = engine(context).index(storage(context, Prefs(context)))

    /** Downloads every file of a folder that is only in the storage */
    fun fetchFolder(context: Context, path: String): Int {
        val prefs = Prefs(context)
        SyncLog.setBusy(str(R.string.downloading))
        try {
            prepareFolder()
            return engine(context).fetchFolder(storage(context, prefs), prefs.password, path)
        } finally {
            SyncLog.setBusy(null)
        }
    }

    fun freeUpFolder(context: Context, path: String): Pair<Int, Int> = engine(context).freeUpFolder(storage(context, Prefs(context)), path)

    /** Deletes a folder with everything in it from the storage and from the phone */
    fun deleteFolder(context: Context, path: String) =
        engine(context).deleteFolder(storage(context, Prefs(context)), path, "Deleted on ${Build.MODEL}: $path/")

    /** Moves or renames a file or folder in the storage (and on the phone if it has it) */
    fun move(context: Context, from: String, to: String) =
        engine(context).move(storage(context, Prefs(context)), from, to, "Moved on ${Build.MODEL}: $from -> $to")

    fun createFolder(context: Context, path: String) =
        engine(context).createFolder(storage(context, Prefs(context)), path, "Folder on ${Build.MODEL}: $path")

    /** True if the repo holds encrypted files: importing needs the password */
    fun isEncrypted(context: Context): Boolean = engine(context).isEncrypted(storage(context, Prefs(context)))

    /** Downloads files missing or different on the phone. Returns the number downloaded. */
    fun download(context: Context, password: String?, platforms: Set<String>): Int {
        val prefs = Prefs(context)
        SyncLog.setBusy(str(R.string.importing))
        try {
            prepareFolder()
            val n = engine(context).download(storage(context, prefs), password, platforms)
            finish(prefs, "↓ ${now()}")
            return n
        } finally {
            SyncLog.setBusy(null)
        }
    }

    private fun finish(prefs: Prefs, text: String) {
        prefs.lastSync = text
        SyncLog.setLast(text)
    }
}

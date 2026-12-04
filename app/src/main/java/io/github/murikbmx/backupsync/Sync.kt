package io.github.murikbmx.backupsync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import io.github.murikbmx.backupsync.core.SyncEngine
import java.io.File
import io.github.murikbmx.backupsync.core.GitHubException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class Prefs(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var token: String
        get() = p.getString("token", "") ?: ""
        set(v) = p.edit().putString("token", v.trim()).apply()
    var repo: String
        get() = p.getString("repo", "") ?: ""
        set(v) = p.edit().putString("repo", v.trim().removePrefix("https://github.com/").trim('/')).apply()
    var password: String
        get() = p.getString("password", "") ?: ""
        set(v) = p.edit().putString("password", v).apply()
    var withContacts: Boolean
        get() = p.getBoolean("contacts", true)
        set(v) = p.edit().putBoolean("contacts", v).apply()
    var autoSync: Boolean
        get() = p.getBoolean("auto", false)
        set(v) = p.edit().putBoolean("auto", v).apply()
    /** auto sync interval in minutes, 0: right after a file changes */
    var interval: Int
        get() = p.getInt("interval", 0)
        set(v) = p.edit().putInt("interval", v).apply()
    var lastSync: String
        get() = p.getString("last", "") ?: ""
        set(v) = p.edit().putString("last", v).apply()

    val configured get() = token.isNotBlank() && repo.contains('/')
}

/** Log and status shared by the screen and the background service */
object SyncLog {
    private val main = Handler(Looper.getMainLooper())
    val lines = mutableStateListOf<String>()
    val lastSync = mutableStateOf("")
    val busy = mutableStateOf<String?>(null)

    fun add(line: String) = main.post {
        lines.add(0, "${time()}  $line")
        if (lines.size > 200) lines.removeRange(200, lines.size)
    }

    fun setBusy(title: String?) = main.post { busy.value = title }
    fun setLast(text: String) = main.post { lastSync.value = text }

    fun time(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
}

object Sync {
    const val FOLDER = "BackupSync"

    const val PLATFORM = "Android"

    /** The backup folder in the root of the shared storage, with the Android, Windows and Linux subfolders */
    val dir: File get() = File(Environment.getExternalStorageDirectory(), FOLDER)

    /** The subfolder the phone uploads: exports of the apps go here */
    val ownDir: File get() = File(dir, PLATFORM)

    fun hasFilesAccess() = Environment.isExternalStorageManager()

    private fun engine(context: Context? = null) =
        SyncEngine(dir, PLATFORM, context?.filesDir ?: File(dir, ".state")) { SyncLog.add(it) }

    fun prepareFolder() {
        dir.mkdirs()
        engine().prepare()
        // the first version used "Backups": remove it if it was left empty
        val old = File(Environment.getExternalStorageDirectory(), "Backups")
        if (old.isDirectory && old.listFiles().isNullOrEmpty()) old.delete()
    }

    fun localFiles(): Map<String, File> = engine().localFiles()

    private fun settings(prefs: Prefs) = SyncEngine.Settings(prefs.token, prefs.repo, prefs.password)

    private fun now(): String = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date())

    private fun contactsAllowed(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** Saves the contacts, then uploads new and changed files. Returns the number uploaded. */
    fun upload(context: Context, auto: Boolean = false): Int {
        val prefs = Prefs(context)
        if (!prefs.configured) throw GitHubException(str(R.string.no_repo))
        if (!hasFilesAccess()) throw IOException(str(R.string.no_files_access))
        SyncLog.setBusy(str(if (auto) R.string.auto_sync else R.string.uploading))
        try {
            prepareFolder()
            if (prefs.withContacts && contactsAllowed(context)) {
                val n = Contacts.export(context, File(ownDir, Contacts.FILE_NAME))
                if (!auto) SyncLog.add(str(R.string.contacts_saved, n))
            }
            if (localFiles().isEmpty()) {
                if (!auto) SyncLog.add(str(R.string.folder_empty, "$FOLDER/$PLATFORM"))
                return 0
            }
            val n = engine(context).upload(settings(prefs), "Backup from ${Build.MODEL}, ${now()}")
            finish(prefs, "↑ ${now()}")
            return n
        } finally {
            SyncLog.setBusy(null)
        }
    }

    /** True if the repo holds encrypted files: importing needs the password */
    fun isEncrypted(context: Context): Boolean = engine(context).isEncrypted(settings(Prefs(context)))

    /** Downloads files missing or different on the phone. Returns the number downloaded. */
    fun download(context: Context, password: String?): Int {
        val prefs = Prefs(context)
        SyncLog.setBusy(str(R.string.importing))
        try {
            prepareFolder()
            val n = engine(context).download(settings(prefs), password)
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

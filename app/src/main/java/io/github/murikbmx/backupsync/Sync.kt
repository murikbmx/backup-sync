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
import org.json.JSONObject
import java.io.File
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

    /** The backup folder in the root of the shared storage */
    val dir: File get() = File(Environment.getExternalStorageDirectory(), FOLDER)

    private val lock = Any()

    fun hasFilesAccess() = Environment.isExternalStorageManager()

    fun prepareFolder() {
        dir.mkdirs()
        // the first version used "Backups": remove it if it was left empty
        val old = File(Environment.getExternalStorageDirectory(), "Backups")
        if (old.isDirectory && old.listFiles().isNullOrEmpty()) old.delete()
    }

    fun localFiles(): Map<String, File> {
        val d = dir
        return d.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".part") }
            .associateBy { it.relativeTo(d).invariantSeparatorsPath }
    }

    private fun now(): String = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date())

    /**
     * What was last synced, per local path: hash of the plain file and blob sha of its encrypted copy in the repo.
     * Encrypted copies differ on every upload (random IV), so plain hashes are compared through this.
     */
    private class State(context: Context, repo: String) {
        private val file = File(context.filesDir, "state-" + repo.replace('/', '_') + ".json")
        private val json = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }
        fun plain(path: String): String? = json.optJSONObject(path)?.optString("plain")
        fun remote(path: String): String? = json.optJSONObject(path)?.optString("remote")
        fun put(path: String, plain: String, remote: String) {
            json.put(path, JSONObject().put("plain", plain).put("remote", remote))
        }
        fun save() = file.writeText(json.toString())
    }

    private fun contactsAllowed(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** Uploads new and changed files. Files deleted on the phone stay in the repo. Returns the number uploaded. */
    fun upload(context: Context, auto: Boolean = false): Int = synchronized(lock) {
        val prefs = Prefs(context)
        if (!prefs.configured) throw GitHubException(str(R.string.no_repo))
        if (!hasFilesAccess()) throw IOException(str(R.string.no_files_access))
        SyncLog.setBusy(str(if (auto) R.string.auto_sync else R.string.uploading))
        try {
            prepareFolder()
            if (prefs.withContacts && contactsAllowed(context)) {
                val n = Contacts.export(context, File(dir, Contacts.FILE_NAME))
                if (!auto) SyncLog.add(str(R.string.contacts_saved, n))
            }
            val local = localFiles()
            if (local.isEmpty()) {
                if (!auto) SyncLog.add(str(R.string.folder_empty, FOLDER))
                return 0
            }
            val gh = GitHub(prefs.token, prefs.repo)
            val head = gh.head()
            val remote = gh.files(head)
            val entries = ArrayList<GitHub.Entry>()
            val password = prefs.password

            if (password.isEmpty()) {
                for ((path, file) in local) {
                    if (remote[path] == GitHub.blobSha(file)) continue
                    if (tooBig(path, file)) continue
                    SyncLog.add("↑ $path")
                    entries += GitHub.Entry(path, gh.createBlob(file.readBytes()))
                }
            } else {
                val metaSha = remote[Crypto.META_FILE]
                val key = if (metaSha != null) {
                    // the password must be the one the repo was encrypted with
                    Crypto.key(password, gh.blob(metaSha).decodeToString())
                } else {
                    Crypto.newKey(password).also {
                        entries += GitHub.Entry(Crypto.META_FILE, gh.createBlob(it.meta.toString(2).toByteArray()))
                    }
                }
                val state = State(context, prefs.repo)
                val done = ArrayList<Triple<String, String, String>>()
                for ((path, file) in local) {
                    val plain = GitHub.blobSha(file)
                    val remotePath = path + Crypto.SUFFIX
                    if (state.plain(path) == plain && remote[remotePath] != null && remote[remotePath] == state.remote(path)) continue
                    if (tooBig(path, file)) continue
                    SyncLog.add("↑ $path 🔒")
                    val sha = gh.createBlob(Crypto.encrypt(file.readBytes(), key.spec))
                    entries += GitHub.Entry(remotePath, sha)
                    done += Triple(path, plain, sha)
                }
                if (entries.isNotEmpty()) {
                    gh.commit(head, entries, "Backup from ${Build.MODEL}, ${now()}")
                    done.forEach { (p, plain, sha) -> state.put(p, plain, sha) }
                    state.save()
                    entries.clear() // committed
                    finish(prefs, "↑ ${now()}")
                    return done.size
                }
            }
            if (entries.isNotEmpty()) gh.commit(head, entries, "Backup from ${Build.MODEL}, ${now()}")
            finish(prefs, "↑ ${now()}")
            entries.size
        } finally {
            SyncLog.setBusy(null)
        }
    }

    /** True if the repo holds encrypted files: importing needs the password */
    fun isEncrypted(context: Context): Boolean {
        val prefs = Prefs(context)
        val gh = GitHub(prefs.token, prefs.repo)
        return gh.files(gh.head()).containsKey(Crypto.META_FILE)
    }

    /** Downloads files missing or different on the phone. Other local files are kept. Returns the number downloaded. */
    fun download(context: Context, password: String?): Int = synchronized(lock) {
        val prefs = Prefs(context)
        if (!prefs.configured) throw GitHubException(str(R.string.no_repo))
        SyncLog.setBusy(str(R.string.importing))
        try {
            prepareFolder()
            val d = dir
            val gh = GitHub(prefs.token, prefs.repo)
            val remote = gh.files(gh.head())
            val key = remote[Crypto.META_FILE]?.let { metaSha ->
                if (password.isNullOrEmpty()) throw WrongPasswordException()
                Crypto.key(password, gh.blob(metaSha).decodeToString())
            }
            val state = State(context, prefs.repo)
            var n = 0
            for ((remotePath, sha) in remote) {
                if (remotePath == "README.md" || remotePath == Crypto.META_FILE) continue
                val encrypted = remotePath.endsWith(Crypto.SUFFIX) && key != null
                val path = if (encrypted) remotePath.removeSuffix(Crypto.SUFFIX) else remotePath
                val file = File(d, path)
                if (!file.canonicalPath.startsWith(d.canonicalPath + File.separator)) continue
                if (file.isFile) {
                    val local = GitHub.blobSha(file)
                    if (!encrypted && local == sha) continue
                    if (encrypted && state.remote(path) == sha && state.plain(path) == local) continue
                }
                SyncLog.add("↓ $path" + if (encrypted) " 🔓" else "")
                val data = gh.blob(sha)
                val bytes = if (encrypted) Crypto.decrypt(data, key!!.spec) else data
                write(file, bytes)
                if (encrypted) state.put(path, GitHub.blobSha(bytes), sha)
                n++
            }
            state.save()
            finish(prefs, "↓ ${now()}")
            n
        } finally {
            SyncLog.setBusy(null)
        }
    }

    private fun tooBig(path: String, file: File): Boolean {
        if (file.length() <= MAX_FILE) return false
        SyncLog.add(str(R.string.skipped_big, path, MAX_FILE / 1024 / 1024))
        return true
    }

    private fun write(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".part")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException(str(R.string.cant_write, file.path))
        }
    }

    private fun finish(prefs: Prefs, text: String) {
        prefs.lastSync = text
        SyncLog.setLast(text)
    }

    private const val MAX_FILE = 50L * 1024 * 1024
}

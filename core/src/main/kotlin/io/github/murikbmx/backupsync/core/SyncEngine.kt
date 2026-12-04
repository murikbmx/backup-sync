package io.github.murikbmx.backupsync.core

import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Syncs a folder with the backup repo. The folder and the repo have one subfolder per system
 * (Android, Windows, Linux): a device uploads only the subfolder of its own [platform] and downloads all of them.
 * Uploads add or replace files (files deleted locally stay in the repo), downloads fetch what is missing
 * or different (other local files stay). With a password, files are stored encrypted as "<path>.enc", see [Crypto].
 *
 * @param root the local backup folder, holding the Android, Windows and Linux subfolders
 * @param stateDir where the per-repo sync state is kept (hashes of what was last synced)
 */
class SyncEngine(
    private val root: File,
    private val platform: String,
    private val stateDir: File,
    private val log: (String) -> Unit,
) {
    /** The subfolder this device uploads */
    val dir: File get() = File(root, platform)

    /** Creates the three subfolders; files of the first versions, kept in the root, move into the own one */
    fun prepare() {
        for (p in PLATFORMS) File(root, p).mkdirs()
        root.listFiles()?.filter { it.isFile && !it.name.startsWith(".") && !it.name.endsWith(".part") }?.forEach { f ->
            val target = File(dir, f.name)
            if (!target.exists()) f.renameTo(target)
        }
    }

    class Settings(val token: String, val repo: String, val password: String) {
        val configured get() = token.isNotBlank() && repo.contains('/')
    }

    /** Files of the own subfolder, by their path in the repo ("Android/contacts.vcf") */
    fun localFiles(): Map<String, File> {
        val d = dir
        if (!d.isDirectory) return emptyMap()
        return d.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".part") }
            .associateBy { "$platform/" + it.relativeTo(d).invariantSeparatorsPath }
    }

    /**
     * What was last synced, per local path: hash of the plain file and blob sha of its encrypted copy in the repo.
     * Encrypted copies differ on every upload (random IV), so plain hashes are compared through this.
     */
    private class State(stateDir: File, repo: String) {
        private val file = File(stateDir, "state-" + repo.replace('/', '_') + ".json")
        private val json = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }
        fun plain(path: String): String? = json.optJSONObject(path)?.optString("plain")
        fun remote(path: String): String? = json.optJSONObject(path)?.optString("remote")
        fun put(path: String, plain: String, remote: String) {
            json.put(path, JSONObject().put("plain", plain).put("remote", remote))
        }
        fun save() {
            file.parentFile?.mkdirs()
            file.writeText(json.toString())
        }
    }

    /** Returns the number of files uploaded; 0 if everything is up to date or the folder is empty */
    fun upload(s: Settings, message: String): Int = synchronized(LOCK) {
        if (!s.configured) throw GitHubException(t("no_repo"))
        prepare()
        val local = localFiles()
        if (local.isEmpty()) return 0
        val gh = GitHub(s.token, s.repo)
        val head = gh.head()
        val remote = gh.files(head)
        val entries = ArrayList<GitHub.Entry>()

        if (s.password.isEmpty()) {
            for ((path, file) in local) {
                if (remote[path] == GitHub.blobSha(file)) continue
                if (tooBig(path, file)) continue
                log("↑ $path")
                entries += GitHub.Entry(path, gh.createBlob(file.readBytes()))
            }
            val n = entries.size
            entries += legacy(remote, local.keys)
            if (entries.isNotEmpty()) gh.commit(head, entries, message)
            return n
        }

        val metaSha = remote[Crypto.META_FILE]
        val key = if (metaSha != null) {
            // the password must be the one the repo was encrypted with
            Crypto.key(s.password, gh.blob(metaSha).decodeToString())
        } else {
            Crypto.newKey(s.password).also {
                entries += GitHub.Entry(Crypto.META_FILE, gh.createBlob(it.meta.toString(2).toByteArray()))
            }
        }
        val state = State(stateDir, s.repo)
        val done = ArrayList<Triple<String, String, String>>()
        for ((path, file) in local) {
            val plain = GitHub.blobSha(file)
            val remotePath = path + Crypto.SUFFIX
            if (state.plain(path) == plain && remote[remotePath] != null && remote[remotePath] == state.remote(path)) continue
            if (tooBig(path, file)) continue
            log("↑ $path 🔒")
            val sha = gh.createBlob(Crypto.encrypt(file.readBytes(), key.spec))
            entries += GitHub.Entry(remotePath, sha)
            done += Triple(path, plain, sha)
        }
        entries += legacy(remote, local.keys.map { it + Crypto.SUFFIX }.toSet())
        if (entries.isEmpty()) return 0
        gh.commit(head, entries, message)
        done.forEach { (p, plain, sha) -> state.put(p, plain, sha) }
        state.save()
        return done.size
    }

    /**
     * Removals of files that the first versions kept in the root of the repo,
     * once the own subfolder holds them (after the move done by [prepare])
     */
    private fun legacy(remote: Map<String, String>, uploaded: Set<String>): List<GitHub.Entry> =
        remote.keys
            .filter { p -> '/' !in p && p != "README.md" && p != Crypto.META_FILE }
            .filter { p -> "$platform/$p" in uploaded || "$platform/$p" in remote }
            .map { GitHub.Entry(it, null) }

    /** True if the repo holds encrypted files: downloading needs the password */
    fun isEncrypted(s: Settings): Boolean {
        if (!s.configured) throw GitHubException(t("no_repo"))
        val gh = GitHub(s.token, s.repo)
        return gh.files(gh.head()).containsKey(Crypto.META_FILE)
    }

    /** Returns the number of files downloaded. [password] is needed only for an encrypted repo. */
    fun download(s: Settings, password: String?): Int = synchronized(LOCK) {
        if (!s.configured) throw GitHubException(t("no_repo"))
        prepare()
        val gh = GitHub(s.token, s.repo)
        val remote = gh.files(gh.head())
        val key = remote[Crypto.META_FILE]?.let { metaSha ->
            if (password.isNullOrEmpty()) throw WrongPasswordException()
            Crypto.key(password, gh.blob(metaSha).decodeToString())
        }
        val state = State(stateDir, s.repo)
        val rootPath = root.canonicalPath + File.separator
        var n = 0
        for ((remotePath, sha) in remote) {
            if (remotePath == "README.md" || remotePath == Crypto.META_FILE) continue
            val encrypted = remotePath.endsWith(Crypto.SUFFIX) && key != null
            val path = if (encrypted) remotePath.removeSuffix(Crypto.SUFFIX) else remotePath
            // every subfolder comes down; files the first versions kept in the root go to the own one
            val file = if ('/' in path) File(root, path) else File(dir, path)
            if (!file.canonicalPath.startsWith(rootPath)) continue
            if (file.isFile) {
                val local = GitHub.blobSha(file)
                if (!encrypted && local == sha) continue
                if (encrypted && state.remote(path) == sha && state.plain(path) == local) continue
            }
            log("↓ $path" + if (encrypted) " 🔓" else "")
            val data = gh.blob(sha)
            val bytes = if (encrypted) Crypto.decrypt(data, key!!.spec) else data
            write(file, bytes)
            if (encrypted) state.put(path, GitHub.blobSha(bytes), sha)
            n++
        }
        state.save()
        return n
    }

    private fun tooBig(path: String, file: File): Boolean {
        if (file.length() <= MAX_FILE) return false
        log(t("skipped_big", path, MAX_FILE / 1024 / 1024))
        return true
    }

    private fun write(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".part")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException(t("cant_write", file.path))
        }
    }

    companion object {
        const val MAX_FILE = 50L * 1024 * 1024
        val PLATFORMS = listOf("Android", "Windows", "Linux")
        private val LOCK = Any()
    }
}

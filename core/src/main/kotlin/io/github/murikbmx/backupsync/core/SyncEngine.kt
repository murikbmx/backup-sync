package io.github.murikbmx.backupsync.core

import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Syncs a folder with the backup storage (a GitHub repo or a MEGA folder). Both have one subfolder per system
 * (Android, Windows, Linux): a device uploads only the subfolder of its own [platform] and downloads the chosen ones.
 * Uploads add or replace files (files deleted locally stay in the backup), downloads fetch what is missing
 * or different (other local files stay). With a password, files are stored encrypted as "<path>.enc", see [Crypto].
 *
 * @param root the local backup folder, holding the Android, Windows and Linux subfolders
 * @param stateDir where the sync state is kept (hashes of what was last synced)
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

    /** Files of the own subfolder, by their path in the backup ("Android/contacts.vcf") */
    fun localFiles(): Map<String, File> {
        val d = dir
        if (!d.isDirectory) return emptyMap()
        return d.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".part") }
            .associateBy { "$platform/" + it.relativeTo(d).invariantSeparatorsPath }
    }

    /**
     * What was last synced, per local path: hash of the plain file and hash of its encrypted copy in the backup.
     * Encrypted copies differ on every upload (random IV), so plain hashes are compared through this.
     */
    private class State(stateDir: File, name: String) {
        private val file = File(stateDir, "$name.json")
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
    fun upload(storage: Storage, password: String, message: String): Int = synchronized(LOCK) {
        prepare()
        val local = localFiles()
        if (local.isEmpty()) return 0
        val remote = storage.list()
        val batch = storage.begin()

        if (password.isEmpty()) {
            var n = 0
            for ((path, file) in local) {
                if (remote[path]?.sha == GitHub.blobSha(file)) continue
                if (tooBig(path, file)) continue
                log("↑ $path")
                batch.put(path, file.readBytes())
                n++
            }
            legacy(remote, local.keys).forEach(batch::delete)
            batch.commit(message)
            return n
        }

        val meta = remote[Crypto.META_FILE]
        val key = if (meta != null) {
            // the password must be the one the backup was encrypted with
            Crypto.key(password, storage.read(meta).decodeToString())
        } else {
            Crypto.newKey(password).also { batch.put(Crypto.META_FILE, it.meta.toString(2).toByteArray()) }
        }
        val state = State(stateDir, storage.stateName)
        var n = 0
        for ((path, file) in local) {
            val plain = GitHub.blobSha(file)
            val remotePath = path + Crypto.SUFFIX
            val stored = remote[remotePath]?.sha
            if (state.plain(path) == plain && stored != null && stored == state.remote(path)) continue
            if (tooBig(path, file)) continue
            log("↑ $path 🔒")
            val bytes = Crypto.encrypt(file.readBytes(), key.spec)
            batch.put(remotePath, bytes)
            state.put(path, plain, GitHub.blobSha(bytes))
            n++
        }
        legacy(remote, local.keys.map { it + Crypto.SUFFIX }.toSet()).forEach(batch::delete)
        batch.commit(message)
        state.save()
        return n
    }

    /**
     * Files that the first versions kept in the root of the repo, once the own subfolder holds them
     * (after the move done by [prepare])
     */
    private fun legacy(remote: Map<String, Storage.Remote>, uploaded: Set<String>): List<String> =
        remote.keys
            .filter { p -> '/' !in p && p != "README.md" && p != Crypto.META_FILE }
            .filter { p -> "$platform/$p" in uploaded || "$platform/$p" in remote }

    /** True if the backup holds encrypted files: downloading needs the password */
    fun isEncrypted(storage: Storage): Boolean = storage.list().containsKey(Crypto.META_FILE)

    /**
     * Returns the number of files downloaded. [password] is needed only for an encrypted backup.
     * [platforms]: the subfolders to download (all by default).
     */
    fun download(storage: Storage, password: String?, platforms: Set<String> = PLATFORMS.toSet()): Int = synchronized(LOCK) {
        prepare()
        val remote = storage.list()
        val key = remote[Crypto.META_FILE]?.let { meta ->
            if (password.isNullOrEmpty()) throw WrongPasswordException()
            Crypto.key(password, storage.read(meta).decodeToString())
        }
        val state = State(stateDir, storage.stateName)
        val rootPath = root.canonicalPath + File.separator
        var n = 0
        for ((remotePath, stored) in remote) {
            if (remotePath == "README.md" || remotePath == Crypto.META_FILE) continue
            val encrypted = remotePath.endsWith(Crypto.SUFFIX) && key != null
            val path = if (encrypted) remotePath.removeSuffix(Crypto.SUFFIX) else remotePath
            // files the first versions kept in the root go to the own subfolder
            val sub = if ('/' in path) path.substringBefore('/') else platform
            if (sub in PLATFORMS && sub !in platforms) continue
            val file = if ('/' in path) File(root, path) else File(dir, path)
            if (!file.canonicalPath.startsWith(rootPath)) continue
            if (file.isFile) {
                val local = GitHub.blobSha(file)
                if (!encrypted && local == stored.sha) continue
                if (encrypted && state.remote(path) == stored.sha && state.plain(path) == local) continue
            }
            log("↓ $path" + if (encrypted) " 🔓" else "")
            val data = storage.read(stored)
            val bytes = if (encrypted) Crypto.decrypt(data, key!!.spec) else data
            write(file, bytes)
            if (encrypted) state.put(path, GitHub.blobSha(bytes), stored.sha)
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

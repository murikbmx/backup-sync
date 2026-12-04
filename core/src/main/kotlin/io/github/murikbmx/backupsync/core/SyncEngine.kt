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
            .filter { it.isFile && !it.name.endsWith(".part") && !isPlaceholder(it) }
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

    // -------------------- placeholders: files that are only in the storage --------------------

    /**
     * A file in the storage; [path] is the plain one ("Windows/Documents/a.txt"). Files of every subfolder:
     * those of the own one that are not on the device (a new device, a file deleted here) are shown too.
     */
    class CloudFile(val path: String, val stored: String, internal val remote: Storage.Remote, val encrypted: Boolean) {
        val name: String get() = path.substringAfterLast('/')
        val platform: String get() = path.substringBefore('/')
        /** plain size, -1 if unknown */
        val size: Long get() = if (remote.size < 0) -1 else if (encrypted) maxOf(0, remote.size - Crypto.OVERHEAD) else remote.size
    }

    private fun cloudFiles(remote: Map<String, Storage.Remote>): Map<String, CloudFile> {
        val encryptedBackup = remote.containsKey(Crypto.META_FILE)
        val out = HashMap<String, CloudFile>()
        for ((stored, r) in remote) {
            if ('/' !in stored || stored.substringBefore('/') !in PLATFORMS) continue
            val encrypted = encryptedBackup && stored.endsWith(Crypto.SUFFIX)
            val path = if (encrypted) stored.removeSuffix(Crypto.SUFFIX) else stored
            if (path.endsWith(".part") || path.endsWith(PLACEHOLDER)) continue
            out[path] = CloudFile(path, stored, r, encrypted)
        }
        return out
    }

    private fun placeholderOf(path: String) = File(root, path + PLACEHOLDER)

    /** The path in the backup ("Windows/a.txt") of a file in the backup folder or of its placeholder; null outside */
    fun cloudPath(file: File): String? {
        val rootPath = root.canonicalFile.toPath()
        val f = file.canonicalFile.toPath()
        if (!f.startsWith(rootPath)) return null
        val rel = rootPath.relativize(f).toString().replace(File.separatorChar, '/').removeSuffix(PLACEHOLDER)
        if ('/' !in rel || rel.substringBefore('/') !in PLATFORMS) return null
        return rel
    }

    /** A placeholder: "<name>.cloud" holding [PLACEHOLDER_TEXT] (or nothing, as the first versions wrote them) */
    fun isPlaceholder(file: File): Boolean {
        if (!file.name.endsWith(PLACEHOLDER) || !file.isFile) return false
        val len = file.length()
        return len == 0L || (len == PLACEHOLDER_BYTES.size.toLong() && file.readBytes().contentEquals(PLACEHOLDER_BYTES))
    }

    /**
     * Writes a placeholder. Not empty: GNOME takes any empty file for an "empty document" whatever its name,
     * and would open it in a text editor instead of the app; the text also explains it if that happens.
     */
    private fun writePlaceholder(ph: File) {
        ph.parentFile?.mkdirs()
        ph.writeBytes(PLACEHOLDER_BYTES)
    }

    private fun reportOnce(path: String, text: String) {
        if (reported.add(path)) log(text)
    }

    /**
     * Shows what is only in the storage: a small "<name>.cloud" for every such file, of the other systems
     * and of the own subfolder; removes placeholders of files gone from the storage; updates downloaded files
     * of the other systems that changed there (the own ones are uploaded from here instead).
     * A file that fails (a name this system does not allow, a download error) is skipped, not the rest.
     * Returns the number of files that changed on the device.
     */
    fun refresh(storage: Storage, password: String): Int = synchronized(LOCK) {
        dir.mkdirs()
        val remote = storage.list()
        val cloud = cloudFiles(remote)
        val state = State(stateDir, storage.stateName)
        var key: Crypto.Key? = null
        val rootPath = root.canonicalPath + File.separator
        var n = 0
        for ((path, cf) in cloud) {
            val bad = badName(path)
            if (bad != null) {
                reportOnce(path, t("cloud_bad_name", path, bad))
                continue
            }
            try {
                val real = File(root, path)
                if (!real.canonicalPath.startsWith(rootPath)) continue
                val ph = placeholderOf(path)
                if (real.isFile) {
                    if (ph.isFile) ph.delete()
                    if (cf.platform == platform) continue // the device has it: uploads keep the storage up to date
                    val changed = if (cf.encrypted) state.remote(path) != cf.remote.sha else GitHub.blobSha(real) != cf.remote.sha
                    if (!changed) continue
                    if (cf.encrypted) {
                        if (password.isEmpty()) continue
                        key = key ?: Crypto.key(password, storage.read(remote[Crypto.META_FILE]!!).decodeToString())
                    }
                    fetch(storage, cf, key, real, state)
                    n++
                } else if (!ph.exists() || (ph.isFile && ph.length() == 0L)) {
                    writePlaceholder(ph)
                    n++
                }
            } catch (e: WrongPasswordException) {
                throw e
            } catch (e: Exception) {
                reportOnce(path, t("cloud_skipped", path, e.message ?: e.javaClass.simpleName))
            }
        }
        for (p in PLATFORMS) {
            File(root, p).walkTopDown().filter { isPlaceholder(it) }.forEach { ph ->
                val path = cloudPath(ph)
                if (path == null || path !in cloud) { ph.delete(); n++ }
            }
        }
        state.save()
        return n
    }

    /**
     * Why this system cannot have a file of that path, or null. Windows does not allow some characters,
     * names such as CON or NUL, and names ending with a dot or a space; a ':' would even write into
     * a hidden stream of another file.
     */
    private fun badName(path: String): String? {
        if (File.separatorChar != '\\') return null
        for (seg in path.split('/')) {
            seg.firstOrNull { it in "<>:\"|?*\\" || it.code < 32 }?.let { return "'$it'" }
            if (seg.endsWith('.') || seg.endsWith(' ')) return t("cloud_bad_end")
            if (seg.substringBefore('.').uppercase() in RESERVED) return seg.substringBefore('.')
        }
        return null
    }

    private fun fetch(storage: Storage, cf: CloudFile, key: Crypto.Key?, target: File, state: State) {
        log("↓ ${cf.path}" + if (cf.encrypted) " 🔓" else "")
        val data = storage.read(cf.remote)
        val bytes = if (cf.encrypted) Crypto.decrypt(data, key!!.spec) else data
        write(target, bytes)
        state.put(cf.path, GitHub.blobSha(bytes), cf.remote.sha)
    }

    /** The file in the storage; null if it is no longer there */
    fun info(storage: Storage, path: String): CloudFile? = cloudFiles(storage.list())[path]

    /** Downloads a file in place of its placeholder. Returns the downloaded file. */
    fun fetch(storage: Storage, password: String, path: String): File = synchronized(LOCK) {
        val remote = storage.list()
        val cf = cloudFiles(remote)[path] ?: throw IOException(t("cloud_gone", path))
        badName(path)?.let { throw IOException(t("cloud_bad_name", path, it)) }
        val key = if (cf.encrypted) {
            if (password.isEmpty()) throw WrongPasswordException()
            Crypto.key(password, storage.read(remote[Crypto.META_FILE]!!).decodeToString())
        } else null
        val state = State(stateDir, storage.stateName)
        val real = File(root, path)
        fetch(storage, cf, key, real, state)
        state.save()
        placeholderOf(path).delete()
        return real
    }

    /**
     * Turns a downloaded file back into a placeholder; it stays in the storage. Refused if the file
     * differs from the stored one (changed here and not uploaded yet, or changed there): nothing is lost.
     */
    fun freeUp(storage: Storage, path: String) = synchronized(LOCK) {
        val real = File(root, path)
        val cf = cloudFiles(storage.list())[path] ?: throw IOException(t("cloud_gone", path))
        if (real.isFile) {
            val local = GitHub.blobSha(real)
            val state = State(stateDir, storage.stateName)
            val same = if (cf.encrypted) state.plain(path) == local && state.remote(path) == cf.remote.sha
            else local == cf.remote.sha
            if (!same) throw IOException(t("cloud_not_synced", path))
        }
        writePlaceholder(placeholderOf(path))
        real.delete()
        log("☁ $path")
    }

    /** Deletes a file from the storage and from the device */
    fun delete(storage: Storage, path: String, message: String) = synchronized(LOCK) {
        val cf = cloudFiles(storage.list())[path]
        if (cf != null) {
            val batch = storage.begin()
            batch.delete(cf.stored)
            batch.commit(message)
        }
        File(root, path).delete()
        placeholderOf(path).delete()
        log("✕ $path")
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
        /** Ending of a placeholder: a tiny file standing for a file that is only in the storage */
        const val PLACEHOLDER = ".cloud"
        const val PLACEHOLDER_TEXT = "Backup Sync: this file is in the cloud. Open it to download it.\n" +
            "Backup Sync: этот файл в облаке. Откройте его, чтобы скачать.\n"
        private val PLACEHOLDER_BYTES = PLACEHOLDER_TEXT.toByteArray(Charsets.UTF_8)
        /** Paths that could not be shown, reported once each while the app runs (not on every check) */
        private val reported = HashSet<String>()
        private val RESERVED = setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }
        const val MAX_FILE = 50L * 1024 * 1024
        val PLATFORMS = listOf("Android", "Windows", "Linux")
        private val LOCK = Any()
    }
}

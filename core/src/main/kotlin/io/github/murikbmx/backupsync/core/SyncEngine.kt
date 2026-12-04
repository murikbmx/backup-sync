package io.github.murikbmx.backupsync.core

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream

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
    /**
     * False: files that are only in the storage get no placeholder on this device (the phone shows the storage
     * in the app instead), and placeholders left from before are removed
     */
    var placeholders = true

    /**
     * Progress of a big file going up or down: what ("↑ Linux/film.mkv"), bytes done, bytes in all.
     * Called a few times a second at most, and once more when it is done (done == total).
     */
    var progress: ((what: String, done: Long, total: Long) -> Unit)? = null

    /** Counts the bytes going through [input] for [progress] (files of 8 MB and more) */
    private fun counted(input: InputStream, what: String, total: Long): InputStream {
        val p = progress ?: return input
        if (total < PROGRESS_MIN) return input
        return object : java.io.FilterInputStream(input) {
            var done = 0L
            var shown = 0L
            fun add(n: Int) {
                if (n <= 0) return
                done += n
                val now = System.currentTimeMillis()
                if (now - shown >= 300 || done >= total) { shown = now; p(what, minOf(done, total), total) }
            }
            override fun read(): Int = super.read().also { if (it >= 0) add(1) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { add(it) }
        }
    }

    private fun counted(out: java.io.OutputStream, what: String, total: Long): java.io.OutputStream {
        val p = progress ?: return out
        if (total < PROGRESS_MIN) return out
        return object : java.io.FilterOutputStream(out) {
            var done = 0L
            var shown = 0L
            fun add(n: Int) {
                done += n
                val now = System.currentTimeMillis()
                if (now - shown >= 300 || done >= total) { shown = now; p(what, minOf(done, total), total) }
            }
            override fun write(b: Int) { out.write(b); add(1) }
            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); add(len) }
        }
    }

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
            .filter { it.isFile && !it.name.endsWith(".part") && it.name != KEEP && !isPlaceholder(it) }
            .associateBy { "$platform/" + it.relativeTo(d).invariantSeparatorsPath }
    }

    /**
     * Empty folders of the own subfolder, by the path of their marker in the backup ("Linux/New/.backupsync-folder"):
     * storages keep files, not folders, so an empty folder goes up as a tiny marker file.
     */
    fun emptyFolders(): Set<String> {
        val d = dir
        if (!d.isDirectory) return emptySet()
        return d.walkTopDown()
            .filter { it != d && it.isDirectory && it.listFiles()?.all { f -> f.name == KEEP } == true }
            .map { "$platform/" + it.relativeTo(d).invariantSeparatorsPath + "/" + KEEP }
            .toSet()
    }

    /** True if the own subfolder has neither files nor empty folders */
    fun nothingToUpload(): Boolean = localFiles().isEmpty() && emptyFolders().isEmpty()

    /**
     * What was last synced, per local path: hash of the plain file and hash of its encrypted copy in the backup.
     * Encrypted copies differ on every upload (random IV), so plain hashes are compared through this.
     */
    private class State(stateDir: File, name: String) {
        private val file = File(stateDir, "$name.json")
        private val json = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }
        fun plain(path: String): String? = json.optJSONObject(path)?.optString("plain")
        fun remote(path: String): String? = json.optJSONObject(path)?.optString("remote")
        /** The path it is stored under (with ".enc" or without); null for entries of the first versions */
        fun stored(path: String): String? = json.optJSONObject(path)?.optString("stored")?.takeIf { it.isNotEmpty() }
        fun put(path: String, plain: String, remote: String, stored: String) {
            json.put(path, JSONObject().put("plain", plain).put("remote", remote).put("stored", stored))
        }
        fun remove(path: String) {
            json.remove(path)
        }
        fun save() {
            file.parentFile?.mkdirs()
            file.writeText(json.toString())
        }
    }

    /** Returns the number of files uploaded; 0 if everything is up to date or the folder is empty */
    fun upload(storage: Storage, password: String, message: String): Int = synchronized(LOCK) {
        prepare()
        if (nothingToUpload()) return 0
        val remote = storage.list()
        val state = State(stateDir, storage.stateName)
        if (dropDeletedThere(remote, state) > 0) state.save()
        val local = localFiles()
        val batch = storage.begin()
        var n = 0
        // empty folders: a marker each, never encrypted (it holds nothing)
        for (marker in emptyFolders()) {
            if (marker in remote) continue
            log("↑ ${marker.removeSuffix("/$KEEP")}/")
            state.put(marker, EMPTY_SHA, batch.put(marker, ByteArray(0)), marker)
            n++
        }

        if (password.isEmpty()) {
            for ((path, file) in local) {
                val plain = sha(file)
                if (remote[path]?.sha == plain) {
                    if (state.stored(path) != path) state.put(path, plain, plain, path)
                    continue
                }
                if (tooBig(storage, path, file.length())) continue
                log("↑ $path")
                val size = file.length()
                state.put(path, plain, batch.put(path, size, counted(exactly(file, size), "↑ $path", size)), path)
                n++
            }
            legacy(remote, local.keys).forEach(batch::delete)
            batch.commit(message)
            state.save()
            return n
        }

        val meta = remote[Crypto.META_FILE]
        val key = if (meta != null) {
            // the password must be the one the backup was encrypted with
            Crypto.key(password, storage.readBytes(meta).decodeToString())
        } else {
            Crypto.newKey(password).also { batch.put(Crypto.META_FILE, it.meta.toString(2).toByteArray()) }
        }
        for ((path, file) in local) {
            val plain = sha(file)
            val remotePath = path + Crypto.SUFFIX
            val stored = remote[remotePath]?.sha
            if (state.plain(path) == plain && stored != null && stored == state.remote(path)) {
                if (state.stored(path) != remotePath) state.put(path, plain, stored, remotePath)
                continue
            }
            val size = file.length()
            if (tooBig(storage, path, Crypto.encryptedSize(size))) continue
            log("↑ $path 🔒")
            val storedSha = batch.put(remotePath, Crypto.encryptedSize(size), Crypto.Encrypting(counted(exactly(file, size), "↑ $path", size), size, key.spec))
            state.put(path, plain, storedSha, remotePath)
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
            Crypto.key(password, storage.readBytes(meta).decodeToString())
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
                val local = sha(file)
                if (!encrypted && local == stored.sha) continue
                if (encrypted && state.remote(path) == stored.sha && state.plain(path) == local) continue
            }
            log("↓ $path" + if (encrypted) " 🔓" else "")
            receive(storage, stored, if (encrypted) key else null, file)
            state.put(path, sha(file), stored.sha, remotePath)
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
        val size: Long get() = if (remote.size < 0) -1 else if (encrypted) Crypto.plainSize(remote.size) else remote.size
    }

    private fun cloudFiles(remote: Map<String, Storage.Remote>): Map<String, CloudFile> {
        val encryptedBackup = remote.containsKey(Crypto.META_FILE)
        val out = HashMap<String, CloudFile>()
        for ((stored, r) in remote) {
            if ('/' !in stored || stored.substringBefore('/') !in PLATFORMS) continue
            val encrypted = encryptedBackup && stored.endsWith(Crypto.SUFFIX)
            val path = if (encrypted) stored.removeSuffix(Crypto.SUFFIX) else stored
            if (path.endsWith(".part") || path.endsWith(PLACEHOLDER) || path.endsWith("/$KEEP")) continue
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
        var n = dropDeletedThere(remote, state)
        // folders that are empty in the storage
        for (marker in remote.keys) {
            if (!marker.endsWith("/$KEEP") || marker.substringBefore('/') !in PLATFORMS || badName(marker) != null) continue
            val folder = File(root, marker.removeSuffix("/$KEEP"))
            if (folder.exists() || !folder.canonicalPath.startsWith(rootPath)) continue
            if (!placeholders && !marker.startsWith("$platform/")) continue
            if (folder.mkdirs()) {
                if (marker.startsWith("$platform/")) state.put(marker, EMPTY_SHA, remote.getValue(marker).sha, marker)
                n++
            }
        }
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
                    // changed in the storage since it was downloaded (an edit made here alone is left alone)
                    val known = state.remote(path)
                    val changed = if (cf.encrypted || known != null) known != cf.remote.sha else sha(real) != cf.remote.sha
                    if (!changed) continue
                    if (cf.encrypted) {
                        if (password.isEmpty()) continue
                        key = key ?: Crypto.key(password, storage.readBytes(remote[Crypto.META_FILE]!!).decodeToString())
                    }
                    keepIfEdited(real, path, state)
                    fetch(storage, cf, key, real, state)
                    n++
                } else if (placeholders && (!ph.exists() || (ph.isFile && ph.length() == 0L))) {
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
                if (!placeholders || path == null || path !in cloud) { ph.delete(); n++ }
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

    /**
     * A downloaded file of another system, edited here since: before the new version from the storage replaces it,
     * the edited one is kept beside it as "<name> (edited here <date>).<ext>", so nothing typed here is lost
     */
    private fun keepIfEdited(real: File, path: String, state: State) {
        val known = state.plain(path) ?: return // downloaded by the first versions: unknown, left as it was
        if (sha(real) == known) return
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH-mm", java.util.Locale.ROOT).format(java.util.Date(real.lastModified()))
        val base = real.name.substringBeforeLast('.')
        val ext = real.name.substringAfterLast('.', "").let { if (it.isEmpty() || real.name.startsWith(".") && base.isEmpty()) "" else ".$it" }
        var copy = File(real.parentFile, "$base (${t("edited_here")} $stamp)$ext")
        var i = 2
        while (copy.exists()) copy = File(real.parentFile, "$base (${t("edited_here")} $stamp, $i)$ext").also { i++ }
        if (real.renameTo(copy)) log(t("kept_edited", path, copy.name))
    }

    private fun fetch(storage: Storage, cf: CloudFile, key: Crypto.Key?, target: File, state: State) {
        log("↓ ${cf.path}" + if (cf.encrypted) " 🔓" else "")
        receive(storage, cf.remote, if (cf.encrypted) key!! else null, target)
        state.put(cf.path, sha(target), cf.remote.sha, cf.stored)
    }

    /** Everything in the storage, for a view of it: files by plain path, and every folder ("Windows/Docs") */
    class CloudIndex(val files: Map<String, CloudFile>, val folders: Set<String>)

    fun index(storage: Storage): CloudIndex {
        val remote = storage.list()
        val files = cloudFiles(remote)
        val folders = HashSet<String>(PLATFORMS)
        fun addParents(path: String) {
            var p = path.substringBeforeLast('/', "")
            while (p.isNotEmpty() && folders.add(p)) p = p.substringBeforeLast('/', "")
        }
        files.keys.forEach(::addParents)
        remote.keys.filter { it.endsWith("/$KEEP") && it.substringBefore('/') in PLATFORMS }.forEach(::addParents)
        return CloudIndex(files, folders)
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
            Crypto.key(password, storage.readBytes(remote[Crypto.META_FILE]!!).decodeToString())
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
            val local = sha(real)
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

    /**
     * Files and empty folders of the own subfolder that went up from here and were then deleted from the storage
     * (from another device, through its small window): they go here too, unless changed here since, in which case
     * the next upload brings them back. A device that never uploaded a file (a new one) deletes nothing.
     */
    private fun dropDeletedThere(remote: Map<String, Storage.Remote>, state: State): Int {
        // nothing of this system in the storage at all: rather a lost backup folder than deletions, keep everything
        if (remote.keys.none { it.startsWith("$platform/") }) return 0
        var n = 0
        for ((path, file) in localFiles()) {
            val stored = state.stored(path) ?: continue
            if (stored in remote || path in remote || (path + Crypto.SUFFIX) in remote) continue
            if (state.plain(path) != sha(file)) continue
            if (file.delete()) {
                log("✕ $path")
                state.remove(path)
                n++
                // folders left empty by it go too, else they would go up again as empty folders
                var parent = file.parentFile
                while (parent != null && parent != dir && parent.listFiles()?.isEmpty() == true && parent.delete()) {
                    parent = parent.parentFile
                }
            }
        }
        for (marker in emptyFolders()) {
            if (state.stored(marker) == null || marker in remote) continue
            val folder = File(root, marker.removeSuffix("/$KEEP"))
            File(folder, KEEP).delete()
            if (folder.delete()) {
                log("✕ ${marker.removeSuffix("/$KEEP")}/")
                state.remove(marker)
                n++
            }
        }
        return n
    }

    // -------------------- a whole folder, from its small window --------------------

    /** What the storage holds in a folder ("Windows/Documents"): files, their plain size, how many are on the device */
    class FolderInfo(val files: Int, val size: Long, val local: Int)

    private fun under(cloud: Map<String, CloudFile>, folder: String) = cloud.filterKeys { it.startsWith("$folder/") }

    fun folderInfo(storage: Storage, folder: String): FolderInfo {
        val files = under(cloudFiles(storage.list()), folder)
        return FolderInfo(files.size, files.values.sumOf { maxOf(0L, it.size) }, files.keys.count { File(root, it).isFile })
    }

    /** Downloads every file of the folder that is only in the storage. Returns the number downloaded. */
    fun fetchFolder(storage: Storage, password: String, folder: String): Int = synchronized(LOCK) {
        val remote = storage.list()
        val files = under(cloudFiles(remote), folder).filterKeys { !File(root, it).isFile && badName(it) == null }
        if (files.isEmpty()) return 0
        val key = if (files.values.any { it.encrypted }) {
            if (password.isEmpty()) throw WrongPasswordException()
            Crypto.key(password, storage.readBytes(remote[Crypto.META_FILE]!!).decodeToString())
        } else null
        val state = State(stateDir, storage.stateName)
        var n = 0
        try {
            for ((path, cf) in files) {
                fetch(storage, cf, key, File(root, path), state)
                placeholderOf(path).delete()
                n++
            }
        } finally {
            state.save()
        }
        return n
    }

    /**
     * Turns the downloaded files of the folder back into placeholders; files that differ from the stored ones
     * stay. Returns how many were freed and how many stayed.
     */
    fun freeUpFolder(storage: Storage, folder: String): Pair<Int, Int> = synchronized(LOCK) {
        val files = under(cloudFiles(storage.list()), folder)
        val state = State(stateDir, storage.stateName)
        var freed = 0
        var kept = 0
        for ((path, cf) in files) {
            val real = File(root, path)
            if (!real.isFile) continue
            val local = sha(real)
            val same = if (cf.encrypted) state.plain(path) == local && state.remote(path) == cf.remote.sha
            else local == cf.remote.sha
            if (!same) { kept++; continue }
            writePlaceholder(placeholderOf(path))
            real.delete()
            freed++
        }
        if (freed > 0) log("☁ $folder/ ($freed)")
        return freed to kept
    }

    /** Deletes a folder with everything in it from the storage and from the device */
    fun deleteFolder(storage: Storage, folder: String, message: String) = synchronized(LOCK) {
        require('/' in folder && folder.substringBefore('/') in PLATFORMS) { folder }
        val batch = storage.begin()
        storage.list().keys.filter { it.startsWith("$folder/") }.forEach(batch::delete)
        batch.deleteFolder(folder)
        batch.commit(message)
        File(root, folder).deleteRecursively()
        log("✕ $folder/")
    }

    /**
     * Moves or renames a file or a folder ("Windows/Docs" -> "Windows/Old docs") in the storage, without sending
     * the files again, and on the device if it has them. Refused if something is already at [to].
     */
    fun move(storage: Storage, from: String, to: String, message: String) = synchronized(LOCK) {
        require(from.substringBefore('/') in PLATFORMS && to.substringBefore('/') in PLATFORMS && '/' in from && '/' in to)
        if (to == from) return
        if (to.startsWith("$from/")) throw IOException(t("cloud_move_inside"))
        val remote = storage.list()
        fun target(stored: String) = to + stored.removePrefix(from)
        val moving = remote.filterKeys { it == from || it == from + Crypto.SUFFIX || it.startsWith("$from/") }
        if (moving.isEmpty()) throw IOException(t("cloud_gone", from))
        if (moving.keys.any { target(it) in remote } || File(root, to).exists()) throw IOException(t("cloud_exists", to))
        val state = State(stateDir, storage.stateName)
        val batch = storage.begin()
        for ((stored, r) in moving) {
            batch.move(stored, target(stored), r)
            val plain = stored.removeSuffix(Crypto.SUFFIX)
            val p = state.plain(plain)
            val rs = state.remote(plain)
            if (p != null && rs != null) {
                state.remove(plain)
                state.put(target(plain), p, rs, target(stored))
            }
        }
        batch.commit(message)
        state.save()
        // the device: the file or folder itself, and placeholders
        val real = File(root, from)
        if (real.exists()) {
            File(root, to).parentFile?.mkdirs()
            if (!real.renameTo(File(root, to))) throw IOException(t("cant_write", to))
        }
        val ph = placeholderOf(from)
        if (ph.isFile) {
            ph.delete()
            if (placeholders) writePlaceholder(placeholderOf(to))
        }
        log("→ $from → $to")
    }

    /** A new empty folder in the storage (and on the device if it is in the own subfolder) */
    fun createFolder(storage: Storage, path: String, message: String) = synchronized(LOCK) {
        require(path.substringBefore('/') in PLATFORMS && '/' in path)
        badName(path)?.let { throw IOException(t("cloud_bad_name", path, it)) }
        val marker = "$path/$KEEP"
        val index = index(storage)
        if (path in index.folders || path in index.files) throw IOException(t("cloud_exists", path))
        val batch = storage.begin()
        val sha = batch.put(marker, ByteArray(0))
        batch.commit(message)
        if (path.startsWith("$platform/")) {
            File(root, path).mkdirs()
            val state = State(stateDir, storage.stateName)
            state.put(marker, EMPTY_SHA, sha, marker)
            state.save()
        }
        log("+ $path/")
    }

    private fun tooBig(storage: Storage, path: String, stored: Long): Boolean {
        if (stored <= storage.maxFile) return false
        reportOnce("big:$path", t("skipped_big", path, storage.maxFile / 1024 / 1024))
        return true
    }

    /**
     * The git hash of a local file. Remembered while the file keeps its size and time,
     * so big files are not read again on every check.
     */
    private fun sha(file: File): String {
        val k = file.absolutePath
        val len = file.length()
        val time = file.lastModified()
        synchronized(hashes) { hashes[k]?.let { (l, t, h) -> if (l == len && t == time) return h } }
        val h = GitHub.blobSha(file)
        synchronized(hashes) { hashes[k] = Triple(len, time, h) }
        return h
    }

    /** [size] bytes of [file]; fails if the file gets shorter meanwhile (more bytes are left for the next time) */
    private fun exactly(file: File, size: Long): InputStream = object : InputStream() {
        private val input = file.inputStream().buffered(256 * 1024)
        private var left = size
        override fun read(): Int {
            if (left == 0L) return -1
            val b = input.read()
            if (b < 0) throw IOException(t("file_changed"))
            left--
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left == 0L) return -1
            if (len == 0) return 0
            val r = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (r < 0) throw IOException(t("file_changed"))
            left -= r
            return r
        }
        override fun close() = input.close()
    }

    /** Downloads [stored] (decrypted with [key] if given) into [file], through a ".part" file */
    private fun receive(storage: Storage, stored: Storage.Remote, key: Crypto.Key?, file: File) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".part")
        try {
            tmp.outputStream().buffered(256 * 1024).use { out ->
                val what = "↓ " + (cloudPath(file) ?: file.name)
                if (key != null) Crypto.Decrypting(out, key.spec).use { storage.read(stored, counted(it, what, stored.size)) }
                else storage.read(stored, counted(out, what, stored.size))
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException(t("cant_write", file.path))
        }
    }

    companion object {
        /** Ending of a placeholder: a tiny file standing for a file that is only in the storage */
        const val PLACEHOLDER = ".cloud"
        private const val PROGRESS_MIN = 8L * 1024 * 1024
        /** The marker that stands for an empty folder in the storage */
        const val KEEP = ".backupsync-folder"
        private val EMPTY_SHA = GitHub.blobSha(ByteArray(0))
        const val PLACEHOLDER_TEXT = "Backup Sync: this file is in the cloud. Open it to download it.\n" +
            "Backup Sync: этот файл в облаке. Откройте его, чтобы скачать.\n"
        private val PLACEHOLDER_BYTES = PLACEHOLDER_TEXT.toByteArray(Charsets.UTF_8)
        /** Paths that could not be shown, reported once each while the app runs (not on every check) */
        private val reported = HashSet<String>()
        private val RESERVED = setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }
        /** Hashes of local files: path -> size, time, hash */
        private val hashes = HashMap<String, Triple<Long, Long, String>>()
        val PLATFORMS = listOf("Android", "Windows", "Linux")
        private val LOCK = Any()
    }
}

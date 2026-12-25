package io.github.murikbmx.backupsync.core

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * Syncs a folder with the backup storage (a GitHub repo or a MEGA folder): one folder, the same on every device,
 * with the folders the user makes in it. Every device uploads what is new or edited on it and gets what changed
 * elsewhere; a file edited on two devices at once is kept twice, never lost. A file deleted here goes to the trash
 * of the storage (".trash/<time>/<path>", kept [TRASH_DAYS] days, see [trash]) and from the other devices; one
 * changed elsewhere meanwhile stays. With a password, files are stored encrypted as "<path>.enc", see [Crypto].
 *
 * The first versions had a subfolder per system (Android, Windows, Linux): those are now plain folders in it.
 *
 * @param root the local backup folder
 * @param platform the system of this device, for messages only
 * @param stateDir where the sync state is kept (hashes of what was last synced)
 */
/** Thrown inside an upload that [SyncEngine.cancelUpload] stopped */
class UploadCancelled(val path: String) : RuntimeException("cancelled: $path")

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

    /**
     * What to do with a file whose upload was cancelled ([cancelUpload]): it goes from this device too.
     * Deleted by default; the computers move it to the trash of the system instead.
     */
    var discard: (File) -> Unit = { it.delete() }

    /**
     * The bytes of [path] going up: stops with [UploadCancelled] as soon as [cancelUpload] asks for it, and shows
     * progress for files of 1 MB and more (every upload can be cancelled while its percentage is on screen)
     */
    private fun sending(input: InputStream, path: String, total: Long): InputStream {
        val p = progress?.takeIf { total >= UPLOAD_PROGRESS_MIN }
        val what = "↑ $path"
        return object : java.io.FilterInputStream(input) {
            var done = 0L
            var shown = 0L
            fun add(n: Int) {
                if (path in cancelled) throw UploadCancelled(path)
                if (n <= 0 || p == null) return
                done += n
                val now = System.currentTimeMillis()
                if (now - shown >= 300 || done >= total) { shown = now; p(what, minOf(done, total), total) }
            }
            override fun read(): Int = super.read().also { add(if (it >= 0) 1 else 0) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { add(it) }
        }
    }

    /** Takes a cancelled file away from this device and says so */
    private fun drop(path: String) {
        val f = File(root, path)
        if (f.isFile) runCatching { discard(f) }.onFailure { log("✕ $path: ${it.message ?: it.javaClass.simpleName}") }
        log(t("upload_cancelled", path))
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

    /** The folder this device syncs: all of it */
    val dir: File get() = root

    /**
     * Makes the folder. Subfolders of the systems that the first versions made and that stayed empty are removed
     * (they would show up everywhere as empty folders).
     */
    fun prepare() {
        root.mkdirs()
        for (p in PLATFORMS) {
            val d = File(root, p)
            if (d.isDirectory && d.list()?.isEmpty() == true) d.delete()
        }
    }

    /** Files of the folder kept here (placeholders and unfinished downloads are not), by their path ("Docs/a.txt") */
    fun localFiles(): Map<String, File> {
        if (!root.isDirectory) return emptyMap()
        return root.walkTopDown()
            .onEnter { it == root || !(it.parentFile == root && it.name.startsWith(".")) } // ".state" and the like
            .filter { it.isFile && !it.name.endsWith(".part") && it.name != KEEP && !isPlaceholder(it) }
            .filter { !(it.parentFile == root && it.name.startsWith(".")) }
            .associateBy { it.relativeTo(root).invariantSeparatorsPath }
    }

    /**
     * Empty folders, by the path of their marker in the backup ("New/.backupsync-folder"):
     * storages keep files, not folders, so an empty folder goes up as a tiny marker file.
     */
    fun emptyFolders(): Set<String> {
        if (!root.isDirectory) return emptySet()
        return root.walkTopDown()
            .onEnter { it == root || !(it.parentFile == root && it.name.startsWith(".")) }
            .filter { it != root && it.isDirectory && it.listFiles()?.all { f -> f.name == KEEP } == true }
            .map { it.relativeTo(root).invariantSeparatorsPath + "/" + KEEP }
            .toSet()
    }

    /** True if the folder has neither files nor empty folders */
    fun nothingToUpload(): Boolean = localFiles().isEmpty() && emptyFolders().isEmpty()

    /**
     * What was last synced, per local path: hash of the plain file and hash of its encrypted copy in the backup.
     * Encrypted copies differ on every upload (random IV), so plain hashes are compared through this.
     */
    private class State(stateDir: File, name: String) {
        private val file = File(stateDir, "$name.json")
        private fun read() = synchronized(STATE_LOCK) { runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() } }
        private val json = read()
        /** What was changed through this object: a download running beside a sync writes its own entries */
        private val changed = HashSet<String>()
        fun plain(path: String): String? = json.optJSONObject(path)?.optString("plain")
        fun remote(path: String): String? = json.optJSONObject(path)?.optString("remote")
        /** The path it is stored under (with ".enc" or without); null for entries of the first versions */
        fun stored(path: String): String? = json.optJSONObject(path)?.optString("stored")?.takeIf { it.isNotEmpty() }
        fun put(path: String, plain: String, remote: String, stored: String) {
            changed += path
            json.put(path, JSONObject().put("plain", plain).put("remote", remote).put("stored", stored))
        }
        fun remove(path: String) {
            changed += path
            json.remove(path)
        }
        /** Every path it holds */
        fun paths(): List<String> = json.keys().asSequence().filter { !it.startsWith(".") }.toList()
        /** Since the version that sends deletions; entries of before may stand for files freed up then */
        var tracksDeletions: Boolean
            get() = json.optBoolean(".deletions")
            set(v) { changed += ".deletions"; json.put(".deletions", v) }
        fun save(): Unit = synchronized(STATE_LOCK) {
            val all = read()
            for (k in changed) json.opt(k).let { if (it == null) all.remove(k) else all.put(k, it) }
            file.parentFile?.mkdirs()
            // through a temporary file: a crash or a second copy of the app never leaves half a file
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(all.toString())
            runCatching {
                java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            }.onFailure {
                file.writeText(all.toString())
                tmp.delete()
            }
        }
    }

    /**
     * Sends what is new or edited here. A file not edited here since the last sync is not sent, even if the
     * storage has another version (that one is newer: [refresh] brings it). A file edited here and in the storage
     * since the last sync goes up as "<name> (edited here <date>)" beside it, so both stay.
     * Returns the number of files uploaded; 0 if everything is up to date or the folder is empty.
     */
    fun upload(storage: Storage, password: String, message: String): Int = synchronized(LOCK) {
        prepare()
        forgetFetched()
        // files cancelled while nothing was going up: gone already
        for (p in cancelled.toList()) { cancelled.remove(p); drop(p) }
        if (nothingToUpload()) return 0
        synchronized(CANCEL_LOCK) { uploading = true }
        try {
            return sendAll(storage, password, message)
        } finally {
            synchronized(CANCEL_LOCK) {
                uploading = false
                sendingNow = null
                // cancelled when it had already gone up: it goes from here, and to the trash of the storage on
                // the next sync, like any file deleted here
                for (p in cancelled.toList()) { cancelled.remove(p); drop(p) }
            }
        }
    }

    private fun sendAll(storage: Storage, password: String, message: String): Int {
        val remote = storage.list()
        val state = State(stateDir, storage.stateName)
        if (dropDeletedThere(remote, state) > 0) state.save()
        val batch = storage.begin()
        var n = sendDeletions(remote, state, batch)
        // empty folders: a marker each, never encrypted (it holds nothing)
        for (marker in emptyFolders()) {
            if (marker in remote) continue
            log("↑ ${marker.removeSuffix("/$KEEP")}/")
            state.put(marker, EMPTY_SHA, batch.put(marker, ByteArray(0)), marker)
            n++
        }
        val key = if (password.isEmpty()) null else {
            val meta = remote[Crypto.META_FILE]
            if (meta != null) {
                // the password must be the one the backup was encrypted with
                keyOf(storage, meta, password)
            } else {
                Crypto.newKey(password).also { batch.put(Crypto.META_FILE, it.meta.toString(2).toByteArray()) }
            }
        }
        for ((p, f) in localFiles()) {
            if (justFetched(p)) continue
            var path = p
            var file = f
            val plain = sha(file)
            val storedPath = if (key != null) path + Crypto.SUFFIX else path
            val stored = remote[storedPath]?.sha
            val knownPlain = state.plain(path)
            val knownRemote = state.remote(path)
            // already there
            if (key == null && stored == plain || key != null && stored != null && knownPlain == plain && knownRemote == stored) {
                if (state.stored(path) != storedPath) state.put(path, plain, stored!!, storedPath)
                continue
            }
            // not edited here: the storage has a newer version, not ours to replace
            if (stored != null && knownPlain == plain) continue
            // edited here and there (or here, with no record of the last sync): both stay
            if (stored != null && knownRemote != stored) {
                val copy = editedCopy(file) ?: continue
                log(t("kept_edited", p, copy.name))
                // the newer version takes its place here (if that fails, the next refresh shows it)
                try {
                    fetch(storage, CloudFile(p, storedPath, remote.getValue(storedPath), key != null), key, f, state)
                } catch (e: Exception) {
                    log("✕ $p: ${e.message ?: e.javaClass.simpleName}")
                }
                path = copy.relativeTo(root).invariantSeparatorsPath
                file = copy
            }
            val size = file.length()
            val target = if (key != null) path + Crypto.SUFFIX else path
            if (tooBig(storage, path, if (key != null) Crypto.encryptedSize(size) else size)) continue
            if (cancelled.remove(path)) { drop(path); continue }
            log("↑ $path" + if (key != null) " 🔒" else "")
            sendingNow = path
            try {
                val data = sending(exactly(file, size), path, size)
                val storedSha = batch.put(target, if (key != null) Crypto.encryptedSize(size) else size,
                    if (key != null) Crypto.Encrypting(data, size, key.spec) else data)
                state.put(path, sha(file), storedSha, target)
                n++
            } catch (e: UploadCancelled) {
                // stopped halfway: nothing of it is kept in the storage (MEGA makes the file only once all of it
                // is there, GitHub gets it whole), so it only has to go from here
                progress?.invoke("↑ $path", size, size)
                cancelled.remove(path)
                drop(path)
            } finally {
                sendingNow = null
            }
        }
        batch.commit(message)
        state.save()
        return n
    }

    /**
     * Moves [file] aside as "<name> (edited here <date>).<ext>" in its folder and returns the new file,
     * or null if it cannot be moved
     */
    private fun editedCopy(file: File): File? {
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH-mm", java.util.Locale.ROOT).format(java.util.Date(file.lastModified()))
        val dot = file.name.lastIndexOf('.')
        val base = if (dot > 0) file.name.substring(0, dot) else file.name
        val ext = if (dot > 0) file.name.substring(dot) else ""
        var copy = File(file.parentFile, "$base (${t("edited_here")} $stamp)$ext")
        var i = 2
        while (copy.exists()) copy = File(file.parentFile, "$base (${t("edited_here")} $stamp, $i)$ext").also { i++ }
        return if (file.renameTo(copy)) copy else null
    }

    /** True if the backup holds encrypted files: downloading needs the password */
    fun isEncrypted(storage: Storage): Boolean = storage.list().containsKey(Crypto.META_FILE)

    /**
     * Downloads every file of the storage that is missing here or different. Returns the number downloaded.
     * [password] is needed only for an encrypted backup. [platforms] is no longer used (one folder for all).
     */
    @Suppress("UNUSED_PARAMETER")
    fun download(storage: Storage, password: String?, platforms: Set<String> = emptySet()): Int = synchronized(LOCK) {
        prepare()
        val remote = storage.list()
        val key = remote[Crypto.META_FILE]?.let { meta ->
            if (password.isNullOrEmpty()) throw WrongPasswordException()
            keyOf(storage, meta, password)
        }
        val state = State(stateDir, storage.stateName)
        val rootPath = root.canonicalPath + File.separator
        var n = 0
        for ((path, cf) in cloudFiles(remote)) {
            if (cf.encrypted && key == null) continue
            val file = File(root, path)
            if (!file.canonicalPath.startsWith(rootPath) || badName(path) != null) continue
            if (file.isFile) {
                val local = sha(file)
                if (!cf.encrypted && local == cf.remote.sha) continue
                if (cf.encrypted && state.remote(path) == cf.remote.sha && state.plain(path) == local) continue
            }
            fetch(storage, cf, key, file, state)
            placeholderOf(path).delete()
            n++
        }
        state.save()
        return n
    }

    // -------------------- placeholders: files that are only in the storage --------------------

    /** A file in the storage; [path] is the plain one ("Documents/a.txt") */
    class CloudFile(val path: String, val stored: String, internal val remote: Storage.Remote, val encrypted: Boolean) {
        val name: String get() = path.substringAfterLast('/')
        /** The first folder of the path ("Documents"), "" for a file at the top */
        val platform: String get() = if ('/' in path) path.substringBefore('/') else ""
        /** plain size, -1 if unknown */
        val size: Long get() = if (remote.size < 0) -1 else if (encrypted) Crypto.plainSize(remote.size) else remote.size
    }

    private fun cloudFiles(remote: Map<String, Storage.Remote>): Map<String, CloudFile> {
        val encryptedBackup = remote.containsKey(Crypto.META_FILE)
        val out = HashMap<String, CloudFile>()
        for ((stored, r) in remote) {
            if (stored == Crypto.META_FILE || stored == "README.md" || stored.startsWith(".")) continue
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
        if (rel.isEmpty() || rel.startsWith(".")) return null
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
     * Shows what is only in the storage: a small "<name>.cloud" for every such file (unless [placeholders] is off);
     * removes placeholders of files gone from the storage; updates the files here that changed there (one edited
     * here too is kept beside the new version first).
     * A file that fails (a name this system does not allow, a download error) is skipped, not the rest.
     * Returns the number of files that changed on the device.
     */
    fun refresh(storage: Storage, password: String, afterUpload: Boolean = false): Int = synchronized(LOCK) {
        prepare()
        forgetFetched()
        val remote = if (afterUpload) storage.recent() else storage.list()
        val cloud = cloudFiles(remote)
        val state = State(stateDir, storage.stateName)
        var key: Crypto.Key? = null
        val rootPath = root.canonicalPath + File.separator
        var n = dropDeletedThere(remote, state)
        // folders that are empty in the storage
        for (marker in remote.keys) {
            if (!placeholders) break // the phone shows folders in the app
            if (!marker.endsWith("/$KEEP") || marker.startsWith(".") || badName(marker) != null) continue
            val folder = File(root, marker.removeSuffix("/$KEEP"))
            if (folder.exists() || !folder.canonicalPath.startsWith(rootPath)) continue
            if (folder.mkdirs()) {
                state.put(marker, EMPTY_SHA, remote.getValue(marker).sha, marker)
                n++
            }
        }
        // without placeholders only the files that are here matter: the folder is read once, instead of asking the
        // system about every file of the cloud (on the phone that took minutes with many of them)
        val here = if (placeholders) null else
            root.walkTopDown().filter { it.isFile }.mapTo(HashSet()) { it.relativeTo(root).invariantSeparatorsPath }
        for ((path, cf) in cloud) {
            if (here != null && path !in here) continue
            if (justFetched(path)) continue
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
                    // changed in the storage since the last sync (an edit made here alone goes up instead)
                    val known = state.remote(path)
                    if (known == null) {
                        // no record of a sync: the same file is simply noted; a different one is left to upload
                        if (!cf.encrypted && sha(real) == cf.remote.sha) state.put(path, cf.remote.sha, cf.remote.sha, cf.stored)
                        continue
                    }
                    if (known == cf.remote.sha) continue
                    if (cf.encrypted) {
                        if (password.isEmpty()) continue
                        key = key ?: keyOf(storage, remote.getValue(Crypto.META_FILE), password)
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
        root.walkTopDown().filter { isPlaceholder(it) }.forEach { ph ->
            val path = cloudPath(ph)
            if (!placeholders || path == null || path !in cloud) { ph.delete(); n++ }
        }
        state.save()
        purgeOld(storage, remote)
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
        val folders = HashSet<String>()
        fun addParents(path: String) {
            var p = path.substringBeforeLast('/', "")
            while (p.isNotEmpty() && folders.add(p)) p = p.substringBeforeLast('/', "")
        }
        files.keys.forEach(::addParents)
        remote.keys.filter { it.endsWith("/$KEEP") && !it.startsWith(".") }.forEach(::addParents)
        return CloudIndex(files, folders)
    }

    /** The file in the storage; null if it is no longer there */
    fun info(storage: Storage, path: String): CloudFile? =
        cloudFiles(storage.recent())[path] ?: cloudFiles(storage.list())[path]

    /** The key of the backup; its small file is downloaded once, not before every file */
    private fun keyOf(storage: Storage, meta: Storage.Remote, password: String): Crypto.Key {
        val id = "${storage.stateName}:${meta.id}:${meta.sha}"
        val text = keyFile?.takeIf { it.first == id }?.second
            ?: storage.readBytes(meta).decodeToString().also { keyFile = id to it }
        return Crypto.key(password, text)
    }

    /**
     * Downloads a file in place of its placeholder. Returns the downloaded file.
     * Does not wait for a sync that is going on (a big upload may take an hour).
     */
    fun fetch(storage: Storage, password: String, path: String): File {
        var remote = storage.recent()
        val cf = cloudFiles(remote)[path]
            ?: storage.list().let { remote = it; cloudFiles(it)[path] }
            ?: throw IOException(t("cloud_gone", path))
        badName(path)?.let { throw IOException(t("cloud_bad_name", path, it)) }
        val key = if (cf.encrypted) {
            if (password.isEmpty()) throw WrongPasswordException()
            keyOf(storage, remote.getValue(Crypto.META_FILE), password)
        } else null
        val real = File(root, path)
        // a file already here may be going up right now: that one waits
        if (real.isFile) synchronized(LOCK) { fetchBeside(storage, cf, key) } else fetchBeside(storage, cf, key)
        return real
    }

    /** Downloads [cf] without [LOCK]: a sync going on leaves the file alone until its next run ([justFetched]) */
    private fun fetchBeside(storage: Storage, cf: CloudFile, key: Crypto.Key?) {
        val real = File(root, cf.path)
        val id = real.absolutePath
        synchronized(fetchLocks.computeIfAbsent(id) { Any() }) {
            fetching[id] = true
            try {
                log("↓ ${cf.path}" + if (cf.encrypted) " 🔓" else "")
                receive(storage, cf.remote, if (cf.encrypted) key!! else null, real) { tmp ->
                    val plain = GitHub.blobSha(tmp)
                    // the file and its record appear together
                    synchronized(STATE_LOCK) {
                        replace(tmp, real)
                        State(stateDir, storage.stateName).apply { put(cf.path, plain, cf.remote.sha, cf.stored); save() }
                    }
                }
                placeholderOf(cf.path).delete()
            } finally {
                fetching[id] = false
            }
        }
    }

    /** Being downloaded, or downloaded since the sync going on has started: it knows nothing of the file yet */
    private fun justFetched(path: String) = fetching.containsKey(File(root, path).absolutePath)

    /** A new sync starts (before it reads the state): finished downloads are files like any other */
    private fun forgetFetched() {
        fetching.values.removeAll { !it }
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
        // freed, not deleted: no record of it here, or the next upload would take it for a deletion
        State(stateDir, storage.stateName).apply { remove(path); save() }
        log("☁ $path")
    }

    /** Moves a file to the trash of the storage and deletes it from the device */
    fun delete(storage: Storage, path: String, message: String) = synchronized(LOCK) {
        val cf = cloudFiles(storage.list())[path]
        if (cf != null) {
            val batch = storage.begin()
            batch.move(cf.stored, trashPath(System.currentTimeMillis(), cf.stored), cf.remote)
            batch.commit(message)
        }
        State(stateDir, storage.stateName).apply { remove(path); save() }
        File(root, path).delete()
        placeholderOf(path).delete()
        log("✕ $path")
    }

    // -------------------- deletions and the trash --------------------

    /**
     * Files deleted here since they were last synced: moved to the trash of the storage in [batch], so they go from
     * the other devices too. Not when the folder is empty altogether (rather a missing disk or a lost folder than
     * everything deleted), nor for a file changed in the storage meanwhile (that newer version stays and comes back
     * here). The first time (after an update from a version that did not send deletions) nothing is sent: the
     * missing files may have been freed up then. Returns the number of files moved to the trash.
     */
    private fun sendDeletions(remote: Map<String, Storage.Remote>, state: State, batch: Storage.Batch): Int {
        if (!state.tracksDeletions) {
            for (p in state.paths()) if (!File(root, p).exists() && !(p.endsWith("/$KEEP") && File(root, p).parentFile.isDirectory)) state.remove(p)
            state.tracksDeletions = true
            return 0
        }
        if (nothingToUpload()) return 0
        val stamp = System.currentTimeMillis()
        var n = 0
        for (path in state.paths()) {
            val stored = state.stored(path) ?: continue
            if (path.endsWith("/$KEEP")) {
                // an empty folder deleted here: its marker goes, nothing to keep in the trash
                if (File(root, path).parentFile.exists()) continue
                if (stored in remote) { batch.delete(stored); log("✕ ${path.removeSuffix("/$KEEP")}/") }
                state.remove(path)
                continue
            }
            if (File(root, path).exists() || placeholderOf(path).exists()) continue
            val r = remote[stored]
            if (r != null && r.sha == state.remote(path)) {
                log("✕ $path")
                batch.move(stored, trashPath(stamp, stored), r)
                n++
            }
            state.remove(path)
        }
        return n
    }

    /** A file in the trash: [path] is where it was ("Docs/a.txt"), [deleted] when (ms) */
    class TrashItem(val id: String, val path: String, val deleted: Long, val size: Long) {
        val name: String get() = path.substringAfterLast('/')
    }

    private fun trashPath(stamp: Long, stored: String) = "$TRASH/$stamp/$stored"

    private fun trashItems(remote: Map<String, Storage.Remote>): List<TrashItem> {
        val encryptedBackup = remote.containsKey(Crypto.META_FILE)
        return remote.mapNotNull { (id, r) ->
            if (!id.startsWith("$TRASH/")) return@mapNotNull null
            val rest = id.removePrefix("$TRASH/")
            val stamp = rest.substringBefore('/').toLongOrNull() ?: return@mapNotNull null
            val stored = rest.substringAfter('/', "")
            if (stored.isEmpty() || stored.endsWith("/$KEEP")) return@mapNotNull null
            val encrypted = encryptedBackup && stored.endsWith(Crypto.SUFFIX)
            val size = if (r.size < 0) -1 else if (encrypted) Crypto.plainSize(r.size) else r.size
            TrashItem(id, if (encrypted) stored.removeSuffix(Crypto.SUFFIX) else stored, stamp, size)
        }.sortedByDescending { it.deleted }
    }

    /** What is in the trash, the newest first */
    fun trash(storage: Storage): List<TrashItem> = trashItems(storage.list())

    /**
     * Puts files of the trash back where they were (as "<name> (2)" if that place is taken). A computer downloads
     * them; the phone ([placeholders] off) shows them on its Cloud screen. Returns the number put back.
     */
    fun restore(storage: Storage, password: String, ids: Collection<String>, message: String): Int = synchronized(LOCK) {
        val remote = storage.list()
        val items = trashItems(remote).filter { it.id in ids }
        if (items.isEmpty()) return 0
        val taken = remote.keys.toMutableSet()
        val batch = storage.begin()
        val back = ArrayList<String>()
        for (item in items) {
            val stored = item.id.substringAfter('/').substringAfter('/')
            val suffix = if (stored.endsWith(Crypto.SUFFIX) && stored.removeSuffix(Crypto.SUFFIX) == item.path) Crypto.SUFFIX else ""
            var path = item.path
            var i = 2
            while (path + suffix in taken || File(root, path).exists()) {
                val name = item.name
                val dot = name.lastIndexOf('.')
                val base = if (dot > 0) name.substring(0, dot) else name
                val ext = if (dot > 0) name.substring(dot) else ""
                path = (if ('/' in item.path) item.path.substringBeforeLast('/') + "/" else "") + "$base ($i)$ext"
                i++
            }
            taken += path + suffix
            batch.move(item.id, path + suffix, remote.getValue(item.id))
            log("↩ $path")
            back += path
        }
        batch.commit(message)
        dropEmptyTrashFolders(storage, items.map { it.deleted }.toSet(), message)
        if (placeholders) for (p in back) {
            try {
                fetch(storage, password, p)
            } catch (e: WrongPasswordException) {
                throw e
            } catch (e: Exception) {
                log("✕ $p: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        return back.size
    }

    /** Deletes files of the trash for good; all of it if [ids] is null. Returns the number deleted. */
    fun purge(storage: Storage, ids: Collection<String>?, message: String): Int = synchronized(LOCK) {
        val remote = storage.list()
        val gone = remote.keys.filter { it.startsWith("$TRASH/") && (ids == null || it in ids) }
        if (gone.isEmpty()) return 0
        val batch = storage.begin()
        gone.forEach(batch::delete)
        batch.commit(message)
        dropEmptyTrashFolders(storage, gone.mapNotNull { it.removePrefix("$TRASH/").substringBefore('/').toLongOrNull() }.toSet(), message)
        return gone.size
    }

    /** The folders of the trash left empty (MEGA keeps folders; GitHub has none) */
    private fun dropEmptyTrashFolders(storage: Storage, stamps: Set<Long>, message: String) {
        val left = storage.list().keys
        val batch = storage.begin()
        for (stamp in stamps) if (left.none { it.startsWith("$TRASH/$stamp/") }) batch.deleteFolder("$TRASH/$stamp")
        batch.commit(message)
    }

    /** Deletes what has been in the trash longer than [TRASH_DAYS] days */
    private fun purgeOld(storage: Storage, remote: Map<String, Storage.Remote>) {
        val limit = System.currentTimeMillis() - TRASH_DAYS * 24L * 60 * 60 * 1000
        val old = remote.keys.filter {
            it.startsWith("$TRASH/") && (it.removePrefix("$TRASH/").substringBefore('/').toLongOrNull() ?: Long.MAX_VALUE) < limit
        }
        if (old.isEmpty()) return
        try {
            purge(storage, old, "Trash: older than $TRASH_DAYS days")
        } catch (e: Exception) {
            reportOnce("purge", "✕ $TRASH: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Files and empty folders of the own subfolder that went up from here and were then deleted from the storage
     * (from another device, through its small window): they go here too, unless changed here since, in which case
     * the next upload brings them back. A device that never uploaded a file (a new one) deletes nothing.
     */
    private fun dropDeletedThere(remote: Map<String, Storage.Remote>, state: State): Int {
        // nothing in the storage at all: rather a lost backup folder than deletions, keep everything
        if (remote.keys.none { it != Crypto.META_FILE && it != "README.md" }) return 0
        var n = 0
        for ((path, file) in localFiles()) {
            if (justFetched(path)) continue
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
    fun fetchFolder(storage: Storage, password: String, folder: String): Int {
        val remote = storage.list()
        val files = under(cloudFiles(remote), folder).filterKeys { !File(root, it).isFile && badName(it) == null }.values
        if (files.isEmpty()) return 0
        val key = if (files.any { it.encrypted }) {
            if (password.isEmpty()) throw WrongPasswordException()
            keyOf(storage, remote.getValue(Crypto.META_FILE), password)
        } else null
        // small files several at once (most of their time is waiting for the server), then the big ones,
        // each of which uses several connections by itself
        val (small, big) = files.partition { it.remote.size in 0..SMALL }
        val pool = Executors.newFixedThreadPool(FETCH_THREADS) { r -> Thread(r, "fetch").apply { isDaemon = true } }
        try {
            small.map { pool.submit { fetchBeside(storage, it, key) } }.forEach { it.get() }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            pool.shutdownNow()
        }
        big.forEach { fetchBeside(storage, it, key) }
        return files.size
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
            state.remove(path)
            freed++
        }
        state.save()
        if (freed > 0) log("☁ $folder/ ($freed)")
        return freed to kept
    }

    /** Deletes a folder with everything in it from the storage and from the device */
    fun deleteFolder(storage: Storage, folder: String, message: String) = synchronized(LOCK) {
        require(folder.isNotEmpty() && !folder.startsWith(".")) { folder }
        val batch = storage.begin()
        val stamp = System.currentTimeMillis()
        for ((stored, r) in storage.list()) {
            if (!stored.startsWith("$folder/")) continue
            if (stored.endsWith("/$KEEP")) batch.delete(stored) else batch.move(stored, trashPath(stamp, stored), r)
        }
        batch.deleteFolder(folder)
        batch.commit(message)
        val state = State(stateDir, storage.stateName)
        state.paths().filter { it.startsWith("$folder/") }.forEach(state::remove)
        state.save()
        File(root, folder).deleteRecursively()
        log("✕ $folder/")
    }

    /**
     * Moves or renames a file or a folder ("Windows/Docs" -> "Windows/Old docs") in the storage, without sending
     * the files again, and on the device if it has them. Refused if something is already at [to].
     */
    fun move(storage: Storage, from: String, to: String, message: String) = synchronized(LOCK) {
        require(from.isNotEmpty() && to.isNotEmpty() && !to.startsWith("."))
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
        require(path.isNotEmpty() && !path.startsWith("."))
        badName(path)?.let { throw IOException(t("cloud_bad_name", path, it)) }
        val marker = "$path/$KEEP"
        val index = index(storage)
        if (path in index.folders || path in index.files) throw IOException(t("cloud_exists", path))
        val batch = storage.begin()
        val sha = batch.put(marker, ByteArray(0))
        batch.commit(message)
        if (placeholders) { // the computer shows it in its folder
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
    private fun receive(storage: Storage, stored: Storage.Remote, key: Crypto.Key?, file: File, place: (File) -> Unit = { replace(it, file) }) {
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
        place(tmp)
    }

    private fun replace(tmp: File, file: File) {
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException(t("cant_write", file.path))
        }
    }

    companion object {
        /** Ending of a placeholder: a tiny file standing for a file that is only in the storage */
        const val PLACEHOLDER = ".cloud"
        private const val PROGRESS_MIN = 8L * 1024 * 1024
        /** The trash of the storage: ".trash/<time deleted, ms>/<path as stored>" */
        const val TRASH = ".trash"
        /** Days a file stays in the trash */
        const val TRASH_DAYS = 30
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
        /** One sync (or change of the storage) at a time; downloads the user asks for do not wait for it */
        private val LOCK = Any()
        /** The state file; taken last and only for a moment */
        private val STATE_LOCK = Any()
        /** Files downloaded beside a sync, by their full path: true while it is going on */
        private val fetching = ConcurrentHashMap<String, Boolean>()
        private val fetchLocks = ConcurrentHashMap<String, Any>()
        /** The last key file read: which one, and its text */
        @Volatile private var keyFile: Pair<String, String>? = null
        private const val SMALL = 4L * 1024 * 1024
        private const val FETCH_THREADS = 4
        private const val UPLOAD_PROGRESS_MIN = 1L * 1024 * 1024
        private val CANCEL_LOCK = Any()
        private val cancelled: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        @Volatile private var uploading = false

        /** The file going up right now ("Docs/film.mkv"), null if none */
        @Volatile var sendingNow: String? = null
            private set

        /**
         * Stops the upload of [path] (a path of the folder, "Docs/film.mkv") and takes the file away from this
         * device (see [discard]) and from the storage. Returns false if no upload is running: then the caller
         * removes the file itself (and the next sync, finding nothing, sends nothing).
         */
        fun cancelUpload(path: String): Boolean = synchronized(CANCEL_LOCK) {
            if (!uploading) return false
            cancelled += path
            true
        }
    }
}

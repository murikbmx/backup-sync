package io.github.murikbmx.backupsync.core

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * The backup in the folder [FOLDER] of the MEGA Cloud Drive. The git hash of the stored bytes is kept
 * in the (encrypted) attributes of each file, so changes are found without downloading.
 * A replaced file goes to the rubbish bin, where MEGA keeps it for 30 days.
 */
class MegaStorage(private val mega: Mega, email: String, cacheDir: File? = null) : Storage {
    override val stateName = "state-mega-" + email.trim().lowercase().replace(Regex("[^a-z0-9._-]"), "_")

    /** The last listing, for as long as nothing changes in the account; no [cacheDir]: a full one every time */
    private val cache = cacheDir?.let { File(it, stateName.replaceFirst("state-", "list-") + ".json") }

    private var nodes: List<Mega.Node> = emptyList()
    private val folders = HashMap<String, String>() // path ("" = backup root) -> handle
    private val files = HashMap<String, Mega.Node>()
    private var rubbish = ""

    private fun load(known: List<Mega.Node>? = null) {
        nodes = known ?: mega.nodes(FOLDER, cache)
        folders.clear()
        files.clear()
        val root = nodes.first { it.type == 2 }.handle
        rubbish = nodes.firstOrNull { it.type == 4 }?.handle ?: ""
        val children = nodes.groupBy { it.parent }
        val top = children[root].orEmpty().firstOrNull { it.type == 1 && it.name == FOLDER }
        val base = top?.handle ?: mega.mkdir(root, FOLDER)
        folders[""] = base
        fun walk(handle: String, path: String) {
            for (n in children[handle].orEmpty()) {
                val p = if (path.isEmpty()) n.name else "$path/${n.name}"
                if (n.type == 1) {
                    folders[p] = n.handle
                    walk(n.handle, p)
                } else if (n.type == 0) {
                    // two files with one name: keep the newest upload (the last listed)
                    files[p] = n
                }
            }
        }
        if (top != null) walk(base, "")
        if (known == null) last = if (top != null) Listing(stateName, System.nanoTime(), nodes) else null
    }

    override fun list(): Map<String, Storage.Remote> {
        load()
        return listed()
    }

    override fun recent(): Map<String, Storage.Remote> {
        load(last?.takeIf { it.account == stateName && System.nanoTime() - it.time < RECENT_NS }?.nodes)
        return listed()
    }

    private fun listed(): Map<String, Storage.Remote> {
        return files.mapValues { (_, n) -> Storage.Remote(n.handle, n.attrs.optString(HASH_ATTR), n.size) }
    }

    override fun read(file: Storage.Remote, out: OutputStream) {
        val node = files.values.firstOrNull { it.handle == file.id } ?: throw MegaException(-9, t("mega_error", -9))
        mega.download(node, out)
    }

    /** Files go up and down in pieces: any size */
    override val maxFile = Long.MAX_VALUE

    private fun folder(path: String): String {
        folders[path]?.let { return it }
        val parent = path.substringBeforeLast('/', "")
        val handle = mega.mkdir(folder(parent), path.substringAfterLast('/'))
        folders[path] = handle
        return handle
    }

    override fun begin(): Storage.Batch = object : Storage.Batch {
        private var changed = false

        private fun change() {
            changed = true
            last = null
            cache?.delete()
        }

        override fun put(path: String, size: Long, data: InputStream): String {
            change()
            if (folders.isEmpty()) load()
            val old = files[path]
            val parent = folder(path.substringBeforeLast('/', ""))
            // the git hash of the bytes, counted while they go up
            val md = MessageDigest.getInstance("SHA-1").apply { update("blob $size\u0000".toByteArray()) }
            var sha = ""
            DigestInputStream(data, md).use { input ->
                mega.upload(parent, path.substringAfterLast('/'), size, input) {
                    sha = md.digest().joinToString("") { "%02x".format(it) }
                    mapOf(HASH_ATTR to sha)
                }
            }
            if (old != null && rubbish.isNotEmpty()) mega.trash(old.handle, rubbish)
            return sha
        }

        override fun delete(path: String) {
            change()
            val old = files[path] ?: return
            if (rubbish.isNotEmpty()) mega.trash(old.handle, rubbish)
        }

        override fun move(from: String, to: String, file: Storage.Remote) {
            change()
            if (folders.isEmpty()) load()
            val node = files.values.firstOrNull { it.handle == file.id } ?: throw MegaException(-9, t("mega_error", -9))
            val name = to.substringAfterLast('/')
            if (name != node.name) mega.rename(node, name)
            val parent = folder(to.substringBeforeLast('/', ""))
            if (parent != node.parent) mega.move(node.handle, parent)
            files.remove(from)
        }

        override fun deleteFolder(path: String) {
            change()
            val handle = folders[path] ?: return
            if (rubbish.isNotEmpty()) mega.trash(handle, rubbish)
            folders.keys.removeAll { it == path || it.startsWith("$path/") }
        }

        // every change is applied right away; without any, the listing still holds
        override fun commit(message: String) { if (changed) last = null }
    }

    companion object {
        const val FOLDER = "BackupSync"
        private const val HASH_ATTR = "bsh"

        /** The last listing: the server sends the whole account, which takes a while when there are many files */
        private class Listing(val account: String, val time: Long, val nodes: List<Mega.Node>)
        private const val RECENT_NS = 60_000_000_000L
        @Volatile private var last: Listing? = null
    }
}

package io.github.murikbmx.backupsync.core

/**
 * The backup in the folder [FOLDER] of the MEGA Cloud Drive. The git hash of the stored bytes is kept
 * in the (encrypted) attributes of each file, so changes are found without downloading.
 * A replaced file goes to the rubbish bin, where MEGA keeps it for 30 days.
 */
class MegaStorage(private val mega: Mega, email: String) : Storage {
    override val stateName = "state-mega-" + email.trim().lowercase().replace(Regex("[^a-z0-9._-]"), "_")

    private var nodes: List<Mega.Node> = emptyList()
    private val folders = HashMap<String, String>() // path ("" = backup root) -> handle
    private val files = HashMap<String, Mega.Node>()
    private var rubbish = ""

    private fun load() {
        nodes = mega.nodes()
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
    }

    override fun list(): Map<String, Storage.Remote> {
        load()
        return files.mapValues { (_, n) -> Storage.Remote(n.handle, n.attrs.optString(HASH_ATTR), n.size) }
    }

    override fun read(file: Storage.Remote): ByteArray {
        val node = files.values.firstOrNull { it.handle == file.id } ?: throw MegaException(-9, t("mega_error", -9))
        return mega.download(node)
    }

    private fun folder(path: String): String {
        folders[path]?.let { return it }
        val parent = path.substringBeforeLast('/', "")
        val handle = mega.mkdir(folder(parent), path.substringAfterLast('/'))
        folders[path] = handle
        return handle
    }

    override fun begin(): Storage.Batch = object : Storage.Batch {
        override fun put(path: String, bytes: ByteArray) {
            if (folders.isEmpty()) load()
            val old = files[path]
            val parent = folder(path.substringBeforeLast('/', ""))
            mega.upload(parent, path.substringAfterLast('/'), bytes, mapOf(HASH_ATTR to GitHub.blobSha(bytes)))
            if (old != null && rubbish.isNotEmpty()) mega.trash(old.handle, rubbish)
        }

        override fun delete(path: String) {
            val old = files[path] ?: return
            if (rubbish.isNotEmpty()) mega.trash(old.handle, rubbish)
        }

        override fun commit(message: String) {} // every change is applied right away
    }

    companion object {
        const val FOLDER = "BackupSync"
        private const val HASH_ATTR = "bsh"
    }
}

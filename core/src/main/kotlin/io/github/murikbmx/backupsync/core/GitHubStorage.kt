package io.github.murikbmx.backupsync.core

import java.io.InputStream
import java.io.OutputStream

/** The backup repo: every batch is one commit */
class GitHubStorage(token: String, repo: String) : Storage {
    private val gh = GitHub(token, repo)
    private var head: GitHub.Head? = null

    override val stateName = "state-" + repo.replace('/', '_')

    override fun list(): Map<String, Storage.Remote> {
        val h = gh.head().also { head = it }
        return gh.files(h).mapValues { (_, b) -> Storage.Remote(b.sha, b.sha, b.size) }
    }

    override fun read(file: Storage.Remote, out: OutputStream) = out.write(gh.blob(file.id))

    /** GitHub refuses files over 100 MB, and blobs go through the API whole, in memory */
    override val maxFile = 50L * 1024 * 1024

    override fun begin(): Storage.Batch = object : Storage.Batch {
        val entries = ArrayList<GitHub.Entry>()
        override fun put(path: String, size: Long, data: InputStream): String {
            val bytes = data.use { it.readBytes() }
            val sha = gh.createBlob(bytes)
            entries += GitHub.Entry(path, sha)
            return sha
        }
        override fun delete(path: String) {
            entries += GitHub.Entry(path, null)
        }
        override fun move(from: String, to: String, file: Storage.Remote) {
            entries += GitHub.Entry(from, null)
            entries += GitHub.Entry(to, file.id)
        }
        override fun commit(message: String) {
            if (entries.isEmpty()) return
            gh.commit(head ?: gh.head(), entries, message)
        }
    }
}

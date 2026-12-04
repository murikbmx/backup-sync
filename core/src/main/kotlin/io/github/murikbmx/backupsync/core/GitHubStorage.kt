package io.github.murikbmx.backupsync.core

/** The backup repo: every batch is one commit */
class GitHubStorage(token: String, repo: String) : Storage {
    private val gh = GitHub(token, repo)
    private var head: GitHub.Head? = null

    override val stateName = "state-" + repo.replace('/', '_')

    override fun list(): Map<String, Storage.Remote> {
        val h = gh.head().also { head = it }
        return gh.files(h).mapValues { (_, b) -> Storage.Remote(b.sha, b.sha, b.size) }
    }

    override fun read(file: Storage.Remote): ByteArray = gh.blob(file.id)

    override fun begin(): Storage.Batch = object : Storage.Batch {
        val entries = ArrayList<GitHub.Entry>()
        override fun put(path: String, bytes: ByteArray) {
            entries += GitHub.Entry(path, gh.createBlob(bytes))
        }
        override fun delete(path: String) {
            entries += GitHub.Entry(path, null)
        }
        override fun commit(message: String) {
            if (entries.isEmpty()) return
            gh.commit(head ?: gh.head(), entries, message)
        }
    }
}

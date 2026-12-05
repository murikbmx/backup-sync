package io.github.murikbmx.backupsync.core

import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** New versions of the app, from the releases of its GitHub repo (public: no token needed) */
object Updates {
    // the newest releases: a release carries only the systems whose code changed, so the newest one for
    // this system may be a few releases back
    private const val RELEASES = "https://api.github.com/repos/murikbmx/backup-sync/releases?per_page=30"

    /** A release: its version ("1.0.25") and its files, by name, with their download address */
    class Release(val version: String, val files: Map<String, String>) {
        /** The file whose name ends with [ending] ("-linux-amd64.deb", ".apk"), or null */
        fun file(ending: String): Pair<String, String>? = files.entries.firstOrNull { it.key.endsWith(ending) }?.toPair()
    }

    /** The newest release with a file ending with [ending] (this system's installer), or null if it cannot be read now */
    fun latest(ending: String): Release? = runCatching {
        val conn = URL(RELEASES).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            if (conn.responseCode != 200) return null
            val list = JSONArray(conn.inputStream.use { it.readBytes().decodeToString() })
            (0 until list.length()).asSequence()
                .map { list.getJSONObject(it) }
                .filter { !it.optBoolean("draft") && !it.optBoolean("prerelease") }
                .map { o ->
                    val assets = o.getJSONArray("assets")
                    val files = (0 until assets.length()).associate { i ->
                        val a = assets.getJSONObject(i)
                        a.getString("name") to a.getString("browser_download_url")
                    }
                    Release(o.getString("tag_name").removePrefix("v"), files)
                }
                .filter { it.file(ending) != null }
                .maxWithOrNull { a, b -> if (newer(a.version, b.version)) 1 else if (newer(b.version, a.version)) -1 else 0 }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /** True if version [a] is newer than [b] ("1.0.25" > "1.0.9") */
    fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** Downloads [url] into [target] (through a ".part" file), telling [progress] the bytes done and in all */
    fun download(url: String, target: File, progress: (Long, Long) -> Unit = { _, _ -> }) {
        target.parentFile?.mkdirs()
        val tmp = File(target.path + ".part")
        val conn = URL(url).openConnection() as HttpURLConnection // GitHub answers with a redirect, followed here
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            if (conn.responseCode != 200) throw IOException(t("gh_error", conn.responseCode, ""))
            val total = conn.contentLengthLong
            var done = 0L
            var shown = 0L
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val r = input.read(buf)
                        if (r < 0) break
                        out.write(buf, 0, r)
                        done += r
                        val now = System.currentTimeMillis()
                        if (now - shown >= 300) { shown = now; progress(done, total) }
                    }
                }
            }
            if (total > 0 && done != total) throw IOException(t("gh_error", -1, ""))
        } catch (e: Exception) {
            tmp.delete()
            throw e
        } finally {
            conn.disconnect()
        }
        target.delete()
        if (!tmp.renameTo(target)) throw IOException(t("cant_write", target.path))
    }
}

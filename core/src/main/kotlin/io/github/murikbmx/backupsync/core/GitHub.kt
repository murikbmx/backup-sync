package io.github.murikbmx.backupsync.core

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class GitHubException(message: String) : IOException(message)

/** The backup repo through the Git Data API: files are blobs of one tree, each upload is one commit. */
class GitHub(private val token: String, val repo: String) {

    class Head(val branch: String, val commit: String, val tree: String)

    /** A file to add or replace; [sha] null removes the file */
    class Entry(val path: String, val sha: String?)

    private fun api(method: String, path: String, body: JSONObject? = null): JSONObject {
        val url = "https://api.github.com/repos/$repo$path"
        val conn = URL(url).openConnection() as HttpURLConnection
        // frequent checks: an unchanged answer comes back as 304, which GitHub does not count against the limit
        val cacheable = method == "GET" && !path.startsWith("/git/blobs/") // not file contents: they can be big
        val cached = if (cacheable) synchronized(cache) { cache[url] } else null
        try {
            conn.requestMethod = method
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            cached?.let { conn.setRequestProperty("If-None-Match", it.first) }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = conn.responseCode
            if (code == 304 && cached != null) return JSONObject(cached.second)
            val text = (if (code < 400) conn.inputStream else conn.errorStream)?.use { it.readBytes().decodeToString() } ?: ""
            if (code >= 400) {
                val msg = runCatching { JSONObject(text).optString("message") }.getOrNull().orEmpty()
                throw GitHubException(
                    when (code) {
                        401 -> t("gh_401")
                        403 -> t("gh_403", repo, msg)
                        404 -> t("gh_404", repo)
                        409 -> t("gh_409")
                        else -> t("gh_error", code, msg)
                    }
                )
            }
            if (cacheable) conn.getHeaderField("ETag")?.let { tag -> synchronized(cache) { cache[url] = tag to text } }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    fun head(): Head {
        val branch = api("GET", "").getString("default_branch")
        val commit = api("GET", "/git/ref/heads/$branch").getJSONObject("object").getString("sha")
        val tree = api("GET", "/git/commits/$commit").getJSONObject("tree").getString("sha")
        return Head(branch, commit, tree)
    }

    class Blob(val sha: String, val size: Long)

    /** path -> blob of every file in the repo */
    fun files(head: Head): Map<String, Blob> {
        val res = api("GET", "/git/trees/${head.tree}?recursive=1")
        if (res.optBoolean("truncated")) throw GitHubException(t("gh_truncated"))
        val out = HashMap<String, Blob>()
        val items = res.getJSONArray("tree")
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            if (o.getString("type") == "blob") out[o.getString("path")] = Blob(o.getString("sha"), o.optLong("size", -1))
        }
        return out
    }

    fun createBlob(bytes: ByteArray): String =
        api(
            "POST", "/git/blobs",
            JSONObject().put("content", Base64.getEncoder().encodeToString(bytes)).put("encoding", "base64")
        ).getString("sha")

    fun blob(sha: String): ByteArray =
        Base64.getMimeDecoder().decode(api("GET", "/git/blobs/$sha").getString("content"))

    /** One commit on top of [head] that adds or replaces [entries]; other files of the repo stay. */
    fun commit(head: Head, entries: List<Entry>, message: String) {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(JSONObject().put("path", e.path).put("mode", "100644").put("type", "blob").put("sha", e.sha ?: JSONObject.NULL))
        }
        val tree = api("POST", "/git/trees", JSONObject().put("base_tree", head.tree).put("tree", arr)).getString("sha")
        val commit = api(
            "POST", "/git/commits",
            JSONObject().put("message", message).put("tree", tree).put("parents", JSONArray().put(head.commit))
        ).getString("sha")
        api("PATCH", "/git/refs/heads/${head.branch}", JSONObject().put("sha", commit))
    }

    companion object {
        /** Last answers to GET requests with their ETag, for If-None-Match; the newest few are kept */
        private val cache = object : LinkedHashMap<String, Pair<String, String>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, String>>?) = size > 24
        }

        /** the hash git gives a file: sha1("blob <size>\0" + content) */
        fun blobSha(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("SHA-1")
            md.update("blob ${bytes.size}\u0000".toByteArray())
            md.update(bytes)
            return md.digest().hex()
        }

        fun blobSha(file: File): String {
            val md = MessageDigest.getInstance("SHA-1")
            md.update("blob ${file.length()}\u0000".toByteArray())
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    md.update(buf, 0, r)
                }
            }
            return md.digest().hex()
        }

        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }
}

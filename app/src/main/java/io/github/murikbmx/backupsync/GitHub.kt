package io.github.murikbmx.backupsync

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class GitHubException(message: String) : IOException(message)

/**
 * The backup repo through the Git Data API: files are blobs of one tree, each upload is one commit.
 * Only what changed is sent or fetched: files are compared by their git blob hash.
 */
class GitHub(private val token: String, private val repo: String) {

    private fun api(method: String, path: String, body: JSONObject? = null): JSONObject {
        val conn = URL("https://api.github.com/repos/$repo$path").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code < 400) conn.inputStream else conn.errorStream)?.use { it.readBytes().decodeToString() } ?: ""
            if (code >= 400) {
                val msg = runCatching { JSONObject(text).optString("message") }.getOrNull().orEmpty()
                throw GitHubException(
                    when (code) {
                        401 -> "GitHub: токен не подходит или истёк (401)"
                        403 -> "GitHub: нет доступа (403). Токену нужно право Contents: Read and write на $repo. $msg"
                        404 -> "GitHub: репозиторий $repo не найден или токен не видит его (404)"
                        409 -> "GitHub: репозиторий пустой, создайте в нём хотя бы README (409)"
                        else -> "GitHub: ошибка $code. $msg"
                    }
                )
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private class Head(val branch: String, val commit: String, val tree: String)

    private fun head(): Head {
        val branch = api("GET", "").getString("default_branch")
        val commit = api("GET", "/git/ref/heads/$branch").getJSONObject("object").getString("sha")
        val tree = api("GET", "/git/commits/$commit").getJSONObject("tree").getString("sha")
        return Head(branch, commit, tree)
    }

    /** path -> blob sha of every file in the repo */
    private fun remoteFiles(tree: String): Map<String, String> {
        val res = api("GET", "/git/trees/$tree?recursive=1")
        if (res.optBoolean("truncated")) throw GitHubException("В репозитории слишком много файлов для одного запроса")
        val out = HashMap<String, String>()
        val items = res.getJSONArray("tree")
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            if (o.getString("type") == "blob") out[o.getString("path")] = o.getString("sha")
        }
        return out
    }

    /** Uploads new and changed files of [dir]. Files deleted on the phone stay in the repo. */
    fun upload(dir: File, message: String, log: (String) -> Unit): Int {
        val local = localFiles(dir)
        if (local.isEmpty()) throw GitHubException("Папка ${dir.path} пустая, выгружать нечего")
        val head = head()
        val remote = remoteFiles(head.tree)
        val changed = local.filter { (path, file) -> remote[path] != blobSha(file) }
        if (changed.isEmpty()) return 0

        val entries = JSONArray()
        for ((path, file) in changed) {
            if (file.length() > MAX_FILE) {
                log("⚠ пропущен $path: больше ${MAX_FILE / 1024 / 1024} МБ")
                continue
            }
            log("↑ $path")
            val sha = api(
                "POST", "/git/blobs",
                JSONObject()
                    .put("content", Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
                    .put("encoding", "base64")
            ).getString("sha")
            entries.put(JSONObject().put("path", path).put("mode", "100644").put("type", "blob").put("sha", sha))
        }
        if (entries.length() == 0) return 0
        val tree = api("POST", "/git/trees", JSONObject().put("base_tree", head.tree).put("tree", entries)).getString("sha")
        val commit = api(
            "POST", "/git/commits",
            JSONObject().put("message", message).put("tree", tree).put("parents", JSONArray().put(head.commit))
        ).getString("sha")
        api("PATCH", "/git/refs/heads/${head.branch}", JSONObject().put("sha", commit))
        return entries.length()
    }

    /** Downloads files that are missing on the phone or differ from the repo. Other local files are kept. */
    fun download(dir: File, log: (String) -> Unit): Int {
        val remote = remoteFiles(head().tree)
        var n = 0
        for ((path, sha) in remote) {
            if (path == "README.md") continue // created with the repo, not a backup
            val file = File(dir, path)
            if (!file.canonicalPath.startsWith(dir.canonicalPath + File.separator)) continue
            if (file.isFile && blobSha(file) == sha) continue
            log("↓ $path")
            val blob = api("GET", "/git/blobs/$sha")
            val bytes = Base64.decode(blob.getString("content"), Base64.DEFAULT)
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".part")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) throw IOException("Не удалось записать ${file.path}")
            }
            n++
        }
        return n
    }

    companion object {
        const val MAX_FILE = 50L * 1024 * 1024

        fun localFiles(dir: File): Map<String, File> =
            dir.walkTopDown()
                .filter { it.isFile && !it.name.endsWith(".part") }
                .associateBy { it.relativeTo(dir).invariantSeparatorsPath }

        /** the hash git gives a file: sha1("blob <size>\0" + content) */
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
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

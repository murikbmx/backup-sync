package io.github.murikbmx.backupsync.desktop

import io.github.murikbmx.backupsync.core.Mega
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Calls [onChange] right after anything changes in the MEGA account, so placeholders show up at once.
 * One background thread holding a request open at the server.
 *
 * Careful with the network: a request that fails is followed by a pause (not by the next request at once),
 * [stop] closes the open request and ends the thread (after a settings change no old watcher runs on), and
 * the point in the change stream is kept, so the whole file list of the account is not downloaded again
 * after every gap. The phone has the same listener.
 */
class MegaListener(private val session: Mega.Session, private val onChange: () -> Unit) {
    @Volatile private var running = true
    @Volatile private var open: HttpURLConnection? = null
    private val thread = Thread({ loop() }, "mega-listen").apply { isDaemon = true }

    fun start() = thread.start()

    fun stop() {
        running = false
        thread.interrupt()
        runCatching { open?.disconnect() } // a request held open at the server ends now
    }

    /** The point in the stream is no longer good (another session, an old point): start from a fresh one */
    private class Stale(code: Int) : IOException("MEGA $code")

    private fun loop() {
        var pause = PAUSE_MS
        while (running) {
            try {
                val from = point(session.sid) ?: Mega(session).sequence().also { remember(session.sid, it) }
                val next = waitForChange(from)
                remember(session.sid, next)
                pause = PAUSE_MS
                if (running) onChange()
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                if (!running) return
                if (e is Stale) remember(session.sid, null)
                try {
                    Thread.sleep(pause)
                } catch (e: InterruptedException) {
                    return
                }
                pause = minOf(pause * 2, MAX_PAUSE_MS)
            }
        }
    }

    /** Blocks until something changes after [sn]; returns where the stream continues */
    private fun waitForChange(sn: String): String {
        var current = sn
        while (running) {
            val text = request("https://g.api.mega.co.nz/sc?sn=$current&sid=${session.sid}", post = true, readTimeout = 60_000)
            if (!text.startsWith("{")) {
                val code = text.toIntOrNull() ?: -3
                if (code == -3) throw IOException("MEGA busy") // a pause, then the same point again
                throw Stale(code)
            }
            val o = JSONObject(text)
            val wait = o.optString("w")
            if (wait.isNotEmpty()) {
                // nothing yet: this address answers when there is something (or after a few minutes)
                val started = System.currentTimeMillis()
                request(https(wait), post = false, readTimeout = 6 * 60_000)
                // an answer at once, again and again, must not turn into a stream of requests
                if (System.currentTimeMillis() - started < 2_000) Thread.sleep(PAUSE_MS)
                continue
            }
            val next = o.optString("sn", current)
            val packets = o.optJSONArray("a")
            if (packets != null && packets.length() > 0) return next
            current = next
        }
        throw InterruptedException()
    }

    private fun request(url: String, post: Boolean, readTimeout: Int): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        open = conn
        try {
            if (!running) throw InterruptedException()
            conn.requestMethod = if (post) "POST" else "GET"
            conn.connectTimeout = 20_000
            conn.readTimeout = readTimeout
            if (post) {
                conn.doOutput = true
                conn.outputStream.use { it.write(ByteArray(0)) }
            }
            val code = conn.responseCode
            if (code >= 500) throw IOException("MEGA $code")
            if (code >= 400) throw Stale(code)
            return conn.inputStream.use { it.readBytes().decodeToString() }.trim()
        } finally {
            open = null
            conn.disconnect()
        }
    }

    companion object {
        private const val PAUSE_MS = 5_000L
        private const val MAX_PAUSE_MS = 5 * 60_000L

        /** Where the stream was left, for the session it belongs to; kept while the app process lives */
        @Volatile private var last: Pair<String, String>? = null

        private fun point(sid: String): String? = last?.takeIf { it.first == sid }?.second
        private fun remember(sid: String, sn: String?) { last = sn?.let { sid to it } }

        private fun https(url: String) = if (url.startsWith("http://")) "https://" + url.removePrefix("http://") else url
    }
}

package io.github.murikbmx.backupsync.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class MegaException(val code: Int, message: String) : IOException(message)

/**
 * A minimal client of the MEGA API (https://g.api.mega.co.nz): login, files, upload, download.
 * MEGA encrypts everything on the client: the master key comes from the password, every file and
 * folder has its own AES key, wrapped with the master key.
 */
class Mega(private var session: Session? = null, private val server: String = "https://g.api.mega.co.nz") {

    /** What a login gives; kept instead of the password */
    class Session(val sid: String, val masterKey: ByteArray, val user: String, val email: String) {
        fun encode(): String = JSONObject()
            .put("sid", sid).put("k", b64(masterKey)).put("u", user).put("e", email).toString()

        companion object {
            fun decode(s: String): Session? = runCatching {
                val o = JSONObject(s)
                Session(o.getString("sid"), unb64(o.getString("k")), o.getString("u"), o.getString("e"))
            }.getOrNull()
        }
    }

    class Node(
        val handle: String, val parent: String, val type: Int, val name: String,
        val key: ByteArray?, val size: Long, val attrs: JSONObject,
    )

    private val seq = AtomicInteger(SecureRandom().nextInt(0x3fffffff))

    // -------------------- API --------------------

    private fun api(cmd: JSONObject): Any {
        var hashcash: String? = null
        var delay = 250L
        repeat(8) {
            val sid = session?.sid
            val url = "$server/cs?id=${seq.getAndIncrement()}" + (if (sid != null) "&sid=$sid" else "")
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 20_000
                conn.readTimeout = 120_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                hashcash?.let { conn.setRequestProperty("X-Hashcash", it) }
                conn.outputStream.use { it.write(JSONArray().put(cmd).toString().toByteArray()) }
                val code = conn.responseCode
                if (code == 402) {
                    // proof of work asked for by the server (logins from new places)
                    val challenge = conn.getHeaderField("X-Hashcash") ?: throw MegaException(code, t("mega_error", code))
                    hashcash = Hashcash.solve(challenge)
                    return@repeat
                }
                if (code >= 500) {
                    Thread.sleep(delay); delay *= 2
                    return@repeat
                }
                val text = conn.inputStream.use { it.readBytes().decodeToString() }.trim()
                val result: Any = if (text.startsWith("[")) JSONArray(text).get(0) else text.toInt()
                if (result is Int && result < 0) {
                    if (result == -3) { // EAGAIN
                        Thread.sleep(delay); delay *= 2
                        return@repeat
                    }
                    throw error(result)
                }
                return result
            } finally {
                conn.disconnect()
            }
        }
        throw MegaException(-3, t("mega_error", -3))
    }

    // -------------------- changes --------------------

    /** Where the stream of changes of the account starts now (a full listing gives it) */
    fun sequence(): String {
        requireSession()
        val res = api(JSONObject().put("a", "f").put("c", 1).put("r", 1)) as JSONObject
        return res.getString("sn")
    }

    /**
     * Blocks until something changes in the account after [sn] (a file added, replaced, moved, deleted),
     * then returns where the stream continues. The server holds the request open until there is news.
     */
    fun waitForChange(sn: String): String {
        val sid = requireSession().sid
        var current = sn
        var delay = 1_000L
        while (true) {
            val text = request("$server/sc?sn=$current&sid=$sid", post = true, readTimeout = 60_000)
            if (!text.startsWith("{")) {
                val code = text.toIntOrNull() ?: -3
                if (code == -3) { Thread.sleep(delay); delay = minOf(delay * 2, 60_000); continue }
                throw error(code)
            }
            delay = 1_000L
            val o = JSONObject(text)
            val wait = o.optString("w")
            if (wait.isNotEmpty()) {
                // nothing yet: this address answers as soon as there is something (or after a few minutes)
                runCatching { request(https(wait), post = false, readTimeout = 6 * 60_000) }
                continue
            }
            val next = o.optString("sn", current)
            val packets = o.optJSONArray("a")
            if (packets != null && packets.length() > 0) return next
            current = next
        }
    }

    private fun request(url: String, post: Boolean, readTimeout: Int): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = if (post) "POST" else "GET"
            conn.connectTimeout = 20_000
            conn.readTimeout = readTimeout
            if (post) {
                conn.doOutput = true
                conn.outputStream.use { it.write(ByteArray(0)) }
            }
            val code = conn.responseCode
            if (code >= 500) return "-3"
            if (code >= 400) throw MegaException(code, t("mega_error", code))
            return conn.inputStream.use { it.readBytes().decodeToString() }.trim()
        } finally {
            conn.disconnect()
        }
    }

    private fun error(code: Int) = MegaException(
        code, when (code) {
            -9 -> t("mega_wrong_login")
            -26 -> t("mega_2fa_needed")
            -15, -16 -> t("mega_session_expired")
            -17 -> t("mega_quota")
            -24 -> t("mega_full")
            else -> t("mega_error", code)
        }
    )

    // -------------------- login --------------------

    /** Signs in; [mfa] is the 6-digit code when two-factor authentication is on */
    fun login(email: String, password: String, mfa: String? = null): Session {
        val mail = email.trim().lowercase()
        val pre = api(JSONObject().put("a", "us0").put("user", mail)) as JSONObject
        val passwordKey: ByteArray
        val userHash: String
        if (pre.optInt("v", 1) == 2) {
            val salt = unb64(pre.getString("s"))
            val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
            val derived = f.generateSecret(PBEKeySpec(password.toCharArray(), salt, 100_000, 256)).encoded
            passwordKey = derived.copyOfRange(0, 16)
            userHash = b64(derived.copyOfRange(16, 32))
        } else {
            passwordKey = prepareKey(password.toByteArray())
            userHash = stringHash(mail, passwordKey)
        }
        val cmd = JSONObject().put("a", "us").put("user", mail).put("uh", userHash)
        if (!mfa.isNullOrBlank()) cmd.put("mfa", mfa.trim())
        val res = api(cmd) as JSONObject
        val masterKey = aesEcb(passwordKey, unb64(res.getString("k")), decrypt = true)
        val sid = when {
            res.has("csid") -> {
                val privk = aesEcb(masterKey, unb64(res.getString("privk")), decrypt = true)
                val mpis = readMpis(privk, 4) // p, q, d, u
                val n = mpis[0].multiply(mpis[1])
                val c = readMpis(unb64(res.getString("csid")), 1)[0]
                var hex = c.modPow(mpis[2], n).toString(16)
                if (hex.length % 2 == 1) hex = "0$hex"
                b64(hexBytes(hex).copyOfRange(0, 43))
            }
            res.has("tsid") -> res.getString("tsid")
            else -> throw MegaException(-9, t("mega_wrong_login"))
        }
        val s = Session(sid, masterKey, res.optString("u"), mail)
        session = s
        val me = api(JSONObject().put("a", "ug")) as JSONObject
        return Session(sid, masterKey, me.optString("u", s.user), mail).also { session = it }
    }

    private fun requireSession() = session ?: throw MegaException(-15, t("mega_session_expired"))

    // -------------------- nodes --------------------

    /**
     * The roots of the account, its top folder named [folder] and everything in it. The server lists the whole
     * account; the names of the other files are not decrypted: with many of them that took minutes of the
     * processor on every sync.
     */
    fun nodes(folder: String, cache: File? = null): List<Node> {
        val s = requireSession()
        if (cache != null) unchanged(folder, cache, s)?.let { return it }
        val res = api(JSONObject().put("a", "f").put("c", 1).put("r", 1)) as JSONObject
        val list = res.getJSONArray("f")
        val nodes = readNodes(list, s, folder)
        if (cache != null) runCatching { keep(cache, nodes, list, res.getString("sn"), s, folder) }.onFailure { cache.delete() }
        return nodes
    }

    /**
     * The listing kept in [cache], if the server says that nothing in the account changed since; null in any doubt
     * (the full listing then decides). A listing of a big account is megabytes, this question a few bytes.
     */
    private fun unchanged(folder: String, cache: File, s: Session): List<Node>? = try {
        val o = if (cache.isFile) JSONObject(cache.readText()) else null
        if (o == null || o.getString("user") != s.user || o.getString("folder") != folder || !nothingSince(o.getString("sn"), s)) null
        else readNodes(o.getJSONArray("f"), s, folder).takeIf { it.size == o.getInt("count") }
    } catch (e: Exception) {
        null
    }

    private fun nothingSince(sn: String, s: Session): Boolean {
        val text = request("$server/sc?sn=$sn&sid=${s.sid}", post = true, readTimeout = 30_000)
        // "w" is the address to wait at for news: there are none yet
        return text.startsWith("{") && JSONObject(text).let { it.optString("w").isNotEmpty() && (it.optJSONArray("a")?.length() ?: 0) == 0 }
    }

    /** Keeps [nodes] as the server sent them: names and keys stay encrypted */
    private fun keep(cache: File, nodes: List<Node>, list: JSONArray, sn: String, s: Session, folder: String) {
        val handles = nodes.mapTo(HashSet()) { it.handle }
        val kept = JSONArray()
        for (i in 0 until list.length()) list.getJSONObject(i).let { if (it.getString("h") in handles) kept.put(it) }
        val tmp = File(cache.path + ".tmp")
        tmp.writeText(JSONObject().put("user", s.user).put("folder", folder).put("sn", sn).put("count", nodes.size).put("f", kept).toString())
        if (!tmp.renameTo(cache)) { cache.delete(); tmp.delete() }
    }

    fun mkdir(parent: String, name: String): String {
        val s = requireSession()
        val key = ByteArray(16).also(random::nextBytes)
        val node = JSONObject()
            .put("h", "xxxxxxxx").put("t", 1)
            .put("a", b64(encryptAttrs(JSONObject().put("n", name), key)))
            .put("k", b64(aesEcb(s.masterKey, key, decrypt = false)))
        val res = api(JSONObject().put("a", "p").put("t", parent).put("n", JSONArray().put(node))) as JSONObject
        return res.getJSONArray("f").getJSONObject(0).getString("h")
    }

    /** Moves a node into another folder */
    fun move(handle: String, target: String) {
        api(JSONObject().put("a", "m").put("n", handle).put("t", target))
    }

    /** Gives a file or folder a new name; its other attributes stay */
    fun rename(node: Node, name: String) {
        val s = requireSession()
        val k = node.key ?: throw MegaException(-14, t("mega_error", -14))
        val attrs = JSONObject(node.attrs.toString()).put("n", name)
        val attrKey = if (node.type == 0) fileKey(k) else k
        api(
            JSONObject().put("a", "a").put("n", node.handle)
                .put("attr", b64(encryptAttrs(attrs, attrKey)))
                .put("key", b64(aesEcb(s.masterKey, k, decrypt = false)))
        )
    }

    /** Moves a node to the rubbish bin (MEGA keeps it there for 30 days) */
    fun trash(handle: String, rubbish: String) {
        api(JSONObject().put("a", "m").put("n", handle).put("t", rubbish))
    }

    // -------------------- files --------------------

    /**
     * Uploads [size] bytes read from [input] as [name] into [parent], in pieces: little memory for any size,
     * and a failed piece is sent again, not the whole file. [extra] goes into the encrypted attributes;
     * it is asked for once all bytes are read.
     */
    fun upload(parent: String, name: String, size: Long, input: InputStream, extra: () -> Map<String, String> = { emptyMap() }): String {
        val s = requireSession()
        val ul = ByteArray(24).also(random::nextBytes) // AES key + nonce (+ 8 unused bytes)
        val key = ul.copyOfRange(0, 16)
        val nonce = ul.copyOfRange(16, 24)

        // ssl 2: an https address (Android refuses plain http), forced anyway
        val target = https((api(JSONObject().put("a", "u").put("ssl", 2).put("s", size)) as JSONObject).getString("p"))
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(nonce + ByteArray(8)))
        val mac = MetaMac(key, nonce)
        val buf = ByteArray(PIECE)
        var offset = 0L
        var completion = ""
        do {
            // pieces end where the chunks of the MAC end: the first 8 chunks grow to 1 MB, then 1 MB each
            val end = minOf(size, if (offset < FIRST_PIECE) FIRST_PIECE else offset + PIECE)
            val len = (end - offset).toInt()
            if (Crypto.readFully(input, buf, len) < len) throw IOException(t("file_changed"))
            mac.update(buf, 0, len)
            c.update(buf, 0, len, buf, 0)
            completion = sendPiece("$target/$offset", buf, len)
            offset = end
        } while (offset < size)
        completion.toIntOrNull()?.let { if (it < 0) throw error(it) }
        if (completion.isEmpty()) throw MegaException(-3, t("mega_error", -3))

        val m = mac.finish()
        val k = ByteArray(32)
        for (i in 0 until 16) k[i] = (key[i].toInt() xor (nonce + m)[i].toInt()).toByte()
        nonce.copyInto(k, 16)
        m.copyInto(k, 24)
        val attrs = JSONObject().put("n", name)
        extra().forEach { (a, b) -> attrs.put(a, b) }
        val node = JSONObject()
            .put("h", completion).put("t", 0)
            .put("a", b64(encryptAttrs(attrs, key)))
            .put("k", b64(aesEcb(s.masterKey, k, decrypt = false)))
        val res = api(JSONObject().put("a", "p").put("t", parent).put("n", JSONArray().put(node))) as JSONObject
        return res.getJSONArray("f").getJSONObject(0).getString("h")
    }

    /** Sends one piece of an upload, again after a network error; the last piece gets the completion handle */
    private fun sendPiece(url: String, buf: ByteArray, len: Int): String {
        var delay = 1_000L
        var tries = 0
        while (true) {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 20_000
                conn.readTimeout = 300_000
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(len)
                conn.outputStream.use { it.write(buf, 0, len) }
                val code = conn.responseCode
                if (code in 400..499) throw MegaException(code, t("mega_error", code))
                if (code < 400) {
                    val text = conn.inputStream.use { it.readBytes().decodeToString() }.trim()
                    val n = text.toIntOrNull()
                    if (n == null || n >= 0) return text
                    if (n != -3) throw error(n)
                }
                // a server error or "try again": send the piece again
            } catch (e: MegaException) {
                throw e
            } catch (e: IOException) {
                if (tries + 1 >= RETRIES) throw e
            } finally {
                conn.disconnect()
            }
            if (++tries >= RETRIES) throw MegaException(-3, t("mega_error", -3))
            Thread.sleep(delay); delay *= 2
        }
    }

    /**
     * Writes the file of [node] to [out] in order (not closed here), checking its MAC at the end.
     * A single connection to MEGA is slow far from its servers, so a big file comes in pieces over
     * [CONNECTIONS] connections; at most that many pieces are held in memory.
     */
    fun download(node: Node, out: OutputStream) {
        val k = node.key ?: throw MegaException(-14, t("mega_error", -14))
        val res = api(JSONObject().put("a", "g").put("g", 1).put("ssl", 2).put("n", node.handle)) as JSONObject
        val url = https(res.getString("g"))
        val size = res.optLong("s", node.size)
        val key = fileKey(k)
        val nonce = k.copyOfRange(16, 24)
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(nonce + ByteArray(8)))
        val mac = MetaMac(key, nonce)
        inPieces(size, DOWN_PIECE, CONNECTIONS, { from, buf, len, stopped -> readRange(url, from, buf, len, stopped) }) { buf, len ->
            c.update(buf, 0, len, buf, 0)
            mac.update(buf, 0, len)
            out.write(buf, 0, len)
        }
        if (!mac.finish().contentEquals(k.copyOfRange(24, 32))) {
            throw MegaException(-14, t("mega_mac", node.name))
        }
    }

    /** Reads [len] bytes of [url] at [from] into [buf]; after a network error it goes on from where it stopped */
    private fun readRange(url: String, from: Long, buf: ByteArray, len: Int, stopped: () -> Boolean) {
        var got = 0
        var tries = 0
        var delay = 1_000L
        while (got < len) {
            val conn = URL("$url/${from + got}-${from + len - 1}").openConnection() as HttpURLConnection
            var whole = false
            try {
                conn.connectTimeout = 20_000
                conn.readTimeout = 20_000 // a connection gone silent: a new one goes on from here
                val code = conn.responseCode
                if (code == 509) throw error(-17) // transfer quota
                if (code in 400..499) throw MegaException(code, t("mega_error", code))
                if (code >= 500) throw IOException(t("mega_error", code))
                conn.inputStream.use { input ->
                    while (got < len) {
                        if (stopped()) throw InterruptedException()
                        val r = input.read(buf, got, len - got)
                        if (r < 0) break
                        got += r
                        if (r > 0) tries = 0
                    }
                    // read to the end: the connection is used again for the next piece
                    whole = got == len && input.read() < 0
                }
                if (got < len) throw IOException(t("mega_error", -3))
            } catch (e: MegaException) {
                throw e
            } catch (e: IOException) {
                if (got < len) {
                    if (++tries >= RETRIES) throw e
                    Thread.sleep(delay); delay = minOf(delay * 2, 30_000)
                }
            } finally {
                if (!whole) conn.disconnect()
            }
        }
    }

    /**
     * The MAC MEGA keeps for a file: a CBC-MAC of every chunk (128 KB, 256 KB … 1 MB, then 1 MB each),
     * IV the nonce twice, then a CBC-MAC of the chunk MACs; counted as the bytes go by.
     */
    class MetaMac(private val key: ByteArray, private val nonce: ByteArray) {
        private val fileCbc = cbc(ByteArray(16))
        private var fileMac = ByteArray(16)
        private var chunkCbc: Cipher? = null
        private var chunk = 1
        private var inChunk = 0 // bytes of the current chunk seen
        private var last = ByteArray(16)

        private fun cbc(iv: ByteArray) = Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }

        private fun chunkSize() = minOf(chunk, 8) * 131072

        fun update(data: ByteArray, off: Int, len: Int) {
            var o = off
            var l = len
            while (l > 0) {
                val cbc = chunkCbc ?: cbc(nonce + nonce).also { chunkCbc = it }
                val n = minOf(l, chunkSize() - inChunk)
                cbc.update(data, o, n)?.let { if (it.size >= 16) it.copyInto(last, 0, it.size - 16) }
                inChunk += n
                o += n
                l -= n
                if (inChunk == chunkSize()) endChunk()
            }
        }

        private fun endChunk() {
            val cbc = chunkCbc ?: return
            val pad = (16 - inChunk % 16) % 16
            val tail = cbc.doFinal(ByteArray(pad))
            if (tail.size >= 16) tail.copyInto(last, 0, tail.size - 16)
            fileMac = fileCbc.update(last)
            chunkCbc = null
            inChunk = 0
            chunk++
        }

        /** The 8-byte MAC (an empty file has no chunks) */
        fun finish(): ByteArray {
            if (inChunk > 0) endChunk()
            val out = ByteArray(8)
            for (j in 0 until 4) {
                out[j] = (fileMac[j].toInt() xor fileMac[j + 4].toInt()).toByte()
                out[j + 4] = (fileMac[j + 8].toInt() xor fileMac[j + 12].toInt()).toByte()
            }
            return out
        }
    }

    companion object {
        private val random = SecureRandom()
        private const val PIECE = 8 shl 20
        /** End of the first 8 MAC chunks (128 KB × 1+2+…+8) */
        private const val FIRST_PIECE = 36L * 131072
        private const val RETRIES = 5
        private const val DOWN_PIECE = 8 shl 20
        private const val CONNECTIONS = 6

        /**
         * Reads [size] bytes in pieces of [piece] with [threads] at once and hands them to [use] in order.
         * [read] fills the buffer with the bytes at an offset and gives up when its last argument says so.
         * The first error stops everything and is thrown as it is.
         */
        internal fun inPieces(
            size: Long, piece: Int, threads: Int,
            read: (from: Long, buf: ByteArray, len: Int, stopped: () -> Boolean) -> Unit,
            use: (buf: ByteArray, len: Int) -> Unit,
        ) {
            if (size <= 0) return
            if (size <= piece) {
                val buf = ByteArray(size.toInt())
                read(0, buf, buf.size) { false }
                use(buf, buf.size)
                return
            }
            val stop = AtomicBoolean(false)
            val pool = Executors.newFixedThreadPool(threads) { r -> Thread(r, "mega-down").apply { isDaemon = true } }
            try {
                val coming = ArrayDeque<Pair<Future<ByteArray>, Int>>()
                val free = ArrayDeque<ByteArray>()
                var asked = 0L
                while (asked < size || coming.isNotEmpty()) {
                    while (asked < size && coming.size < threads) {
                        val from = asked
                        val len = minOf(piece.toLong(), size - from).toInt()
                        val buf = free.removeFirstOrNull() ?: ByteArray(piece)
                        coming += pool.submit(Callable { read(from, buf, len, stop::get); buf }) to len
                        asked += len
                    }
                    val (next, len) = coming.removeFirst()
                    val buf = try {
                        next.get()
                    } catch (e: ExecutionException) {
                        throw e.cause ?: e
                    }
                    use(buf, len)
                    free += buf
                }
            } finally {
                stop.set(true)
                pool.shutdownNow()
            }
        }

        private fun https(url: String) = if (url.startsWith("http://")) "https://" + url.removePrefix("http://") else url

        fun b64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        fun unb64(s: String): ByteArray = Base64.getUrlDecoder().decode(s.trim().trimEnd('=').replace('+', '-').replace('/', '_'))

        private fun hexBytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        fun aesEcb(key: ByteArray, data: ByteArray, decrypt: Boolean): ByteArray {
            val c = Cipher.getInstance("AES/ECB/NoPadding")
            c.init(if (decrypt) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            return c.doFinal(data)
        }

        /** The AES key of a file: the two halves of its 32-byte node key xored */
        fun fileKey(k: ByteArray): ByteArray =
            if (k.size < 32) k else ByteArray(16) { (k[it].toInt() xor k[it + 16].toInt()).toByte() }

        internal fun encryptAttrs(attrs: JSONObject, key: ByteArray): ByteArray {
            var b = ("MEGA" + attrs.toString()).toByteArray()
            if (b.size % 16 != 0) b += ByteArray(16 - b.size % 16)
            val c = Cipher.getInstance("AES/CBC/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
            return c.doFinal(b)
        }

        internal fun readNodes(list: JSONArray, s: Session, folder: String): List<Node> {
            // one cipher of each kind for all of them: getting one is slower than what it does here
            val master = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(s.masterKey, "AES")) }
            val cbc = Cipher.getInstance("AES/CBC/NoPadding")
            val children = HashMap<String, ArrayList<Int>>()
            val found = arrayOfNulls<Node>(list.length())
            var root: String? = null
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                val type = o.getInt("t")
                if (type >= 2) {
                    found[i] = Node(o.getString("h"), "", type, "", null, 0, JSONObject())
                    if (type == 2 && root == null) root = o.getString("h")
                } else children.getOrPut(o.optString("p")) { ArrayList() } += i
            }
            fun open(i: Int): Node? {
                val o = list.getJSONObject(i)
                val key = nodeKey(o.optString("k"), s, master) ?: return null // shared from others: not ours
                val attrs = runCatching {
                    decryptAttrs(unb64(o.getString("a")), if (o.getInt("t") == 0) fileKey(key) else key, cbc)
                }.getOrNull() ?: return null
                return Node(o.getString("h"), o.optString("p"), o.getInt("t"), attrs.optString("n"), key, o.optLong("s"), attrs)
            }
            val folders = ArrayDeque<String>()
            for (i in children[root].orEmpty()) {
                if (list.getJSONObject(i).getInt("t") != 1) continue
                val n = open(i) ?: continue
                if (n.name != folder) continue
                found[i] = n
                folders += n.handle
                break
            }
            while (folders.isNotEmpty()) {
                for (i in children[folders.removeFirst()].orEmpty()) {
                    val n = open(i) ?: continue
                    found[i] = n
                    if (n.type == 1) folders += n.handle
                }
            }
            return found.filterNotNull() // in the order of the server: the last one of a name is the newest
        }

        private fun nodeKey(k: String, s: Session, master: Cipher): ByteArray? {
            if (k.isEmpty()) return null
            val part = k.split('/').map { it.split(':', limit = 2) }.firstOrNull { it.size == 2 && it[0] == s.user }
                ?: return null
            val enc = runCatching { unb64(part[1]) }.getOrNull() ?: return null
            if (enc.size != 16 && enc.size != 32) return null
            return master.doFinal(enc)
        }

        private fun decryptAttrs(data: ByteArray, key: ByteArray, c: Cipher): JSONObject? {
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
            val text = c.doFinal(data).decodeToString().trimEnd('\u0000')
            if (!text.startsWith("MEGA{")) return null
            return JSONObject(text.substring(4))
        }

        private fun readMpis(data: ByteArray, count: Int): List<BigInteger> {
            val out = ArrayList<BigInteger>()
            var p = 0
            repeat(count) {
                val bits = ((data[p].toInt() and 0xff) shl 8) or (data[p + 1].toInt() and 0xff)
                val len = (bits + 7) / 8
                out += BigInteger(1, data.copyOfRange(p + 2, p + 2 + len))
                p += 2 + len
            }
            return out
        }

        private fun a32(b: ByteArray): IntArray {
            val padded = if (b.size % 4 == 0) b else b + ByteArray(4 - b.size % 4)
            val buf = ByteBuffer.wrap(padded)
            return IntArray(padded.size / 4) { buf.int }
        }

        private fun bytes(a: IntArray): ByteArray {
            val buf = ByteBuffer.allocate(a.size * 4)
            a.forEach { buf.putInt(it) }
            return buf.array()
        }

        /** Key of old (v1) accounts: 65536 rounds of AES over the password */
        private fun prepareKey(password: ByteArray): ByteArray {
            val arr = a32(password)
            var pkey = bytes(intArrayOf(0x93C467E3.toInt(), 0x7DB0C7A4, 0xD1BE3F81.toInt(), 0x0152CB56))
            val keys = (arr.indices step 4).map { j -> bytes(IntArray(4) { i -> if (j + i < arr.size) arr[j + i] else 0 }) }
            val ciphers = keys.map { k -> Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES")) } }
            repeat(0x10000) {
                for (c in ciphers) pkey = c.doFinal(pkey)
            }
            return pkey
        }

        private fun stringHash(email: String, key: ByteArray): String {
            val s = a32(email.toByteArray())
            val h = IntArray(4)
            for (i in s.indices) h[i % 4] = h[i % 4] xor s[i]
            val c = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
            var hb = bytes(h)
            repeat(0x4000) { hb = c.doFinal(hb) }
            val r = a32(hb)
            return b64(bytes(intArrayOf(r[0], r[2])))
        }
    }
}

/** The proof of work MEGA asks for with HTTP 402 and an X-Hashcash header */
object Hashcash {
    fun solve(challenge: String): String {
        val parts = challenge.split(':')
        if (parts.size < 4 || parts[0] != "1") throw MegaException(402, t("mega_error", 402))
        val easiness = parts[1].toInt()
        val token = Mega.unb64(parts[3])
        val buf = ByteArray(4 + 262144 * token.size)
        for (i in 0 until 262144) token.copyInto(buf, 4 + i * token.size)
        val base = ((easiness and 63) shl 1) + 1
        val shifts = (easiness shr 6) * 7 + 3
        val threshold = (base.toLong() shl shifts) and 0xffffffffL
        val md = MessageDigest.getInstance("SHA-256")
        while (true) {
            val h = md.digest(buf)
            val v = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
            if (v <= threshold) return "1:${parts[3]}:${Mega.b64(buf.copyOfRange(0, 4))}"
            var j = 0
            while (j < 4) {
                buf[j] = (buf[j] + 1).toByte()
                if (buf[j].toInt() != 0) break
                j++
            }
        }
    }
}
